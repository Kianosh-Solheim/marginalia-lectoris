"""
A read-along EPUB (EPUB 3 Media Overlays) built on this computer: the book's EPUB with the audiobook and the sync
map inside, so Apple Books (iPhone, iPad, Mac) and other read-aloud apps read it aloud with each sentence
highlighted. The same builder as the tablet's (ReadAlongEpub.kt), so both give the same book:

- each sentence of the map gets a <span id> in the text (around a page marker, a link or italics too); a sentence
  that starts or ends partway into other markup falls back to its paragraph;
- one SMIL file per chapter says where in the audio each sentence is;
- an EPUB 2 book can be upgraded to EPUB 3 (apps only read aloud EPUB 3): a navigation document from the NCX (with
  its page list), EPUB 3 metadata, the HTML5 doctype; the NCX stays;
- audio Apple Books cannot play (OGG, Opus, FLAC, WAV) can be converted to M4A (AAC) with FFmpeg (PyAV).
"""
import html.entities
import os
import re
import time
import unicodedata
import urllib.parse
import uuid as _uuid
import zipfile
from xml.dom import minidom

PLAYABLE_AUDIO = {"mp3", "m4a", "m4b", "mp4", "aac"}
AAC_RATES = {8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000}
BLOCKS = {
    "p", "li", "div", "blockquote", "h1", "h2", "h3", "h4", "h5", "h6", "td", "th", "dd", "dt", "figcaption", "section",
    "aside", "pre", "ul", "ol", "dl", "table", "thead", "tbody", "tfoot", "tr", "figure", "hr", "nav", "header",
    "footer", "article", "main", "body", "html", "address", "details", "summary", "hgroup", "caption",
}
XML_ENTITIES = {"amp", "lt", "gt", "quot", "apos"}


# ------------------------------------------------------------------ small helpers

def _name(e):
    """An element's tag name, lowercase, without its prefix ("dc:title" keeps its prefix)."""
    return (e.tagName or "").lower()


def _local(e):
    return _name(e).split(":")[-1]


def _elements(node):
    return [c for c in node.childNodes if c.nodeType == c.ELEMENT_NODE]


def _first(node, *names):
    """The first element in document order whose name (or local name) is one of [names]."""
    names = {n.lower() for n in names}
    for c in node.childNodes:
        if c.nodeType == c.ELEMENT_NODE:
            if _name(c) in names or _local(c) in names:
                return c
            r = _first(c, *names)
            if r is not None:
                return r
    return None


def _all(node, *names):
    names = {n.lower() for n in names}
    out = []

    def walk(n):
        for c in n.childNodes:
            if c.nodeType == c.ELEMENT_NODE:
                if _name(c) in names or _local(c) in names:
                    out.append(c)
                walk(c)
    walk(node)
    return out


def _text(e):
    if e is None:
        return ""
    out = []

    def walk(n):
        for c in n.childNodes:
            if c.nodeType in (c.TEXT_NODE, c.CDATA_SECTION_NODE):
                out.append(c.data)
            elif c.nodeType == c.ELEMENT_NODE:
                walk(c)
    walk(e)
    return "".join(out)


def _esc(s):
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def _esc_attr(s):
    return _esc(s).replace('"', "&quot;")


def _fix_entities(text):
    """HTML's named entities (&nbsp; …) as numbers, so the XML parser takes them without the old DTDs."""
    def rep(m):
        n = m.group(1)
        if n in XML_ENTITIES:
            return m.group(0)
        cp = html.entities.name2codepoint.get(n)
        if cp is None:
            v = html.entities.html5.get(n + ";")
            return "".join(f"&#{ord(ch)};" for ch in v) if v else m.group(0)
        return f"&#{cp};"
    return re.sub(r"&([A-Za-z][A-Za-z0-9]*);", rep, text)


