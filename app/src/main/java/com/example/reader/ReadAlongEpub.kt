package com.example.reader

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.DocumentType
import org.jsoup.nodes.Element
import org.jsoup.nodes.Entities
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Builds a read-along EPUB (EPUB 3 Media Overlays) from an EPUB, its audiobook and the app's sync map: the audio
 * files go inside, each sentence of the map gets an id in the text, and one SMIL file per chapter says where in the
 * audio each sentence is. Reading apps that support Media Overlays (Apple Books on iPhone, iPad and Mac, Thorium,
 * and others) then read the book aloud with the sentence highlighted.
 *
 * Pure JVM (no Android), so it can be tested; [AudiobookEpub] gathers the files on the tablet and calls it.
 * Marginalia Companion has the same builder in Python (companion/epub_export.py).
 */
object ReadAlongEpub {
    /** Elements a sentence's <span> may not reach across (the sentence then falls back to its paragraph). */
    private val BLOCKS = setOf(
        "p", "li", "div", "blockquote", "h1", "h2", "h3", "h4", "h5", "h6", "td", "th", "dd", "dt", "figcaption", "section",
        "aside", "pre", "ul", "ol", "dl", "table", "thead", "tbody", "tfoot", "tr", "figure", "hr", "nav", "header",
        "footer", "article", "main", "body", "html", "address", "details", "summary", "hgroup", "caption"
    )

    /** Audio formats every Media Overlays reader plays (Apple Books plays MP3 and AAC, not OGG, Opus, FLAC or WAV). */
    val PLAYABLE_AUDIO = setOf("mp3", "m4a", "m4b", "mp4", "aac")

    data class Options(val upgradeToEpub3: Boolean = true)
    /** One audio file of the audiobook, on the audiobook's timeline (the sync map's times). */
    data class Audio(val file: File, val startMs: Long, val durationMs: Long)
    data class Result(val file: File, val sentences: Int, val placed: Int, val wholeParagraphs: Int, val upgraded: Boolean, val epubVersion: String)

