"""
Checks the read-along EPUB builder (epub_export.py, the same as ReadAlongEpub.kt on the tablet): sentences wrapped
across page markers and italics, the fallback to the paragraph, an EPUB 2 book upgraded to EPUB 3 with its page
list, and an EPUB 3 book with its audio in two files. With EPUBCHECK set to epubcheck.jar, the books built are
also checked against the EPUB rules. Run: python3 companion/tests/epub_export_test.py
"""
import os, re, subprocess, sys, tempfile, zipfile
here = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(here))
import epub_export as ee  # noqa: E402

tmp = tempfile.mkdtemp()
CONTAINER = '<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="{}" media-type="application/oebps-package+xml"/></rootfiles></container>'


def epub(path, opf_path, files):
    with zipfile.ZipFile(path, "w") as z:
        z.writestr(zipfile.ZipInfo("mimetype"), "application/epub+zip", compress_type=zipfile.ZIP_STORED)
        z.writestr("META-INF/container.xml", CONTAINER.format(opf_path))
        for k, v in files.items():
            z.writestr(k, v)


# A silent MP3 frame is enough for the structure (the checks do not play it).
audio = os.path.join(tmp, "a.mp3")
open(audio, "wb").write(bytes.fromhex("fffb9064") + bytes(413))

ch1 = """<?xml version="1.0" encoding="utf-8"?>
<!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.1//EN" "http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd">
<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Chapter One</title></head><body>
<h1>Chapter One</h1>
<p>It was a dark&nbsp;night. The rain fell on the <i>old roof</i> of the house<span epub:type="pagebreak" xmlns:epub="http://www.idpf.org/2007/ops" id="p2" title="2"></span> all evening long.</p>
<p>She <em>opened the door and</em> looked out. Nobody was there at all.</p>
<p>Start <i>of italic. Next sentence</i> ends.</p>
</body></html>"""
ncx = """<?xml version="1.0" encoding="UTF-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><head><meta name="dtb:uid" content="other"/></head><docTitle><text>Test</text></docTitle>
<navMap><navPoint id="n1" playOrder="1"><navLabel><text>Chapter One</text></navLabel><content src="ch1.xhtml"/></navPoint></navMap>
<pageList><pageTarget id="pt2" type="normal" value="2" playOrder="2"><navLabel><text>2</text></navLabel><content src="ch1.xhtml#p2"/></pageTarget></pageList></ncx>"""
opf2 = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="BookId">
<metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">
<dc:title>Test Book</dc:title><dc:creator opf:role="aut" opf:file-as="Doe, Jane">Jane Doe</dc:creator>
<dc:identifier id="BookId" opf:scheme="UUID">urn:uuid:12345678-1234-1234-1234-123456789abc</dc:identifier>
<dc:language>en</dc:language><dc:date opf:event="publication">2001</dc:date><dc:date opf:event="modification">May 2010</dc:date>
</metadata>
<manifest><item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/><item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
<spine toc="ncx"><itemref idref="ch1"/></spine></package>"""
src2 = os.path.join(tmp, "src2.epub")
epub(src2, "OEBPS/content.opf", {"OEBPS/content.opf": opf2, "OEBPS/toc.ncx": ncx, "OEBPS/ch1.xhtml": ch1})
sents = ["Chapter One", "It was a dark night.", "The rain fell on the old roof of the house all evening long.",
         "She opened the door and looked out.", "Nobody was there at all.", "Start of italic.", "Next sentence ends."]
m = {"kind": "epub", "language": "en", "sentences": [{"t": i * 2000, "x": x, "l": {"h": "ch1.xhtml"}} for i, x in enumerate(sents)]}

assert ee.epub_version(src2) == "2.0"
out2 = os.path.join(tmp, "up.epub")
r = ee.build(src2, m, [(audio, 0, 14000)], out2, upgrade=True)
assert r == {"sentences": 7, "placed": 7, "wholeParagraphs": 2, "upgraded": True, "epubVersion": "2.0"}, r
with zipfile.ZipFile(out2) as z:
    assert z.namelist()[0] == "mimetype" and z.getinfo("mimetype").compress_type == zipfile.ZIP_STORED
    x = z.read("OEBPS/ch1.xhtml").decode()
    opf = z.read("OEBPS/content.opf").decode()
    nav = z.read("OEBPS/nav.xhtml").decode()
    smil = z.read("OEBPS/ch1.smil").decode()
    assert "<!DOCTYPE html>" in x and "xhtml11.dtd" not in x
    # across italics and a page marker: one span, the marker kept inside it
    assert '<span id="mls5">The rain fell on the <i>old roof</i> of the house<span' in x and 'all evening long</span>.' in x, x
    assert '<span id="mls4">She <em>opened the door and</em> looked out</span>' in x, x
    assert '<p id="mls1">Start' in x  # partway into italics: the paragraph stands for it
    assert 'version="3.0"' in opf and 'properties="nav"' in opf and 'media-overlay="mo-ch1"' in opf
    assert 'property="role" scheme="marc:relators">aut<' in opf and 'property="file-as">Doe, Jane<' in opf and "opf:" not in opf.split("<manifest")[0].replace("xmlns:opf", "")
    assert "May 2010" not in opf and 'property="media:active-class"' in opf and 'property="dcterms:modified"' in opf
    assert 'epub:type="page-list"' in nav and 'href="ch1.xhtml#p2">2<' in nav and 'href="ch1.xhtml">Chapter One<' in nav
    assert smil.count("<par ") == 7 and 'clipBegin="2.000s" clipEnd="4.000s"' in smil
    assert "urn:uuid:12345678-1234-1234-1234-123456789abc" in z.read("OEBPS/toc.ncx").decode()

ch3 = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" lang="nb"><head><title>Kapittel</title></head><body>
<section epub:type="chapter"><h1>Kapittel én</h1>
<p>Det var en mørk natt. Regnet falt på taket<span epub:type="pagebreak" role="doc-pagebreak" id="pdfpage-12" title="12">12</span> hele kvelden.</p></section>
</body></html>"""
nav3 = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>Innhold</title></head><body>
<nav epub:type="toc"><ol><li><a href="text/ch1.xhtml">Kapittel én</a></li></ol></nav>
<nav epub:type="page-list" hidden=""><ol><li><a href="text/ch1.xhtml#pdfpage-12">12</a></li></ol></nav></body></html>"""
opf3 = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
<dc:identifier id="uid">urn:uuid:00000000-1111-2222-3333-444444444444</dc:identifier><dc:title>Test</dc:title><dc:language>nb</dc:language>
<meta property="dcterms:modified">2020-01-01T00:00:00Z</meta></metadata>
<manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/><item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
<spine><itemref idref="c1"/></spine></package>"""
src3 = os.path.join(tmp, "src3.epub")
epub(src3, "EPUB/package.opf", {"EPUB/package.opf": opf3, "EPUB/nav.xhtml": nav3, "EPUB/text/ch1.xhtml": ch3})
m3 = {"kind": "epub", "sentences": [{"t": i * 4000, "x": x, "l": {"h": "text/ch1.xhtml"}} for i, x in enumerate(["Kapittel én", "Det var en mørk natt.", "Regnet falt på taket hele kvelden."])]}
out3 = os.path.join(tmp, "three.epub")
r3 = ee.build(src3, m3, [(audio, 0, 7000), (audio, 7000, 7000)], out3)
assert r3["placed"] == 3 and r3["wholeParagraphs"] == 0 and not r3["upgraded"], r3
with zipfile.ZipFile(out3) as z:
    x = z.read("EPUB/text/ch1.xhtml").decode()
    smil = z.read("EPUB/text/ch1.smil").decode()
    opf = z.read("EPUB/package.opf").decode()
    # the page marker's own number is not part of the sentence
    assert '<span id="mls1">Regnet falt på taket<span' in x and "hele kvelden</span>." in x, x
    assert 'src="../audio/02.mp3" clipBegin="1.000s" clipEnd="7.000s"' in smil, smil
    assert opf.count('property="dcterms:modified"') == 1 and "2020-01-01" not in opf