def _parse(data):
    text = data.decode("utf-8-sig", errors="replace") if isinstance(data, bytes) else data
    text = _fix_entities(text)
    # minidom reads the encoding from the declaration; the text is already decoded
    text = re.sub(r"^\s*<\?xml[^>]*\?>", "", text, count=1)
    return minidom.parseString(text.encode("utf-8"))


def _serialize(doc, epub3=False):
    if epub3 and doc.doctype is not None:
        doc.removeChild(doc.doctype)
    if epub3:
        h = doc.documentElement
        if h is not None and _name(h) == "html":
            if not h.hasAttribute("xmlns"):
                h.setAttribute("xmlns", "http://www.w3.org/1999/xhtml")
            if not h.hasAttribute("xmlns:epub"):
                h.setAttribute("xmlns:epub", "http://www.idpf.org/2007/ops")
    s = doc.toxml()  # with an <?xml version="1.0" ?> declaration
    s = re.sub(r"^<\?xml[^>]*\?>", "", s, count=1).lstrip("\n")
    head = '<?xml version="1.0" encoding="UTF-8"?>\n' + ("<!DOCTYPE html>\n" if epub3 else "")
    return head + s


def norm_map(s):
    """Text folded for matching (lowercase, no accents, letters and digits, single spaces), with each folded char's place in [s]."""
    out, back = [], []
    for i, c in enumerate(s):
        if c.isalnum():
            f = "".join(ch for ch in unicodedata.normalize("NFKD", c.lower()) if ch.isalnum())
        else:
            f = " "
        for ch in f:
            if ch == " " and (not out or out[-1] == " "):
                continue
            out.append(ch)
            back.append(i)
    return "".join(out), back or [0]


def rel_path(from_dir, target):
    a = [x for x in from_dir.split("/") if x]
    b = [x for x in target.split("/") if x]
    k = 0
    while k < len(a) and k < len(b) - 1 and a[k] == b[k]:
        k += 1
    return "/".join([".."] * (len(a) - k) + b[k:])


