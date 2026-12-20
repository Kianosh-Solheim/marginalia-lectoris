package com.example.reader

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** The read-along EPUB builder (companion/tests/epub_export_test.py checks the computer's twin of it the same way). */
class ReadAlongEpubTest {
    private val dir = kotlin.io.path.createTempDirectory("readalong").toFile()
    private val audio = File(dir, "a.mp3").apply { writeBytes(byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0x90.toByte(), 0x64) + ByteArray(413)) }

    private fun epub(out: File, opfPath: String, files: Map<String, String>) = ZipOutputStream(out.outputStream()).use { z ->
        val mt = "application/epub+zip".toByteArray()
        z.putNextEntry(ZipEntry("mimetype").apply { method = ZipEntry.STORED; size = mt.size.toLong(); compressedSize = mt.size.toLong(); crc = CRC32().apply { update(mt) }.value }); z.write(mt); z.closeEntry()
        val all = mapOf("META-INF/container.xml" to """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="$opfPath" media-type="application/oebps-package+xml"/></rootfiles></container>""") + files
        for ((k, v) in all) { z.putNextEntry(ZipEntry(k)); z.write(v.toByteArray()); z.closeEntry() }
    }

    private fun map(file: String, step: Long, vararg sents: String) = JSONObject().put("kind", "epub").put("language", "en")
        .put("sentences", JSONArray().apply { sents.forEachIndexed { i, x -> put(JSONObject().put("t", i * step).put("x", x).put("l", JSONObject().put("h", file))) } })

    private fun read(f: File, name: String) = ZipFile(f).use { z -> z.getInputStream(z.getEntry(name)).readBytes().toString(Charsets.UTF_8) }

    @Test
    fun epub2_isUpgradedWithPageListAndSentencesWrappedAcrossMarkers() {
        val src = File(dir, "src2.epub")
        epub(src, "OEBPS/content.opf", mapOf(
            "OEBPS/content.opf" to """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="BookId">
<metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">
<dc:title>Test Book</dc:title><dc:creator opf:role="aut" opf:file-as="Doe, Jane">Jane Doe</dc:creator>
<dc:identifier id="BookId" opf:scheme="UUID">urn:uuid:12345678-1234-1234-1234-123456789abc</dc:identifier>
<dc:language>en</dc:language><dc:date opf:event="publication">2001</dc:date><dc:date opf:event="modification">May 2010</dc:date>
</metadata>
<manifest><item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/><item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
<spine toc="ncx"><itemref idref="ch1"/></spine></package>""",
            "OEBPS/toc.ncx" to """<?xml version="1.0" encoding="UTF-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><head><meta name="dtb:uid" content="other"/></head><docTitle><text>Test</text></docTitle>
<navMap><navPoint id="n1" playOrder="1"><navLabel><text>Chapter One</text></navLabel><content src="ch1.xhtml"/></navPoint></navMap>
<pageList><pageTarget id="pt2" type="normal" value="2" playOrder="2"><navLabel><text>2</text></navLabel><content src="ch1.xhtml#p2"/></pageTarget></pageList></ncx>""",
            "OEBPS/ch1.xhtml" to """<?xml version="1.0" encoding="utf-8"?>
<!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.1//EN" "http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd">
<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Chapter One</title></head><body>
<h1>Chapter One</h1>
<p>It was a dark&nbsp;night. The rain fell on the <i>old roof</i> of the house<span epub:type="pagebreak" xmlns:epub="http://www.idpf.org/2007/ops" id="p2" title="2"></span> all evening long.</p>
<p>She <em>opened the door and</em> looked out. Nobody was there at all.</p>
<p>Start <i>of italic. Next sentence</i> ends.</p>
</body></html>"""))
        assertEquals("2.0", ReadAlongEpub.epubVersion(src))
        val out = File(dir, "up.epub")
        val m = map("ch1.xhtml", 2000, "Chapter One", "It was a dark night.", "The rain fell on the old roof of the house all evening long.",
            "She opened the door and looked out.", "Nobody was there at all.", "Start of italic.", "Next sentence ends.")
        val r = ReadAlongEpub.build(src, m, listOf(ReadAlongEpub.Audio(audio, 0, 14000)), ReadAlongEpub.Options(upgradeToEpub3 = true), out)
        assertEquals(7, r.placed); assertEquals(2, r.wholeParagraphs); assertTrue(r.upgraded)
        val x = read(out, "OEBPS/ch1.xhtml"); val opf = read(out, "OEBPS/content.opf"); val nav = read(out, "OEBPS/nav.xhtml")
        assertTrue(x, x.contains("<!DOCTYPE html>") && !x.contains("xhtml11.dtd"))
        assertTrue(x, x.contains("<span id=\"mls5\">The rain fell on the <i>old roof</i> of the house<span") && x.contains("all evening long</span>."))
        assertTrue(x, x.contains("<span id=\"mls4\">She <em>opened the door and</em> looked out</span>"))
        assertTrue(x, x.contains("<p id=\"mls1\">Start"))
        assertTrue(opf, opf.contains("version=\"3.0\"") && opf.contains("properties=\"nav\"") && opf.contains("media-overlay=\"mo-ch1\""))
        assertTrue(opf, opf.contains("property=\"role\" scheme=\"marc:relators\">aut<") && !opf.contains("May 2010") && opf.contains("dcterms:modified"))
        assertTrue(nav, nav.contains("epub:type=\"page-list\"") && nav.contains("href=\"ch1.xhtml#p2\">2<") && nav.contains("href=\"ch1.xhtml\">Chapter One<"))
        assertTrue(read(out, "OEBPS/toc.ncx").contains("urn:uuid:12345678-1234-1234-1234-123456789abc"))
    }

    @Test
    fun epub3_keepsItsPagesAndSplitsAudioOverFiles() {
        val src = File(dir, "src3.epub")
        epub(src, "EPUB/package.opf", mapOf(
            "EPUB/package.opf" to """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
<dc:identifier id="uid">urn:uuid:00000000-1111-2222-3333-444444444444</dc:identifier><dc:title>Test</dc:title><dc:language>nb</dc:language>
<meta property="dcterms:modified">2020-01-01T00:00:00Z</meta></metadata>
<manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/><item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
<spine><itemref idref="c1"/></spine></package>""",
            "EPUB/nav.xhtml" to """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>Innhold</title></head><body>
<nav epub:type="toc"><ol><li><a href="text/ch1.xhtml">Kapittel én</a></li></ol></nav></body></html>""",
            "EPUB/text/ch1.xhtml" to """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" lang="nb"><head><title>Kapittel</title></head><body>
<section epub:type="chapter"><h1>Kapittel én</h1>
<p>Det var en mørk natt. Regnet falt på taket<span epub:type="pagebreak" role="doc-pagebreak" id="pdfpage-12" title="12">12</span> hele kvelden.</p></section>
</body></html>"""))
        val out = File(dir, "three.epub")
        val r = ReadAlongEpub.build(src, map("text/ch1.xhtml", 4000, "Kapittel én", "Det var en mørk natt.", "Regnet falt på taket hele kvelden."),
            listOf(ReadAlongEpub.Audio(audio, 0, 7000), ReadAlongEpub.Audio(audio, 7000, 7000)), ReadAlongEpub.Options(), out)
        assertEquals(3, r.placed); assertEquals(0, r.wholeParagraphs); assertFalse(r.upgraded)
        val x = read(out, "EPUB/text/ch1.xhtml"); val smil = read(out, "EPUB/text/ch1.smil"); val opf = read(out, "EPUB/package.opf")
        assertTrue(x, x.contains("<span id=\"mls1\">Regnet falt på taket<span") && x.contains("hele kvelden</span>."))
        assertTrue(smil, smil.contains("src=\"../audio/02.mp3\" clipBegin=\"1.000s\" clipEnd=\"7.000s\""))
        assertEquals(1, Regex("dcterms:modified").findAll(opf).count()); assertFalse(opf.contains("2020-01-01"))
    }

    @Test
    fun fixedLayout_laysTheBookOutInPagesWithOneOverlayEach() {
        val paras = (1..40).map { i -> "Avsnitt $i. " + (1..5).joinToString(" ") { k -> "Setning $i.$k har noen ord i seg." } }
        val body = paras.mapIndexed { n, p -> "<p>$p</p>" + if ((n + 1) % 10 == 0) """<span epub:type="pagebreak" role="doc-pagebreak" id="pg-${n + 1}" title="${n + 1}"/>""" else "" }.joinToString("")
        val src = File(dir, "srcl.epub")
        epub(src, "EPUB/package.opf", mapOf(
            "EPUB/package.opf" to """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
<dc:identifier id="uid">urn:uuid:00000000-1111-2222-3333-444444444444</dc:identifier><dc:title>Test</dc:title><dc:language>nb</dc:language>
<meta property="dcterms:modified">2020-01-01T00:00:00Z</meta></metadata>
<manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/><item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
<spine><itemref idref="c1"/></spine></package>""",
            "EPUB/nav.xhtml" to """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>Innhold</title></head><body>
<nav epub:type="toc"><ol><li><a href="text/ch1.xhtml">Kapittel én</a></li></ol></nav>
<nav epub:type="page-list" hidden=""><ol>${listOf(10, 20, 30, 40).joinToString("") { """<li><a href="text/ch1.xhtml#pg-$it">$it</a></li>""" }}</ol></nav></body></html>""",
            "EPUB/text/ch1.xhtml" to """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" lang="nb"><head><title>Kapittel</title></head><body>
<section epub:type="chapter"><h1 id="top">Kapittel én</h1>$body</section></body></html>"""))
        val sents = (1..40).flatMap { i -> (1..5).map { k -> "Setning $i.$k har noen ord i seg." } }
        val flow = File(dir, "flow.epub")
        val r = ReadAlongEpub.build(src, map("text/ch1.xhtml", 1000, *sents.toTypedArray()),
            listOf(ReadAlongEpub.Audio(audio, 0, 120_000), ReadAlongEpub.Audio(audio, 120_000, 120_000)), ReadAlongEpub.Options(), flow)
        assertEquals(200, r.placed)
        val out = File(dir, "fixed.epub")
        val fx = FixedLayoutEpub.convert(flow, out)
        assertTrue("pages: ${fx.pages}", fx.pages > 3)
        val opf = read(out, "EPUB/package.opf")
        val nav = read(out, "EPUB/nav.xhtml")
        assertTrue(opf.contains("""property="rendition:layout">pre-paginated<"""))
        val names = ZipFile(out).use { z -> z.entries().toList().map { it.name } }
        assertTrue(names.contains("META-INF/com.apple.ibooks.display-options.xml"))
        val pages = names.filter { Regex("""EPUB/text/ch1(-p\d+)?\.xhtml""").matches(it) }
        assertEquals(fx.pages, pages.size)
        var placed = 0
        for (p in pages) {
            val page = read(out, p)
            assertTrue(page.contains("""name="viewport" content="width=600, height=800""""))
            val ids = Regex("""<text src="[^"#]+#([^"]+)"""").findAll(read(out, p.removeSuffix(".xhtml") + ".smil")).map { it.groupValues[1] }.toList()
            assertTrue(p, ids.isNotEmpty() && ids.all { page.contains("""id="$it"""") })
            placed += ids.size
            for (m in Regex("""href="(text/ch1(?:-p\d+)?\.xhtml)#(pg-\d+)"""").findAll(nav))
                assertEquals(m.value, m.groupValues[1] == p.removePrefix("EPUB/"), page.contains("""id="${m.groupValues[2]}""""))
        }
        assertEquals(200, placed)
    }

    @Test
    fun pagesMarkedButNotListed_getAPageListFromTheMarkers() {
        val src = File(dir, "src4.epub")
        epub(src, "EPUB/package.opf", mapOf(
            "EPUB/package.opf" to """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
<dc:identifier id="uid">urn:uuid:00000000-1111-2222-3333-444444444444</dc:identifier><dc:title>Test</dc:title><dc:language>nb</dc:language>
<meta property="dcterms:modified">2020-01-01T00:00:00Z</meta></metadata>
<manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/><item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
<spine><itemref idref="c1"/></spine></package>""",
            "EPUB/nav.xhtml" to """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>Innhold</title></head><body>
<nav epub:type="toc"><ol><li><a href="text/ch1.xhtml">Kapittel én</a></li></ol></nav></body></html>""",
            "EPUB/text/ch1.xhtml" to """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" lang="nb"><head><title>Kapittel</title></head><body>
<p>Det var en mørk natt. Regnet falt på taket<span epub:type="pagebreak" role="doc-pagebreak" title="Page 12">12</span> hele kvelden.</p></body></html>"""))
        val out = File(dir, "four.epub")
        ReadAlongEpub.build(src, map("text/ch1.xhtml", 3000, "Det var en mørk natt.", "Regnet falt på taket hele kvelden."),
            listOf(ReadAlongEpub.Audio(audio, 0, 7000)), ReadAlongEpub.Options(), out)
        val nav = read(out, "EPUB/nav.xhtml")
        assertTrue(nav, nav.contains("epub:type=\"page-list\"") && nav.contains("href=\"text/ch1.xhtml#mlpage-1\">12<"))
        assertTrue(read(out, "EPUB/text/ch1.xhtml").contains("id=\"mlpage-1\""))
    }
}