    /** The EPUB's package version ("2.0", "3.0"; "" when unknown). */
    fun epubVersion(src: File): String = runCatching {
        ZipFile(src).use { zip ->
            val opfPath = opfPath(zip) ?: return ""
            val head = zip.getInputStream(zip.getEntry(opfPath)).use { ins -> val b = ByteArray(4096); var n = 0; while (n < b.size) { val k = ins.read(b, n, b.size - n); if (k < 0) break; n += k }; b.copyOf(n) }.toString(Charsets.UTF_8)
            Regex("<(?:\\w+:)?package\\b[^>]*?\\bversion\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.DOT_MATCHES_ALL).find(head)?.groupValues?.get(1).orEmpty()
        }
    }.getOrDefault("")

    fun isEpub3(version: String) = version.trim().substringBefore('.').toIntOrNull()?.let { it >= 3 } == true

    private fun opfPath(zip: ZipFile): String? {
        val container = zip.getEntry("META-INF/container.xml") ?: return null
        return Regex("full-path\\s*=\\s*\"([^\"]+)\"").find(zip.getInputStream(container).readBytes().toString(Charsets.UTF_8))?.groupValues?.get(1)
    }

    private fun xml(text: String): Document = Jsoup.parse(text, "", Parser.xmlParser()).apply {
        outputSettings().syntax(Document.OutputSettings.Syntax.xml).prettyPrint(false).escapeMode(Entities.EscapeMode.xhtml).charset(Charsets.UTF_8)
    }

    private fun ancestors(n: Node): List<Element> { val out = ArrayList<Element>(); var p = n.parent(); while (p is Element) { out += p; p = p.parent() }; return out }

    private fun isPageMarker(e: Element) = e.attr("epub:type").split(' ').contains("pagebreak") || e.attr("role").split(' ').contains("doc-pagebreak")

    fun build(src: File, map: JSONObject, parts: List<Audio>, opts: Options, out: File, progress: (String) -> Unit = {}, frac: (Double) -> Unit = {}): Result {
        require(map.optString("kind") == "epub") { "The sync map was made for another file. Sync again." }
        require(parts.isNotEmpty()) { "The audiobook has no files." }
        val sents = map.optJSONArray("sentences") ?: throw IllegalArgumentException("The sync map is empty.")
        val total = parts.sumOf { it.durationMs }

        ZipFile(src).use { zip ->
            // The package document (OPF) and its folder.
            val opfPath = opfPath(zip) ?: throw IllegalArgumentException("Not a valid EPUB (no package file).")
            val opfDir = opfPath.substringBeforeLast('/', "")
            val opf = xml(zip.getInputStream(zip.getEntry(opfPath) ?: throw IllegalArgumentException("Not a valid EPUB (no package file).")).readBytes().toString(Charsets.UTF_8))
            val pkg = opf.selectFirst("package") ?: throw IllegalArgumentException("Not a valid EPUB (no package).")
            val version = pkg.attr("version")
            val manifest = opf.selectFirst("manifest") ?: throw IllegalArgumentException("Not a valid EPUB (no manifest).")
            val items = manifest.select("item")
            fun full(href: String) = if (opfDir.isEmpty()) href else "$opfDir/$href"
            fun itemPath(item: Element) = full(java.net.URLDecoder.decode(item.attr("href").substringBefore('#').replace("+", "%2B"), "UTF-8"))
            val upgrade = opts.upgradeToEpub3 && !isEpub3(version)
            val ids = items.map { it.id() }.toMutableSet()
            fun freeId(base: String): String { var id = base; var n = 2; while (id in ids) id = "$base-${n++}"; ids += id; return id }

            // Sentences by chapter file (its name), in order.
            data class S(val i: Int, val t: Long, val x: String, var id: String = "")
            val byFile = LinkedHashMap<String, MutableList<S>>()
            for (k in 0 until sents.length()) {
                val o = sents.getJSONObject(k); val l = o.optJSONObject("l") ?: continue
                val name = l.optString("h").substringAfterLast('/'); if (name.isBlank()) continue
                byFile.getOrPut(name) { ArrayList() } += S(k, o.optLong("t"), o.optString("x"))
            }
            val nextT = LongArray(sents.length()) { k -> if (k + 1 < sents.length()) sents.getJSONObject(k + 1).optLong("t") else total }

            // Audio inside the book: audio/01.mp3 …
            val audioNames = parts.mapIndexed { i, p ->
                val ext = p.file.extension.lowercase(Locale.ROOT).let { if (it == "m4b" || it == "mp4") "m4a" else it }
                "audio/%02d.%s".format(i + 1, ext)
            }
            fun clip(ms: Long): Pair<Int, Long> { val i = parts.indexOfLast { it.startMs <= ms }.coerceAtLeast(0); return i to (ms - parts[i].startMs).coerceAtLeast(0) }
            fun secs(ms: Long) = String.format(Locale.US, "%.3fs", ms / 1000.0)

            val changed = LinkedHashMap<String, ByteArray>()   // zip path → new bytes
            val docs = HashMap<String, Document>()              // content documents changed (kept parsed for the upgrade)
            val smils = ArrayList<Triple<String, String, Long>>()  // (zip path, manifest id, duration)
            var placed = 0; var counter = 0; var wholeParagraphs = 0
            var chapter = 0
            for ((name, list) in byFile) {
                frac(0.3 * chapter++ / byFile.size)   // the text: the first 30 %; copying the audio in: the rest
                val item = items.firstOrNull { it.attr("href").substringBefore('#').substringAfterLast('/').let { h -> h == name || java.net.URLDecoder.decode(h, "UTF-8") == name } } ?: continue
                val path = itemPath(item)
                val entry = zip.getEntry(path) ?: continue
                progress("Marking the sentences in $name…")
                val html = xml(zip.getInputStream(entry).readBytes().toString(Charsets.UTF_8))
                val body = html.selectFirst("body") ?: continue
                // The text of the chapter, with where each piece comes from (a page marker's own text, such as its
                // number, is not part of the sentences).
                val nodes = ArrayList<TextNode>(); val starts = ArrayList<Int>(); val all = StringBuilder()
                NodeTraversor.traverse(NodeVisitor { node, _ ->
                    if (node is TextNode && ancestors(node).none { isPageMarker(it) }) { starts += all.length; nodes += node; all.append(node.wholeText) }
                }, body)
                if (nodes.isEmpty()) continue
                val (norm, back) = normMap(all.toString())
                fun nodeAt(pos: Int): Int { var lo = 0; var hi = starts.size - 1; while (lo < hi) { val mid = (lo + hi + 1) ushr 1; if (starts[mid] <= pos) lo = mid else hi = mid - 1 }; return lo }
                data class Place(val s: S, val a: Int, val oa: Int, val b: Int, val ob: Int)
                val places = ArrayList<Place>(); var cursor = 0
                for (s in list.sortedBy { it.i }) {
                    val q = normMap(s.x).first.trim(); if (q.length < 3) continue
                    val at = norm.indexOf(q.take(40), cursor).takeIf { it >= 0 } ?: continue
                    var end = (at + q.length - 1).coerceAtMost(norm.length - 1)
                    if (q.length > 40) norm.indexOf(q.takeLast(20), at).takeIf { it in at..(at + q.length + 40) }?.let { end = it + 19 }
                    cursor = end + 1
                    val sa = back[at]; val sb = back[end] + 1
                    val a = nodeAt(sa); val b = nodeAt(sb - 1)
                    places += Place(s, a, sa - starts[a], b, sb - starts[b])
                }
                // Applied from the end, so the offsets found above stay right.
                for (p in places.asReversed()) {
                    val id = "mls${++counter}"
                    if (p.a == p.b) {
                        val n = nodes[p.a]
                        if (p.ob < n.wholeText.length) n.splitText(p.ob)
                        val mid = if (p.oa > 0) n.splitText(p.oa) else n
                        mid.wrap("<span id=\"$id\"></span>")
                        p.s.id = id
                    } else if (wrapRange(nodes[p.a], p.oa, nodes[p.b], p.ob, id)) {
                        // Across a page marker, a link or italics: one <span> around it all.
                        p.s.id = id
                    } else {
                        // Crossing the edge of other markup: the sentence's paragraph stands for it.
                        val parent = nodes[p.a].parent() as? Element ?: continue
                        val block = (listOf(parent) + parent.parents()).firstOrNull { it.normalName() in BLOCKS && it.normalName() != "body" } ?: continue
                        if (block.id().isBlank()) block.attr("id", id)
                        p.s.id = block.id()
                        wholeParagraphs++
                    }
                    placed++
                }
                html.selectFirst("head")?.appendElement("style")?.attr("type", "text/css")?.text(".-epub-media-overlay-active { background-color: #fff3a0; }")
                docs[path] = html

                // The chapter's SMIL: one <par> per sentence, in reading order.
                val smilPath = (path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }) + name.substringBeforeLast('.') + ".smil"
                val textRel = name
                val sb2 = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<smil xmlns=\"http://www.w3.org/ns/SMIL\" xmlns:epub=\"http://www.idpf.org/2007/ops\" version=\"3.0\">\n<body>\n<seq id=\"seq1\" epub:textref=\"").append(escAttr(textRel)).append("\">\n")
                var dur = 0L; var par = 0
                for (s in list.filter { it.id.isNotBlank() }.sortedBy { it.t }) {
                    val (fi, from) = clip(s.t)
                    val to = minOf(nextT[s.i], parts[fi].startMs + parts[fi].durationMs) - parts[fi].startMs
                    if (to <= from) continue
                    dur += to - from
                    sb2.append("<par id=\"par${++par}\"><text src=\"").append(escAttr(textRel)).append('#').append(s.id).append("\"/><audio src=\"")
                        .append(relPath(smilPath.substringBeforeLast('/', ""), full(audioNames[fi]))).append("\" clipBegin=\"").append(secs(from)).append("\" clipEnd=\"").append(secs(to)).append("\"/></par>\n")
                }
                sb2.append("</seq>\n</body>\n</smil>\n")
                if (par == 0) continue
                val smilId = freeId("mo-" + name.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9_-]"), "_"))
                changed[smilPath] = sb2.toString().toByteArray(Charsets.UTF_8)
                smils += Triple(smilPath, smilId, dur)
                item.attr("media-overlay", smilId)
                manifest.appendElement("item").attr("id", smilId).attr("href", relPath(opfDir, smilPath)).attr("media-type", "application/smil+xml")
            }
            require(smils.isNotEmpty()) { "None of the sentences could be found in the EPUB's text. Sync again with this EPUB as the main file." }

            // The package: the audio, the SMIL files and their durations.
            audioNames.forEachIndexed { i, a ->
                val type = when (a.substringAfterLast('.')) { "mp3" -> "audio/mpeg"; "m4a", "aac" -> "audio/mp4"; "ogg", "oga", "opus" -> "audio/ogg"; "flac" -> "audio/flac"; "wav" -> "audio/wav"; else -> "application/octet-stream" }
                manifest.appendElement("item").attr("id", freeId("mo-audio-${i + 1}")).attr("href", relPath(opfDir, full(a))).attr("media-type", type)
            }
            if (upgrade) {
                progress("Upgrading the book to EPUB 3…")
                upgradeToEpub3(zip, opf, opfPath, docs, changed, map.optString("language"), ::freeId)
            } else if (isEpub3(version)) {
                // Printed pages marked in the text but not listed: the list added, so reading apps show those numbers.
                manifest.select("item").firstOrNull { it.attr("properties").split(' ').contains("nav") }?.let { navItem ->
                    val navPath = itemPath(navItem)
                    val nav = docs[navPath] ?: zip.getEntry(navPath)?.let { e -> runCatching { xml(zip.getInputStream(e).readBytes().toString(Charsets.UTF_8)) }.getOrNull() }
                    val body = nav?.selectFirst("body")
                    if (nav != null && body != null && nav.select("nav").none { it.attr("epub:type").split(' ').contains("page-list") || it.attr("role") == "doc-pagelist" }) {
                        val list = pageListFromMarkers(opf, opfPath, navPath.substringBeforeLast('/', "")) { p ->
                            docs[p] ?: zip.getEntry(p)?.let { e -> runCatching { xml(zip.getInputStream(e).readBytes().toString(Charsets.UTF_8)) }.getOrNull() }?.also { docs[p] = it }
                        }
                        if (list != null) { body.append(list); docs[navPath] = nav }
                    }
                }
            }
            val meta = opf.selectFirst("metadata")
            if (meta != null) {
                meta.select("meta[property^=media:]").remove()
                smils.forEach { (_, id, d) -> meta.appendElement("meta").attr("property", "media:duration").attr("refines", "#$id").text(clock(d)) }
                meta.appendElement("meta").attr("property", "media:duration").text(clock(smils.sumOf { it.third }))
                meta.appendElement("meta").attr("property", "media:active-class").text("-epub-media-overlay-active")
                if (isEpub3(pkg.attr("version"))) {
                    meta.select("meta[property=dcterms:modified]").remove()
                    meta.appendElement("meta").attr("property", "dcterms:modified").text(nowW3c())
                }
            }
            for ((p, d) in docs) changed[p] = serialize(d, upgrade).toByteArray(Charsets.UTF_8)
            changed[opfPath] = opf.outerHtml().toByteArray(Charsets.UTF_8)

            // The new EPUB: mimetype first and stored, then everything else, then the audio (not compressed again).
            val tmp = File(out.parentFile, ".${out.name}.part")
            progress("Writing the EPUB…")
            ZipOutputStream(tmp.outputStream().buffered(1 shl 16)).use { zo ->
                val mt = "application/epub+zip".toByteArray()
                zo.putNextEntry(ZipEntry("mimetype").apply { method = ZipEntry.STORED; size = mt.size.toLong(); compressedSize = mt.size.toLong(); crc = CRC32().apply { update(mt) }.value })
                zo.write(mt); zo.closeEntry()
                zo.setLevel(Deflater.DEFAULT_COMPRESSION)
                val seen = HashSet<String>()
                val audioPaths = audioNames.map { full(it) }.toSet()
                for (e in zip.entries()) {
                    if (e.name == "mimetype" || e.isDirectory || e.name in audioPaths || !seen.add(e.name)) continue
                    zo.putNextEntry(ZipEntry(e.name))
                    val repl = changed.remove(e.name)
                    if (repl != null) zo.write(repl) else zip.getInputStream(e).use { it.copyTo(zo, 1 shl 16) }
                    zo.closeEntry()
                }
                for ((name, bytes) in changed) { if (!seen.add(name)) continue; zo.putNextEntry(ZipEntry(name)); zo.write(bytes); zo.closeEntry() }
                zo.setLevel(Deflater.NO_COMPRESSION)
                val audioBytes = parts.sumOf { it.file.length() }.coerceAtLeast(1); var copied = 0L
                parts.forEachIndexed { i, p ->
                    progress("Adding the audio ${i + 1} of ${parts.size}…")
                    zo.putNextEntry(ZipEntry(full(audioNames[i])))
                    p.file.inputStream().use { inp ->
                        val buf = ByteArray(1 shl 16); var lastShown = 0L
                        while (true) { val n = inp.read(buf); if (n < 0) break; zo.write(buf, 0, n); copied += n
                            if (copied - lastShown > 4_000_000) { lastShown = copied; frac(0.3 + 0.7 * copied / audioBytes) } }
                    }
                    zo.closeEntry()
                }
            }
            if (out.exists()) out.delete()
            if (!tmp.renameTo(out)) { tmp.copyTo(out, overwrite = true); tmp.delete() }
            return Result(out, sents.length(), placed, wholeParagraphs, upgrade, version)
        }
    }

    /**
     * One <span id> around a sentence that runs over several text pieces: across a page marker, a line break, or
     * whole inline elements (a link, italics). False when the sentence starts or ends partway into an element
     * (it cannot be wrapped without cutting that element in two) or crosses a paragraph's edge.
     */
    fun wrapRange(start: TextNode, oa: Int, end: TextNode, ob: Int, id: String): Boolean {
        val startChain = listOf<Node>(start) + ancestors(start)
        val endChain = listOf<Node>(end) + ancestors(end)
        val common = startChain.firstOrNull { it is Element && it in endChain } as? Element ?: return false
        if (common.normalName() in setOf("body", "html", "head")) return false
        val startTop = startChain[startChain.indexOf(common) - 1]
        val endTop = endChain[endChain.indexOf(common) - 1]
        val si = startTop.siblingIndex(); val ei = endTop.siblingIndex()
        if (si > ei) return false
        val between = common.childNodes().subList(si, ei + 1)
        if (between.any { it is Element && it.normalName() in BLOCKS }) return false
        // Starting inside an inline element: only from its very beginning; ending inside one: only at its very end.
        if (startTop !== start && (oa != 0 || textBefore(startTop as Element, start).isNotBlank())) return false
        if (endTop !== end && (ob != end.wholeText.length || textAfter(endTop as Element, end).isNotBlank())) return false
        var first: Node = startTop
        if (startTop === start && oa > 0) first = start.splitText(oa)
        if (endTop === end && ob < end.wholeText.length) end.splitText(ob)
        val last: Node = endTop
        val moving = ArrayList<Node>(); var n: Node? = first
        while (n != null) { moving += n; if (n === last) break; n = n.nextSibling() }
        if (moving.lastOrNull() !== last) return false
        val span = Element("span").attr("id", id)
        first.before(span)
        for (m in moving) span.appendChild(m)
        return true
    }

    private fun textBefore(root: Element, node: TextNode): String {
        val sb = StringBuilder(); var done = false
        NodeTraversor.traverse(NodeVisitor { n, _ -> if (n === node) done = true; if (!done && n is TextNode) sb.append(n.wholeText) }, root)
        return sb.toString()
    }

    private fun textAfter(root: Element, node: TextNode): String {
        val sb = StringBuilder(); var seen = false
        NodeTraversor.traverse(NodeVisitor { n, _ -> if (seen && n is TextNode) sb.append(n.wholeText); if (n === node) seen = true }, root)
        return sb.toString()
    }

    /** A content document as XHTML text; for EPUB 3, with the HTML5 doctype EPUB 3 asks for. */
    private fun serialize(d: Document, epub3: Boolean): String {
        if (epub3) {
            d.childNodes().filterIsInstance<DocumentType>().forEach { it.remove() }
            d.selectFirst("html")?.let { h ->
                if (!h.hasAttr("xmlns")) h.attr("xmlns", "http://www.w3.org/1999/xhtml")
                if (!h.hasAttr("xmlns:epub")) h.attr("xmlns:epub", "http://www.idpf.org/2007/ops")
            }
        }
        var s = d.outerHtml()
        if (epub3) {
            // The doctype right after the XML declaration (or first).
            val decl = Regex("^\\s*<\\?xml[^>]*\\?>").find(s)
            s = if (decl != null) s.substring(0, decl.range.last + 1) + "\n<!DOCTYPE html>" + s.substring(decl.range.last + 1)
            else "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE html>\n" + s.trimStart()
        }
        return s
    }

    /**
     * An EPUB 2 book made EPUB 3: package version 3.0 and the metadata EPUB 3 asks for, a navigation document built
     * from the NCX (its table of contents and its page list, so printed page numbers stay), and content documents
     * with the HTML5 doctype. The NCX stays for older reading apps.
     */
    private fun upgradeToEpub3(zip: ZipFile, opf: Document, opfPath: String, docs: HashMap<String, Document>, changed: HashMap<String, ByteArray>,
                               language: String, freeId: (String) -> String) {
        val opfDir = opfPath.substringBeforeLast('/', "")
        fun full(href: String) = if (opfDir.isEmpty()) href else "$opfDir/$href"
        fun itemPath(item: Element) = full(java.net.URLDecoder.decode(item.attr("href").substringBefore('#').replace("+", "%2B"), "UTF-8"))
        val pkg = opf.selectFirst("package")!!
        pkg.attr("version", "3.0")
        if (!pkg.hasAttr("xmlns")) pkg.attr("xmlns", "http://www.idpf.org/2007/opf")
        val manifest = opf.selectFirst("manifest")!!
        val meta = opf.selectFirst("metadata") ?: pkg.prependElement("metadata")
        if (!meta.hasAttr("xmlns:dc") && !pkg.hasAttr("xmlns:dc")) meta.attr("xmlns:dc", "http://purl.org/dc/elements/1.1/")

        // Metadata: EPUB 2's opf: attributes become EPUB 3 refinements; one date, in the W3C format.
        var n = 0
        for (e in meta.children().toList()) {
            val role = e.attr("opf:role"); val fileAs = e.attr("opf:file-as")
            if (role.isNotBlank() || fileAs.isNotBlank()) {
                if (e.id().isBlank()) e.attr("id", "meta-${++n}")
                if (role.isNotBlank()) e.after(Element("meta").attr("refines", "#${e.id()}").attr("property", "role").attr("scheme", "marc:relators").text(role))
                if (fileAs.isNotBlank()) e.after(Element("meta").attr("refines", "#${e.id()}").attr("property", "file-as").text(fileAs))
            }
            e.attributes().toList().filter { it.key.startsWith("opf:") }.forEach { e.removeAttr(it.key) }
        }
        val dates = meta.children().filter { it.normalName() == "dc:date" }
        dates.drop(1).forEach { it.remove() }
        dates.firstOrNull()?.let { if (!Regex("^\\d{4}(-\\d{2}(-\\d{2}(T\\d{2}:\\d{2}(:\\d{2}(\\.\\d+)?)?(Z|[+-]\\d{2}:\\d{2})?)?)?)?$").matches(it.text().trim())) it.remove() }
        if (meta.children().none { it.normalName() == "dc:language" })
            meta.appendElement("dc:language").text(language.ifBlank { "und" })
        if (meta.children().none { it.normalName() == "dc:title" }) meta.appendElement("dc:title").text("Untitled")
        val uidRef = pkg.attr("unique-identifier")
        if (meta.children().none { it.normalName() == "dc:identifier" && (uidRef.isBlank() || it.id() == uidRef) }) {
            val first = meta.children().firstOrNull { it.normalName() == "dc:identifier" }
            if (first != null && uidRef.isNotBlank()) first.attr("id", uidRef)
            else { val id = uidRef.ifBlank { "uid" }; meta.appendElement("dc:identifier").attr("id", id).text("urn:uuid:" + java.util.UUID.randomUUID()); pkg.attr("unique-identifier", id) }
        } else if (uidRef.isBlank()) {
            val first = meta.children().first { it.normalName() == "dc:identifier" }
            if (first.id().isBlank()) first.attr("id", "uid")
            pkg.attr("unique-identifier", first.id())
        }
        // The cover image, marked the EPUB 3 way too.
        meta.children().firstOrNull { it.normalName() == "meta" && it.attr("name") == "cover" }?.attr("content")?.let { cid ->
            manifest.select("item").firstOrNull { it.id() == cid && it.attr("media-type").startsWith("image/") }?.let { addProp(it, "cover-image") }
        }

        // Content documents: HTML5 doctype, and the properties EPUB 3 asks for.
        for (item in manifest.select("item")) {
            val type = item.attr("media-type")
            if (type != "application/xhtml+xml") continue
            val path = itemPath(item)
            val d = docs[path] ?: zip.getEntry(path)?.let { e -> runCatching { xml(zip.getInputStream(e).readBytes().toString(Charsets.UTF_8)) }.getOrNull() } ?: continue
            docs[path] = d
            if (d.selectFirst("svg") != null) addProp(item, "svg")
            if (d.selectFirst("script") != null) addProp(item, "scripted")
            if (d.selectFirst("math, m|math") != null) addProp(item, "mathml")
            if (d.select("[src^=http:], [src^=https:]").isNotEmpty()) addProp(item, "remote-resources")
        }

        // The navigation document, from the NCX.
        if (manifest.select("item").none { it.attr("properties").split(' ').contains("nav") }) {
            val spine = opf.selectFirst("spine")
            val ncxItem = manifest.select("item").firstOrNull { it.id() == spine?.attr("toc") } ?: manifest.select("item").firstOrNull { it.attr("media-type") == "application/x-dtbncx+xml" }
            val ncxPath = ncxItem?.let { itemPath(it) }
            val ncx = ncxPath?.let { p -> zip.getEntry(p)?.let { xml(zip.getInputStream(it).readBytes().toString(Charsets.UTF_8)) } }
            val navDir = ncxPath?.substringBeforeLast('/', "") ?: opfDir
            var navName = "nav.xhtml"; var k = 2
            while (zip.getEntry(if (navDir.isEmpty()) navName else "$navDir/$navName") != null || changed.containsKey(if (navDir.isEmpty()) navName else "$navDir/$navName")) navName = "nav-${k++}.xhtml"
            val navPath = if (navDir.isEmpty()) navName else "$navDir/$navName"
            val title = meta.children().firstOrNull { it.normalName() == "dc:title" }?.text().orEmpty()
            val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE html>\n<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\"")
            val lang = meta.children().firstOrNull { it.normalName() == "dc:language" }?.text()?.trim().orEmpty()
            if (lang.isNotBlank() && lang != "und") sb.append(" xml:lang=\"").append(escAttr(lang)).append("\" lang=\"").append(escAttr(lang)).append('"')
            sb.append(">\n<head><meta charset=\"utf-8\"/><title>").append(escText(title.ifBlank { "Contents" })).append("</title></head>\n<body>\n<nav epub:type=\"toc\" id=\"toc\"><h1>")
                .append("Contents</h1>\n")
            val navMap = ncx?.selectFirst("navMap")
            val points = navMap?.children()?.filter { it.tagName().equals("navPoint", true) }.orEmpty()
            if (points.isNotEmpty()) appendNavPoints(sb, points)
            else {
                // No NCX: the reading order stands for the contents.
                sb.append("<ol>\n")
                spine?.select("itemref")?.forEachIndexed { i, ref ->
                    val it2 = manifest.select("item").firstOrNull { it.id() == ref.attr("idref") } ?: return@forEachIndexed
                    val p = itemPath(it2)
                    val label = docs[p]?.selectFirst("h1, h2, h3, title")?.text()?.takeIf { it.isNotBlank() } ?: "Section ${i + 1}"
                    sb.append("<li><a href=\"").append(escAttr(relPath(navDir, p))).append("\">").append(escText(label)).append("</a></li>\n")
                }
                sb.append("</ol>\n")
            }
            sb.append("</nav>\n")
            val pages = ncx?.selectFirst("pageList")?.children()?.filter { it.tagName().equals("pageTarget", true) }.orEmpty()
            if (pages.isNotEmpty()) {
                sb.append("<nav epub:type=\"page-list\" id=\"page-list\" hidden=\"hidden\"><ol>\n")
                for (pt in pages) {
                    val label = pt.selectFirst("navLabel text")?.text()?.trim().orEmpty().ifBlank { pt.attr("value") }
                    val src = pt.selectFirst("content")?.attr("src").orEmpty(); if (src.isBlank()) continue
                    sb.append("<li><a href=\"").append(escAttr(src)).append("\">").append(escText(label)).append("</a></li>\n")
                }
                sb.append("</ol></nav>\n")
            } else pageListFromMarkers(opf, opfPath, navDir) { docs[it] }?.let { sb.append(it) }
            sb.append("</body>\n</html>\n")
            changed[navPath] = sb.toString().toByteArray(Charsets.UTF_8)
            // The NCX names the book by the package's identifier.
            val uid = meta.children().firstOrNull { it.normalName() == "dc:identifier" && it.id() == pkg.attr("unique-identifier") }?.text()?.trim()
            val uidMeta = ncx?.select("head > meta")?.firstOrNull { it.attr("name") == "dtb:uid" }
            if (ncx != null && ncxPath != null && !uid.isNullOrBlank() && uidMeta != null && uidMeta.attr("content").trim() != uid) {
                uidMeta.attr("content", uid)
                changed[ncxPath] = ncx.outerHtml().toByteArray(Charsets.UTF_8)
            }
            manifest.appendElement("item").attr("id", freeId("nav")).attr("href", relPath(opfDir, navPath)).attr("media-type", "application/xhtml+xml").attr("properties", "nav")
        }
    }

    private fun appendNavPoints(sb: StringBuilder, points: List<Element>) {
        sb.append("<ol>\n")
        for (p in points) {
            val label = p.selectFirst("navLabel text")?.text()?.trim().orEmpty().ifBlank { "Untitled" }
            val src = p.children().firstOrNull { it.normalName() == "content" }?.attr("src").orEmpty()
            sb.append("<li>")
            if (src.isNotBlank()) sb.append("<a href=\"").append(escAttr(src)).append("\">").append(escText(label)).append("</a>")
            else sb.append("<span>").append(escText(label)).append("</span>")
            val kids = p.children().filter { it.tagName().equals("navPoint", true) }
            if (kids.isNotEmpty()) { sb.append('\n'); appendNavPoints(sb, kids) }
            sb.append("</li>\n")
        }
        sb.append("</ol>\n")
    }

    private fun addProp(item: Element, prop: String) {
        val ps = item.attr("properties").split(' ').filter { it.isNotBlank() }
        if (prop !in ps) item.attr("properties", (ps + prop).joinToString(" "))
    }

    /**
     * A nav page-list from the printed-page markers in the text (in reading order), for a book whose pages are marked
     * but not listed: without a list, Apple Books and other apps number the pages themselves. A marker without an id
     * gets one. Null when the book has no markers.
     */
    private fun pageListFromMarkers(opf: Document, opfPath: String, navDir: String, doc: (String) -> Document?): String? {
        val opfDir = opfPath.substringBeforeLast('/', "")
        val manifest = opf.selectFirst("manifest") ?: return null
        val sb = StringBuilder(); var n = 0
        for (ref in opf.selectFirst("spine")?.select("itemref").orEmpty()) {
            val item = manifest.select("item").firstOrNull { it.id() == ref.attr("idref") } ?: continue
            if (item.attr("media-type") != "application/xhtml+xml") continue
            val href = java.net.URLDecoder.decode(item.attr("href").substringBefore('#').replace("+", "%2B"), "UTF-8")
            val path = if (opfDir.isEmpty()) href else "$opfDir/$href"
            val d = doc(path) ?: continue
            for (m in d.select("*").filter { isPageMarker(it) }) {
                val label = EpubPageMarks.cleanLabel(m.attr("title").ifBlank { m.attr("aria-label") }.ifBlank { m.text() })
                if (label.isBlank()) continue
                if (m.id().isBlank()) { var id: String; do { id = "mlpage-${++n}" } while (d.getElementById(id) != null); m.attr("id", id) }
                sb.append("<li><a href=\"").append(escAttr(relPath(navDir, path) + "#" + m.id())).append("\">").append(escText(label)).append("</a></li>\n")
            }
        }
        return if (sb.isEmpty()) null else "<nav epub:type=\"page-list\" id=\"page-list\" hidden=\"hidden\"><ol>\n$sb</ol></nav>\n"
    }

    private fun escText(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    private fun escAttr(s: String) = escText(s).replace("\"", "&quot;")

    fun clock(ms: Long): String = String.format(Locale.US, "%d:%02d:%02d.%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)

    private fun nowW3c(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    /** Text folded for matching (lowercase, no accents, letters and digits, single spaces), with each folded char's place in [s]. */
    fun normMap(s: String): Pair<String, IntArray> {
        val out = StringBuilder(s.length); val map = IntArray(s.length * 2 + 1); var n = 0
        for (i in s.indices) {
            val c = s[i]
            val f = if (Character.isLetterOrDigit(c)) java.text.Normalizer.normalize(c.lowercaseChar().toString(), java.text.Normalizer.Form.NFKD).filter { Character.isLetterOrDigit(it) } else " "
            for (ch in f) { if (ch == ' ' && (out.isEmpty() || out[out.length - 1] == ' ')) continue; if (n < map.size) map[n] = i; n++; out.append(ch) }
        }
        return out.toString() to map.copyOf(maxOf(n, 1))
    }

    /** The path of [target] (a zip path) relative to the folder [fromDir] (a zip path, "" for the root). */
    fun relPath(fromDir: String, target: String): String {
        val a = fromDir.split('/').filter { it.isNotEmpty() }; val b = target.split('/').filter { it.isNotEmpty() }
        var k = 0; while (k < a.size && k < b.size - 1 && a[k] == b[k]) k++
        return (List(a.size - k) { ".." } + b.drop(k)).joinToString("/")
    }
}