def clock(ms):
    ms = int(ms)
    return "%d:%02d:%02d.%03d" % (ms // 3_600_000, ms // 60_000 % 60, ms // 1000 % 60, ms % 1000)


def _opf_path(z):
    try:
        c = z.read("META-INF/container.xml").decode("utf-8", errors="replace")
    except KeyError:
        return None
    m = re.search(r'full-path\s*=\s*"([^"]+)"', c)
    return m.group(1) if m else None


def epub_version(path):
    try:
        with zipfile.ZipFile(path) as z:
            p = _opf_path(z)
            if not p:
                return ""
            head = z.read(p)[:4096].decode("utf-8", errors="replace")
            m = re.search(r"<(?:\w+:)?package\b[^>]*?\bversion\s*=\s*[\"']([^\"']+)[\"']", head, re.S)
            return m.group(1) if m else ""
    except Exception:
        return ""


def is_epub3(version):
    try:
        return int(version.strip().split(".")[0]) >= 3
    except Exception:
        return False


def _is_page_marker(e):
    return "pagebreak" in (e.getAttribute("epub:type") or "").split() or "doc-pagebreak" in (e.getAttribute("role") or "").split()


def _ancestors(n):
    out = []
    p = n.parentNode
    while p is not None and p.nodeType == p.ELEMENT_NODE:
        out.append(p)
        p = p.parentNode
    return out


def _add_prop(item, prop):
    ps = [p for p in (item.getAttribute("properties") or "").split() if p]
    if prop not in ps:
        item.setAttribute("properties", " ".join(ps + [prop]))


# ------------------------------------------------------------------ wrapping a sentence

def _text_nodes(root):
    out = []

    def walk(n):
        for c in n.childNodes:
            if c.nodeType == c.TEXT_NODE:
                out.append(c)
            elif c.nodeType == c.ELEMENT_NODE:
                walk(c)
    walk(root)
    return out


def wrap_range(doc, start, oa, end, ob, sid):
    """One <span id> around a sentence over several text pieces; False when that would cut an element in two."""
    start_chain = [start] + _ancestors(start)
    end_chain = [end] + _ancestors(end)
    common = next((n for n in start_chain if n.nodeType == n.ELEMENT_NODE and n in end_chain), None)
    if common is None or _name(common) in ("body", "html", "head"):
        return False
    start_top = start_chain[start_chain.index(common) - 1]
    end_top = end_chain[end_chain.index(common) - 1]
    kids = list(common.childNodes)
    si, ei = kids.index(start_top), kids.index(end_top)
    if si > ei:
        return False
    if any(k.nodeType == k.ELEMENT_NODE and _local(k) in BLOCKS for k in kids[si:ei + 1]):
        return False
    if start_top is not start:
        before = "".join(t.data for t in _text_nodes(start_top)[:_text_nodes(start_top).index(start)])
        if oa != 0 or before.strip():
            return False
    if end_top is not end:
        tn = _text_nodes(end_top)
        after = "".join(t.data for t in tn[tn.index(end) + 1:])
        if ob != len(end.data) or after.strip():
            return False
    first = start_top
    if start_top is start and oa > 0:
        first = start.splitText(oa)
    if end_top is end and ob < len(end.data):
        end.splitText(ob)
    last = end_top
    moving, n = [], first
    while n is not None:
        moving.append(n)
        if n is last:
            break
        n = n.nextSibling
    if not moving or moving[-1] is not last:
        return False
    span = doc.createElement("span")
    span.setAttribute("id", sid)
    common.insertBefore(span, first)
    for m in moving:
        span.appendChild(m)  # moves it
    return True


# ------------------------------------------------------------------ the build

def build(src, sync_map, parts, out, upgrade=True, progress=lambda msg: None):
    """
    [parts]: the audio files in order, as (path, startMs, durationMs) on the sync map's timeline.
    Returns a dict: sentences, placed, wholeParagraphs, upgraded, epubVersion.
    """
    if sync_map.get("kind") != "epub":
        raise ValueError("The sync map was made for another file. Sync again.")
    if not parts:
        raise ValueError("The audiobook has no files.")
    sents = sync_map.get("sentences") or []
    if not sents:
        raise ValueError("The sync map is empty.")
    total = sum(p[2] for p in parts)

    with zipfile.ZipFile(src) as z:
        opf_path = _opf_path(z)
        if not opf_path:
            raise ValueError("Not a valid EPUB (no package file).")
        opf_dir = opf_path.rsplit("/", 1)[0] if "/" in opf_path else ""
        opf = _parse(z.read(opf_path))
        pkg = opf.documentElement
        version = pkg.getAttribute("version")
        manifest = _first(pkg, "manifest")
        if manifest is None:
            raise ValueError("Not a valid EPUB (no manifest).")
        items = [e for e in _elements(manifest) if _local(e) == "item"]
        names = set(z.namelist())

        def full(href):
            return href if not opf_dir else f"{opf_dir}/{href}"

        def item_path(item):
            return full(urllib.parse.unquote(item.getAttribute("href").split("#")[0]))

        do_upgrade = upgrade and not is_epub3(version)
        ids = {i.getAttribute("id") for i in items}

        def free_id(base):
            i, n = base, 2
            while i in ids:
                i = f"{base}-{n}"
                n += 1
            ids.add(i)
            return i

        # Sentences by chapter file (its name), in order.
        by_file = {}
        for k, o in enumerate(sents):
            loc = o.get("l") or {}
            name = (loc.get("h") or "").rsplit("/", 1)[-1]
            if not name:
                continue
            by_file.setdefault(name, []).append({"i": k, "t": int(o.get("t", 0)), "x": o.get("x", ""), "id": ""})
        next_t = [int(sents[k + 1].get("t", 0)) if k + 1 < len(sents) else total for k in range(len(sents))]

        audio_names = []
        for i, p in enumerate(parts):
            ext = os.path.splitext(p[0])[1].lstrip(".").lower()
            ext = "m4a" if ext in ("m4b", "mp4") else ext
            audio_names.append("audio/%02d.%s" % (i + 1, ext))

        def clip(ms):
            i = max(0, max((k for k, p in enumerate(parts) if p[1] <= ms), default=0))
            return i, max(0, ms - parts[i][1])

        changed = {}
        docs = {}
        smils = []
        placed = counter = whole = 0
        for name, lst in by_file.items():
            item = next((it for it in items if urllib.parse.unquote(it.getAttribute("href").split("#")[0]).rsplit("/", 1)[-1] == name), None)
            if item is None:
                continue
            path = item_path(item)
            if path not in names:
                continue
            progress(f"Marking the sentences in {name}…")
            doc = _parse(z.read(path))
            body = _first(doc, "body")
            if body is None:
                continue
            nodes, starts, buf = [], [], []
            pos = 0
            for t in _text_nodes(body):
                if any(_is_page_marker(a) for a in _ancestors(t)):
                    continue
                starts.append(pos)
                nodes.append(t)
                buf.append(t.data)
                pos += len(t.data)
            if not nodes:
                continue
            allt = "".join(buf)
            norm, back = norm_map(allt)

            def node_at(p):
                lo, hi = 0, len(starts) - 1
                while lo < hi:
                    mid = (lo + hi + 1) // 2
                    if starts[mid] <= p:
                        lo = mid
                    else:
                        hi = mid - 1
                return lo
            places, cursor = [], 0
            for s in sorted(lst, key=lambda s: s["i"]):
                q = norm_map(s["x"])[0].strip()
                if len(q) < 3:
                    continue
                at = norm.find(q[:40], cursor)
                if at < 0:
                    continue
                end = min(at + len(q) - 1, len(norm) - 1)
                if len(q) > 40:
                    e2 = norm.find(q[-20:], at)
                    if at <= e2 <= at + len(q) + 40:
                        end = e2 + 19
                cursor = end + 1
                sa, sb = back[at], back[end] + 1
                a, b = node_at(sa), node_at(sb - 1)
                places.append((s, a, sa - starts[a], b, sb - starts[b]))
            for s, a, oa, b, ob in reversed(places):
                counter += 1
                sid = f"mls{counter}"
                if a == b:
                    n = nodes[a]
                    if ob < len(n.data):
                        n.splitText(ob)
                    mid = n.splitText(oa) if oa > 0 else n
                    span = doc.createElement("span")
                    span.setAttribute("id", sid)
                    mid.parentNode.replaceChild(span, mid)
                    span.appendChild(mid)
                    s["id"] = sid
                elif wrap_range(doc, nodes[a], oa, nodes[b], ob, sid):
                    s["id"] = sid
                else:
                    block = next((e for e in _ancestors(nodes[a]) if _local(e) in BLOCKS and _local(e) != "body"), None)
                    if block is None:
                        continue
                    if not block.getAttribute("id"):
                        block.setAttribute("id", sid)
                    s["id"] = block.getAttribute("id")
                    whole += 1
                placed += 1
            head = _first(doc, "head")
            if head is not None:
                st = doc.createElement("style")
                st.setAttribute("type", "text/css")
                st.appendChild(doc.createTextNode(".-epub-media-overlay-active { background-color: #fff3a0; }"))
                head.appendChild(st)
            docs[path] = doc

            smil_path = (path.rsplit("/", 1)[0] + "/" if "/" in path else "") + name.rsplit(".", 1)[0] + ".smil"
            smil_dir = smil_path.rsplit("/", 1)[0] if "/" in smil_path else ""
            lines = ['<?xml version="1.0" encoding="UTF-8"?>',
                     '<smil xmlns="http://www.w3.org/ns/SMIL" xmlns:epub="http://www.idpf.org/2007/ops" version="3.0">',
                     "<body>", f'<seq id="seq1" epub:textref="{_esc_attr(name)}">']
            dur, par = 0, 0
            for s in sorted((s for s in lst if s["id"]), key=lambda s: s["t"]):
                fi, frm = clip(s["t"])
                to = min(next_t[s["i"]], parts[fi][1] + parts[fi][2]) - parts[fi][1]
                if to <= frm:
                    continue
                dur += to - frm
                par += 1
                lines.append(f'<par id="par{par}"><text src="{_esc_attr(name)}#{s["id"]}"/><audio src="{rel_path(smil_dir, full(audio_names[fi]))}" '
                             f'clipBegin="{frm / 1000:.3f}s" clipEnd="{to / 1000:.3f}s"/></par>')
            lines += ["</seq>", "</body>", "</smil>", ""]
            if par == 0:
                continue
            smil_id = free_id("mo-" + re.sub(r"[^A-Za-z0-9_-]", "_", name.rsplit(".", 1)[0]))
            changed[smil_path] = "\n".join(lines).encode("utf-8")
            smils.append((smil_path, smil_id, dur))
            item.setAttribute("media-overlay", smil_id)
            el = opf.createElement("item")
            el.setAttribute("id", smil_id)
            el.setAttribute("href", rel_path(opf_dir, smil_path))
            el.setAttribute("media-type", "application/smil+xml")
            manifest.appendChild(el)
        if not smils:
            raise ValueError("None of the sentences could be found in the EPUB's text. Sync again with this EPUB as the main file.")

        types = {"mp3": "audio/mpeg", "m4a": "audio/mp4", "aac": "audio/mp4", "ogg": "audio/ogg", "oga": "audio/ogg", "opus": "audio/ogg", "flac": "audio/flac", "wav": "audio/wav"}
        for i, a in enumerate(audio_names):
            el = opf.createElement("item")
            el.setAttribute("id", free_id(f"mo-audio-{i + 1}"))
            el.setAttribute("href", rel_path(opf_dir, full(a)))
            el.setAttribute("media-type", types.get(a.rsplit(".", 1)[-1], "application/octet-stream"))
            manifest.appendChild(el)
        if do_upgrade:
            progress("Upgrading the book to EPUB 3…")
            _upgrade(z, opf, opf_path, docs, changed, sync_map.get("language") or "", free_id)
        meta = _first(pkg, "metadata")
        if meta is not None:
            for m in [e for e in _elements(meta) if _local(e) == "meta" and (e.getAttribute("property") or "").startswith("media:")]:
                meta.removeChild(m)

            def add_meta(prop, text, refines=None):
                el = opf.createElement("meta")
                el.setAttribute("property", prop)
                if refines:
                    el.setAttribute("refines", refines)
                el.appendChild(opf.createTextNode(text))
                meta.appendChild(el)
            for _, sid, d in smils:
                add_meta("media:duration", clock(d), "#" + sid)
            add_meta("media:duration", clock(sum(d for _, _, d in smils)))
            add_meta("media:active-class", "-epub-media-overlay-active")
            if is_epub3(pkg.getAttribute("version")):
                for m in [e for e in _elements(meta) if _local(e) == "meta" and e.getAttribute("property") == "dcterms:modified"]:
                    meta.removeChild(m)
                add_meta("dcterms:modified", time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()))
        for p, d in docs.items():
            changed[p] = _serialize(d, do_upgrade).encode("utf-8")
        changed[opf_path] = _serialize(opf).encode("utf-8")

        progress("Writing the EPUB…")
        tmp = os.path.join(os.path.dirname(out) or ".", "." + os.path.basename(out) + ".part")
        audio_paths = {full(a) for a in audio_names}
        with zipfile.ZipFile(tmp, "w", allowZip64=True) as zo:
            zo.writestr(zipfile.ZipInfo("mimetype"), "application/epub+zip", compress_type=zipfile.ZIP_STORED)
            seen = {"mimetype"}
            for info in z.infolist():
                n = info.filename
                if n in seen or n.endswith("/") or n in audio_paths:
                    continue
                seen.add(n)
                data = changed.pop(n, None)
                zo.writestr(n, data if data is not None else z.read(n), compress_type=zipfile.ZIP_DEFLATED)
            for n, data in changed.items():
                if n in seen:
                    continue
                seen.add(n)
                zo.writestr(n, data, compress_type=zipfile.ZIP_DEFLATED)
            for i, p in enumerate(parts):
                progress(f"Adding the audio {i + 1} of {len(parts)}…")
                zo.write(p[0], full(audio_names[i]), compress_type=zipfile.ZIP_STORED)
    os.replace(tmp, out)
    return {"sentences": len(sents), "placed": placed, "wholeParagraphs": whole, "upgraded": do_upgrade, "epubVersion": version}