# Printed pages marked in the text but not listed: the page list is made from the markers.
nav4 = nav3.replace('<nav epub:type="page-list" hidden=""><ol><li><a href="text/ch1.xhtml#pdfpage-12">12</a></li></ol></nav>', "")
ch4 = ch3.replace(' id="pdfpage-12" title="12">12<', ' title="Page 12">12<')
src4 = os.path.join(tmp, "src4.epub")
epub(src4, "EPUB/package.opf", {"EPUB/package.opf": opf3, "EPUB/nav.xhtml": nav4, "EPUB/text/ch1.xhtml": ch4})
out4 = os.path.join(tmp, "four.epub")
ee.build(src4, m3, [(audio, 0, 7000), (audio, 7000, 7000)], out4)
with zipfile.ZipFile(out4) as z:
    nav = z.read("EPUB/nav.xhtml").decode()
    x = z.read("EPUB/text/ch1.xhtml").decode()
    assert 'epub:type="page-list"' in nav and 'href="text/ch1.xhtml#mlpage-1">12<' in nav, nav
    assert 'id="mlpage-1"' in x, x

# Fixed pages for Apple Books (it only reads aloud fixed-layout books): a longer chapter laid out in pages.
paras = [f"Avsnitt {i}. " + " ".join(f"Setning {i}.{k} har noen ord i seg." for k in range(1, 6)) for i in range(1, 41)]
body = "".join(f"<p>{p}</p>" + (f'<span epub:type="pagebreak" role="doc-pagebreak" id="pg-{i}" title="{i}"/>' if i % 10 == 0 else "")
               for i, p in enumerate(paras, start=1))