def _upgrade(z, opf, opf_path, docs, changed, language, free_id):
    """An EPUB 2 book made EPUB 3 (see ReadAlongEpub.upgradeToEpub3 on the tablet)."""
    opf_dir = opf_path.rsplit("/", 1)[0] if "/" in opf_path else ""
    names = set(z.namelist())

    def full(href):
        return href if not opf_dir else f"{opf_dir}/{href}"

    def item_path(item):
        return full(urllib.parse.unquote(item.getAttribute("href").split("#")[0]))
    pkg = opf.documentElement
    pkg.setAttribute("version", "3.0")
    if not pkg.hasAttribute("xmlns"):
        pkg.setAttribute("xmlns", "http://www.idpf.org/2007/opf")
    manifest = _first(pkg, "manifest")
    meta = _first(pkg, "metadata")
    if meta is None:
        meta = opf.createElement("metadata")
        pkg.insertBefore(meta, pkg.firstChild)
    if not meta.hasAttribute("xmlns:dc") and not pkg.hasAttribute("xmlns:dc"):
        meta.setAttribute("xmlns:dc", "http://purl.org/dc/elements/1.1/")

    def new(tag, text=None, **attrs):
        el = opf.createElement(tag)
        for k, v in attrs.items():
            el.setAttribute(k.replace("_", "-"), v)
        if text is not None:
            el.appendChild(opf.createTextNode(text))
        return el

    def after(ref, el):
        ref.parentNode.insertBefore(el, ref.nextSibling)

    n = 0
    for e in _elements(meta):
        role, file_as = e.getAttribute("opf:role"), e.getAttribute("opf:file-as")
        if role or file_as:
            if not e.getAttribute("id"):
                n += 1
                e.setAttribute("id", f"meta-{n}")
            if role:
                after(e, new("meta", role, refines="#" + e.getAttribute("id"), property="role", scheme="marc:relators"))
            if file_as:
                after(e, new("meta", file_as, refines="#" + e.getAttribute("id"), property="file-as"))
        for k in [k for k in e.attributes.keys() if k.startswith("opf:")]:
            e.removeAttribute(k)
    dates = [e for e in _elements(meta) if _name(e) == "dc:date"]
    for d in dates[1:]:
        meta.removeChild(d)
    if dates and not re.match(r"^\d{4}(-\d{2}(-\d{2}(T\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}:\d{2})?)?)?)?$", _text(dates[0]).strip()):
        meta.removeChild(dates[0])
    if not any(_name(e) == "dc:language" for e in _elements(meta)):
        meta.appendChild(new("dc:language", language or "und"))
    if not any(_name(e) == "dc:title" for e in _elements(meta)):
        meta.appendChild(new("dc:title", "Untitled"))
    uid_ref = pkg.getAttribute("unique-identifier")
    idents = [e for e in _elements(meta) if _name(e) == "dc:identifier"]
    if not any(not uid_ref or e.getAttribute("id") == uid_ref for e in idents):
        if idents and uid_ref:
            idents[0].setAttribute("id", uid_ref)
        else:
            i = uid_ref or "uid"
            meta.appendChild(new("dc:identifier", "urn:uuid:" + str(_uuid.uuid4()), id=i))
            pkg.setAttribute("unique-identifier", i)
    elif not uid_ref:
        if not idents[0].getAttribute("id"):
            idents[0].setAttribute("id", "uid")
        pkg.setAttribute("unique-identifier", idents[0].getAttribute("id"))
    items = [e for e in _elements(manifest) if _local(e) == "item"]
    cover = next((e.getAttribute("content") for e in _elements(meta) if _name(e) == "meta" and e.getAttribute("name") == "cover"), None)
    if cover:
        for it in items:
            if it.getAttribute("id") == cover and it.getAttribute("media-type").startswith("image/"):
                _add_prop(it, "cover-image")

    for it in items:
        if it.getAttribute("media-type") != "application/xhtml+xml":
            continue
        p = item_path(it)
        d = docs.get(p)
        if d is None and p in names:
            try:
                d = _parse(z.read(p))
            except Exception:
                continue
        if d is None:
            continue
        docs[p] = d
        if _all(d, "svg"):
            _add_prop(it, "svg")
        if _all(d, "script"):
            _add_prop(it, "scripted")
        if _all(d, "math"):
            _add_prop(it, "mathml")
        if any((e.getAttribute("src") or "").startswith(("http:", "https:")) for e in _all(d, "img", "audio", "video", "source", "iframe", "script")):
            _add_prop(it, "remote-resources")

    if any("nav" in (it.getAttribute("properties") or "").split() for it in items):
        return
    spine = _first(pkg, "spine")
    toc_id = spine.getAttribute("toc") if spine is not None else ""
    ncx_item = next((it for it in items if it.getAttribute("id") == toc_id), None) or next((it for it in items if it.getAttribute("media-type") == "application/x-dtbncx+xml"), None)
    ncx_path = item_path(ncx_item) if ncx_item is not None else None
    ncx = None
    if ncx_path and ncx_path in names:
        try:
            ncx = _parse(z.read(ncx_path))
        except Exception:
            ncx = None
    nav_dir = (ncx_path.rsplit("/", 1)[0] if "/" in ncx_path else "") if ncx_path else opf_dir
    nav_name, k = "nav.xhtml", 2
    while (f"{nav_dir}/{nav_name}" if nav_dir else nav_name) in names or (f"{nav_dir}/{nav_name}" if nav_dir else nav_name) in changed:
        nav_name = f"nav-{k}.xhtml"
        k += 1
    nav_path = f"{nav_dir}/{nav_name}" if nav_dir else nav_name
    title = next((_text(e) for e in _elements(meta) if _name(e) == "dc:title"), "")
    lang = next((_text(e).strip() for e in _elements(meta) if _name(e) == "dc:language"), "")
    out = ['<?xml version="1.0" encoding="UTF-8"?>', "<!DOCTYPE html>",
           '<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"'
           + (f' xml:lang="{_esc_attr(lang)}" lang="{_esc_attr(lang)}"' if lang and lang != "und" else "") + ">",
           f'<head><meta charset="utf-8"/><title>{_esc(title or "Contents")}</title></head>', "<body>",
           '<nav epub:type="toc" id="toc"><h1>Contents</h1>']
    nav_map = _first(ncx, "navMap") if ncx is not None else None
    points = [e for e in _elements(nav_map) if _local(e) == "navpoint"] if nav_map is not None else []

    def nav_points(pts):
        out.append("<ol>")
        for p in pts:
            label = _text(_first(p, "text")).strip() or "Untitled"
            content = next((e for e in _elements(p) if _local(e) == "content"), None)
            src = content.getAttribute("src") if content is not None else ""
            kids = [e for e in _elements(p) if _local(e) == "navpoint"]
            line = f'<li><a href="{_esc_attr(src)}">{_esc(label)}</a>' if src else f"<li><span>{_esc(label)}</span>"
            out.append(line)
            if kids:
                nav_points(kids)
            out.append("</li>")
        out.append("</ol>")
    if points:
        nav_points(points)
    else:
        out.append("<ol>")
        refs = [e for e in _elements(spine) if _local(e) == "itemref"] if spine is not None else []
        for i, ref in enumerate(refs):
            it = next((x for x in items if x.getAttribute("id") == ref.getAttribute("idref")), None)
            if it is None:
                continue
            p = item_path(it)
            d = docs.get(p)
            label = _text(_first(d, "h1", "h2", "h3", "title")).strip() if d is not None else ""
            out.append(f'<li><a href="{_esc_attr(rel_path(nav_dir, p))}">{_esc(label or f"Section {i + 1}")}</a></li>')
        out.append("</ol>")
    out.append("</nav>")
    page_list = _first(ncx, "pageList") if ncx is not None else None
    targets = [e for e in _elements(page_list) if _local(e) == "pagetarget"] if page_list is not None else []
    if targets:
        out.append('<nav epub:type="page-list" id="page-list" hidden="hidden"><ol>')
        for pt in targets:
            label = _text(_first(pt, "text")).strip() or pt.getAttribute("value")
            content = _first(pt, "content")
            src = content.getAttribute("src") if content is not None else ""
            if src:
                out.append(f'<li><a href="{_esc_attr(src)}">{_esc(label)}</a></li>')
        out.append("</ol></nav>")
    out += ["</body>", "</html>", ""]
    changed[nav_path] = "\n".join(out).encode("utf-8")
    # The NCX names the book by the package's identifier.
    uid = next((_text(e).strip() for e in _elements(meta) if _name(e) == "dc:identifier" and e.getAttribute("id") == pkg.getAttribute("unique-identifier")), "")
    if ncx is not None and uid:
        head = _first(ncx, "head")
        um = next((e for e in _elements(head) if e.getAttribute("name") == "dtb:uid"), None) if head is not None else None
        if um is not None and um.getAttribute("content").strip() != uid:
            um.setAttribute("content", uid)
            changed[ncx_path] = _serialize(ncx).encode("utf-8")
    el = opf.createElement("item")
    el.setAttribute("id", free_id("nav"))
    el.setAttribute("href", rel_path(opf_dir, nav_path))
    el.setAttribute("media-type", "application/xhtml+xml")
    el.setAttribute("properties", "nav")
    manifest.appendChild(el)


# ------------------------------------------------------------------ audio

def to_m4a(src, dst, progress=lambda frac: None, stop=None):
    """Any audio FFmpeg reads, as M4A (AAC-LC, mono, 64 kbit/s): the same length, so the sync map still fits."""
    import av
    tmp = dst + ".part"
    with av.open(src) as inp:
        st = inp.streams.audio[0]
        rate = st.rate or st.codec_context.sample_rate or 44100
        out_rate = rate if rate in AAC_RATES else (48000 if rate > 48000 else 44100)
        dur = float(inp.duration / av.time_base) if inp.duration else 0.0
        out = av.open(tmp, "w", format="mp4")
        try:
            o = out.add_stream("aac", rate=out_rate)
            o.bit_rate = 64000
            try:
                o.layout = "mono"
            except Exception:
                o.codec_context.layout = "mono"
            res = av.AudioResampler(format="fltp", layout="mono", rate=out_rate)
            last = 0.0
            for frame in inp.decode(st):
                if stop is not None and stop.is_set():
                    raise InterruptedError("Stopped.")
                for f in res.resample(frame):
                    f.pts = None
                    for pkt in o.encode(f):
                        out.mux(pkt)
                t = float(frame.time or 0)
                if dur and t - last > 30:
                    last = t
                    progress(min(0.99, t / dur))
            for f in res.resample(None):
                f.pts = None
                for pkt in o.encode(f):
                    out.mux(pkt)
            for pkt in o.encode(None):
                out.mux(pkt)
        finally:
            out.close()
    os.replace(tmp, dst)
    progress(1.0)