chl = ch3.replace(ch3[ch3.index("<section"):ch3.index("</body>")], f'<section epub:type="chapter"><h1 id="top">Kapittel én</h1>{body}</section>')
navl = nav3.replace('<li><a href="text/ch1.xhtml#pdfpage-12">12</a></li>', "".join(f'<li><a href="text/ch1.xhtml#pg-{i}">{i}</a></li>' for i in (10, 20, 30, 40)))
srcl = os.path.join(tmp, "srcl.epub")
epub(srcl, "EPUB/package.opf", {"EPUB/package.opf": opf3, "EPUB/nav.xhtml": navl, "EPUB/text/ch1.xhtml": chl})
sents = [f"Setning {i}.{k} har noen ord i seg." for i in range(1, 41) for k in range(1, 6)]
ml = {"kind": "epub", "sentences": [{"t": i * 1000, "x": x.strip(), "l": {"h": "text/ch1.xhtml"}} for i, x in enumerate(sents)]}
flow = os.path.join(tmp, "flow.epub")
rl = ee.build(srcl, ml, [(audio, 0, 120000), (audio, 120000, 120000)], flow)
assert rl["placed"] == len(sents) == 200, rl
outf = os.path.join(tmp, "fixed.epub")
pages = ee.fixed_layout(flow, outf)
assert pages > 3, pages
with zipfile.ZipFile(outf) as z:
    names = z.namelist()
    opf = z.read("EPUB/package.opf").decode()
    nav = z.read("EPUB/nav.xhtml").decode()
    assert 'property="rendition:layout">pre-paginated<' in opf and "META-INF/com.apple.ibooks.display-options.xml" in names
    xs = [n for n in names if re.match(r"EPUB/text/ch1(-p\d+)?\.xhtml$", n)]
    assert len(xs) == pages and opf.count("<itemref") == pages, (xs, pages)
    placed = 0
    for x in xs:
        page = z.read(x).decode()
        assert 'name="viewport" content="width=600, height=800"' in page
        smil = z.read(x[:-6] + ".smil").decode()
        ids = re.findall(r'<text src="[^"#]+#([^"]+)"', smil)
        assert ids and all(f'id="{i}"' in page for i in ids), x
        assert f'href="{x[5:]}"' in opf and 'media-overlay="' in opf
        placed += len(ids)
        for m_ in re.finditer(r'href="(text/ch1(?:-p\d+)?\.xhtml)#(pg-\d+)"', nav):
            assert (m_.group(1) == x[5:]) == (f'id="{m_.group(2)}"' in page), m_.group(0)
    assert placed == 200
    assert opf.count('property="media:duration"') == pages + 1

jar = os.environ.get("EPUBCHECK")
if jar:
    for f in (out2, out3, out4, outf):
        res = subprocess.run(["java", "-jar", jar, f], capture_output=True, text=True)
        print(res.stdout[-600:], res.stderr[-1500:])
        assert res.returncode == 0, f"epubcheck failed for {os.path.basename(f)}"
print("Read-along EPUB builder: all checks passed" + (" (with epubcheck)" if jar else ""))
