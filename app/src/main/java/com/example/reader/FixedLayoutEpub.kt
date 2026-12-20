package com.example.reader

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Entities
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.io.File
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * A read-along EPUB ([ReadAlongEpub]) made fixed-layout, for Apple Books: Apple Books reads aloud (plays Media
 * Overlays) only in fixed-layout books. Each chapter is cut into pages of a set size (600 × 800, scaled to the
 * screen), whole paragraphs where they fit, else between sentences; each page gets its own SMIL file, and the links,
 * the table of contents and the printed page list are pointed at the page each place is now on. The text no longer
 * reflows, and its size is set by the page.
 *
 * Pure JVM, like [ReadAlongEpub]; the companion has the same in Python (companion/epub_export.py, fixed_layout).
 */
object FixedLayoutEpub {
    const val WIDTH = 600
    const val HEIGHT = 800
    /** Characters of running text a page holds (19 px text on 512 × 720 px is about 1,500, less paragraph gaps). */
    const val BUDGET = 1350
    private const val BLOCK_COST = 60
    private const val IMAGE_COST = 700

    private val WRAPPERS = setOf("section", "div", "article", "main", "header", "footer", "aside", "body", "hgroup")
    private val BLOCKS = setOf("p", "li", "div", "blockquote", "h1", "h2", "h3", "h4", "h5", "h6", "td", "th", "dd", "dt", "figcaption", "section",
        "aside", "pre", "ul", "ol", "dl", "table", "figure", "hr", "nav", "header", "footer", "article", "main", "address", "hgroup")
    private const val STYLE = "html, body { width: ${WIDTH}px; height: ${HEIGHT}px; margin: 0; padding: 0; overflow: hidden; } " +
        "body { box-sizing: border-box; padding: 40px 44px; font-size: 19px !important; line-height: 1.45; } " +
        "img, svg, video { max-width: 100%; max-height: 600px; height: auto; } p { orphans: 1; widows: 1; }"

    data class Result(val file: File, val pages: Int)

    private fun xml(text: String): Document = Jsoup.parse(text, "", Parser.xmlParser()).apply {
        outputSettings().syntax(Document.OutputSettings.Syntax.xml).prettyPrint(false).escapeMode(Entities.EscapeMode.xhtml).charset(Charsets.UTF_8)
    }

    private fun dirOf(p: String) = p.substringBeforeLast('/', "")
    private fun join(dir: String, rel: String): String {
        val parts = (if (dir.isEmpty()) emptyList() else dir.split('/')).toMutableList()
        for (seg in rel.split('/')) when (seg) { "", "." -> {}; ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1); else -> parts += seg }
        return parts.joinToString("/")
    }
    private fun decode(s: String) = runCatching { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

    /** [src]: a read-along EPUB 3 (as [ReadAlongEpub] makes it); [out]: the fixed-layout copy. */
    fun convert(src: File, out: File, progress: (String) -> Unit = {}, frac: (Double) -> Unit = {}): Result {
        ZipFile(src).use { zip ->
            val container = zip.getInputStream(zip.getEntry("META-INF/container.xml")).readBytes().toString(Charsets.UTF_8)
            val opfPath = Regex("full-path\\s*=\\s*\"([^\"]+)\"").find(container)!!.groupValues[1]
            val opfDir = dirOf(opfPath)
            val opf = xml(zip.getInputStream(zip.getEntry(opfPath)).readBytes().toString(Charsets.UTF_8))
            val pkg = opf.selectFirst("package")!!
            require(ReadAlongEpub.isEpub3(pkg.attr("version"))) { "Fixed pages need an EPUB 3 book: export with “Upgrade to EPUB 3”." }
            val manifest = opf.selectFirst("manifest")!!
            val spine = opf.selectFirst("spine")!!
            val meta = opf.selectFirst("metadata")!!
            val items = manifest.select("item")
            val byId = items.associateBy { it.id() }
            fun pathOf(item: Element) = join(opfDir, decode(item.attr("href").substringBefore('#')))
            val ids = items.map { it.id() }.toMutableSet()
            fun freeId(base: String): String { var id = base; var n = 2; while (id in ids) id = "$base-${n++}"; ids += id; return id }

            val changed = LinkedHashMap<String, ByteArray>()
            val removed = HashSet<String>()
            val pageDocs = LinkedHashMap<String, Document>()        // new page path → its document
            val idPage = HashMap<String, MutableMap<String, String>>() // original path → (id → page path)
            val pagesOf = HashMap<String, List<String>>()             // original path → its pages
            var total = 0

            // 1. Every document in the reading order, cut into pages.
            val refs = spine.select("itemref").toList()
            for ((ri, ref) in refs.withIndex()) {
                frac(0.5 * ri / refs.size)   // laying out: the first half; writing (mostly the audio): the rest
                val item = byId[ref.attr("idref")] ?: continue
                if (item.attr("media-type") != "application/xhtml+xml") continue
                val path = pathOf(item)
                val entry = zip.getEntry(path) ?: continue
                progress("Laying out the pages of ${path.substringAfterLast('/')}…")
                val doc = xml(zip.getInputStream(entry).readBytes().toString(Charsets.UTF_8))
                val body = doc.selectFirst("body") ?: continue
                val pages = paginate(body)
                val names = pages.indices.map { i -> if (i == 0) path else path.substringBeforeLast('.') + "-p${i + 1}." + path.substringAfterLast('.') }
                val map = HashMap<String, String>()
                body.empty()
                val template = doc.clone()
                pages.forEachIndexed { i, nodes ->
                    val page = template.clone()
                    val pb = page.selectFirst("body")!!
                    for (n in nodes) { n.traverse { x, _ -> if (x is Element && x.id().isNotBlank()) map[x.id()] = names[i] }; pb.appendChild(n) }
                    val head = page.selectFirst("head") ?: page.selectFirst("html")!!.prependElement("head")
                    head.select("meta[name=viewport]").remove()
                    head.prependElement("meta").attr("name", "viewport").attr("content", "width=$WIDTH, height=$HEIGHT")
                    head.appendElement("style").attr("type", "text/css").text(STYLE)
                    pageDocs[names[i]] = page
                }
                idPage[path] = map
                pagesOf[path] = names
                total += pages.size

                // The manifest and the reading order: the pages in the chapter's place.
                var after: Element = ref
                var afterItem: Element = item
                names.forEachIndexed { i, name ->
                    if (i == 0) return@forEachIndexed
                    val pid = freeId("${item.id()}-p${i + 1}")
                    val it2 = Element("item").attr("id", pid).attr("href", ReadAlongEpub.relPath(opfDir, name)).attr("media-type", "application/xhtml+xml")
                    val props = item.attr("properties").split(' ').filter { it != "nav" && it.isNotBlank() }.joinToString(" ")
                    if (props.isNotBlank()) it2.attr("properties", props)
                    afterItem.after(it2); afterItem = it2
                    val r2 = Element("itemref").attr("idref", pid)
                    if (ref.hasAttr("linear")) r2.attr("linear", ref.attr("linear"))
                    after.after(r2); after = r2
                }
            }

            // 2. Links (in the pages, the navigation document and the NCX) pointed at the page each place is on.
            fun remap(fromDir: String, href: String): String {
                if (href.isBlank() || href.startsWith("#") || Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(href)) return href
                val file = href.substringBefore('#'); val frag = href.substringAfter('#', "")
                val target = join(fromDir, decode(file))
                val pages = pagesOf[target] ?: return href
                val page = if (frag.isNotBlank()) idPage[target]?.get(frag) ?: pages[0] else pages[0]
                return ReadAlongEpub.relPath(fromDir, page) + if (frag.isNotBlank()) "#$frag" else ""
            }
            for ((p, d) in pageDocs) {
                val dir = dirOf(p)
                d.select("a[href]").forEach { a ->
                    val h = a.attr("href")
                    if (h.startsWith("#")) {
                        // a link within the chapter may now go to another page
                        val orig = pagesOf.entries.firstOrNull { p in it.value }?.key
                        val page = orig?.let { idPage[it]?.get(h.substring(1)) }
                        if (page != null && page != p) a.attr("href", ReadAlongEpub.relPath(dir, page) + h)
                    } else a.attr("href", remap(dir, h))
                }
            }
            for (item in items) {
                val p = pathOf(item)
                if (pageDocs.containsKey(p)) continue
                val type = item.attr("media-type")
                val e = zip.getEntry(p) ?: continue
                if (type == "application/xhtml+xml") {
                    val d = xml(zip.getInputStream(e).readBytes().toString(Charsets.UTF_8))
                    var n = 0
                    d.select("a[href]").forEach { a -> val h = remap(dirOf(p), a.attr("href")); if (h != a.attr("href")) { a.attr("href", h); n++ } }
                    if (n > 0) changed[p] = d.outerHtml().toByteArray(Charsets.UTF_8)
                } else if (type == "application/x-dtbncx+xml") {
                    val d = xml(zip.getInputStream(e).readBytes().toString(Charsets.UTF_8))
                    d.select("content[src]").forEach { c -> c.attr("src", remap(dirOf(p), c.attr("src"))) }
                    changed[p] = d.outerHtml().toByteArray(Charsets.UTF_8)
                }
            }

            // 3. One SMIL per page.
            meta.select("meta[property=media:duration]").remove()
            var allMs = 0L
            for ((orig, names) in pagesOf) {
                val item = items.firstOrNull { pathOf(it) == orig } ?: continue
                val moId = item.attr("media-overlay").ifBlank { null } ?: continue
                val moItem = byId[moId] ?: continue
                val smilPath = pathOf(moItem)
                val smil = zip.getEntry(smilPath)?.let { xml(zip.getInputStream(it).readBytes().toString(Charsets.UTF_8)) } ?: continue
                removed += smilPath; moItem.remove(); item.removeAttr("media-overlay")
                val smilDir = dirOf(smilPath)
                val byPage = LinkedHashMap<String, MutableList<Element>>()
                for (par in smil.select("par")) {
                    val src = par.selectFirst("text")?.attr("src") ?: continue
                    val frag = src.substringAfter('#', "")
                    val page = idPage[orig]?.get(frag) ?: continue
                    byPage.getOrPut(page) { ArrayList() } += par
                }
                for ((page, pars) in byPage) {
                    val pageSmil = page.substringBeforeLast('.') + ".smil"
                    val sDir = dirOf(pageSmil)
                    val textRel = ReadAlongEpub.relPath(sDir, page)
                    val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<smil xmlns=\"http://www.w3.org/ns/SMIL\" xmlns:epub=\"http://www.idpf.org/2007/ops\" version=\"3.0\">\n<body>\n<seq id=\"seq1\" epub:textref=\"").append(textRel).append("\">\n")
                    var ms = 0L
                    pars.forEachIndexed { k, par ->
                        val t = par.selectFirst("text")!!; val a = par.selectFirst("audio") ?: return@forEachIndexed
                        val frag = t.attr("src").substringAfter('#')
                        val audio = ReadAlongEpub.relPath(sDir, join(smilDir, decode(a.attr("src"))))
                        val b = clockMs(a.attr("clipBegin")); val e = clockMs(a.attr("clipEnd"))
                        ms += (e - b).coerceAtLeast(0)
                        sb.append("<par id=\"par${k + 1}\"><text src=\"").append(textRel).append('#').append(frag).append("\"/><audio src=\"").append(audio)
                            .append("\" clipBegin=\"").append(a.attr("clipBegin")).append("\" clipEnd=\"").append(a.attr("clipEnd")).append("\"/></par>\n")
                    }
                    sb.append("</seq>\n</body>\n</smil>\n")
                    changed[pageSmil] = sb.toString().toByteArray(Charsets.UTF_8)
                    val sid = freeId("mo-" + page.substringAfterLast('/').substringBeforeLast('.').replace(Regex("[^A-Za-z0-9_-]"), "_"))
                    manifest.appendElement("item").attr("id", sid).attr("href", ReadAlongEpub.relPath(opfDir, pageSmil)).attr("media-type", "application/smil+xml")
                    val pageItem = manifest.select("item").firstOrNull { pathOf(it) == page }
                    pageItem?.attr("media-overlay", sid)
                    meta.appendElement("meta").attr("property", "media:duration").attr("refines", "#$sid").text(ReadAlongEpub.clock(ms))
                    allMs += ms
                }
            }
            if (allMs > 0) meta.appendElement("meta").attr("property", "media:duration").text(ReadAlongEpub.clock(allMs))
            if (meta.select("meta[property=media:active-class]").isEmpty()) meta.appendElement("meta").attr("property", "media:active-class").text("-epub-media-overlay-active")

            // 4. Fixed layout.
            meta.select("meta[property^=rendition:]").remove()
            meta.appendElement("meta").attr("property", "rendition:layout").text("pre-paginated")
            meta.appendElement("meta").attr("property", "rendition:spread").text("none")
            meta.appendElement("meta").attr("property", "rendition:orientation").text("auto")
            meta.select("meta[property=dcterms:modified]").remove()
            meta.appendElement("meta").attr("property", "dcterms:modified").text(java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date()))
            changed["META-INF/com.apple.ibooks.display-options.xml"] = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<display_options>\n<platform name=\"*\">\n" +
                "<option name=\"fixed-layout\">true</option>\n<option name=\"open-to-spread\">false</option>\n</platform>\n</display_options>\n").toByteArray(Charsets.UTF_8)
            for ((p, d) in pageDocs) changed[p] = (d.outerHtml().let { s ->
                if (s.contains("<!DOCTYPE")) s else s.replaceFirst(Regex("^(\\s*<\\?xml[^>]*\\?>)?"), "$1\n<!DOCTYPE html>")
            }).toByteArray(Charsets.UTF_8)
            changed[opfPath] = opf.outerHtml().toByteArray(Charsets.UTF_8)

            progress("Writing the EPUB…")
            val tmp = File(out.parentFile, ".${out.name}.part")
            ZipOutputStream(tmp.outputStream().buffered(1 shl 16)).use { zo ->
                val mt = "application/epub+zip".toByteArray()
                zo.putNextEntry(ZipEntry("mimetype").apply { method = ZipEntry.STORED; size = mt.size.toLong(); compressedSize = mt.size.toLong(); crc = CRC32().apply { update(mt) }.value })
                zo.write(mt); zo.closeEntry()
                val seen = HashSet<String>()
                val totalBytes = zip.entries().asSequence().sumOf { it.size.coerceAtLeast(0) }.coerceAtLeast(1); var written = 0L
                for (e in zip.entries()) {
                    if (e.name == "mimetype" || e.isDirectory || e.name in removed || !seen.add(e.name)) continue
                    written += e.size.coerceAtLeast(0); frac(0.5 + 0.5 * written / totalBytes)
                    val repl = changed.remove(e.name)
                    val audio = repl == null && e.name.substringAfterLast('.').lowercase(Locale.ROOT) in setOf("mp3", "m4a", "m4b", "mp4", "aac", "ogg", "opus", "flac", "wav")
                    zo.setLevel(if (audio) Deflater.NO_COMPRESSION else Deflater.DEFAULT_COMPRESSION)
                    zo.putNextEntry(ZipEntry(e.name))
                    if (repl != null) zo.write(repl) else zip.getInputStream(e).use { it.copyTo(zo, 1 shl 16) }
                    zo.closeEntry()
                }
                zo.setLevel(Deflater.DEFAULT_COMPRESSION)
                for ((name, bytes) in changed) { if (!seen.add(name)) continue; zo.putNextEntry(ZipEntry(name)); zo.write(bytes); zo.closeEntry() }
            }
            if (out.exists()) out.delete()
            if (!tmp.renameTo(out)) { tmp.copyTo(out, overwrite = true); tmp.delete() }
            return Result(out, total)
        }
    }

    /** "12.345s", "500ms", "1:02.5", "0:01:02.500" → ms. */
    fun clockMs(v: String): Long {
        val s = v.trim()
        return when {
            s.endsWith("ms") -> s.dropLast(2).toDoubleOrNull()?.toLong() ?: 0
            s.endsWith("s") -> ((s.dropLast(1).toDoubleOrNull() ?: 0.0) * 1000).toLong()
            s.endsWith("min") -> ((s.dropLast(3).toDoubleOrNull() ?: 0.0) * 60_000).toLong()
            s.endsWith("h") -> ((s.dropLast(1).toDoubleOrNull() ?: 0.0) * 3_600_000).toLong()
            ':' in s -> { val p = s.split(':').map { it.toDoubleOrNull() ?: 0.0 }; ((if (p.size == 3) p[0] * 3600 + p[1] * 60 + p[2] else p[0] * 60 + p[1]) * 1000).toLong() }
            else -> ((s.toDoubleOrNull() ?: 0.0) * 1000).toLong()
        }
    }

    private fun textLen(n: Node): Int = when (n) {
        is TextNode -> n.text().trim().length
        is Element -> n.text().length
        else -> 0
    }

    private fun weight(n: Node): Int {
        if (n !is Element) return textLen(n)
        val name = n.normalName()
        val imgs = if (name in setOf("img", "svg", "video")) 1 else n.select("img, svg, video").size
        val text = textLen(n)
        return when {
            name.matches(Regex("h[1-6]")) -> text * 2 + 150
            else -> text
        } + imgs * IMAGE_COST
    }

    private fun isBlockContainer(e: Element) = e.normalName() in WRAPPERS && e.children().any { it.normalName() in BLOCKS }

    /** The body's contents as pages: lists of nodes, each page within [BUDGET]. */
    fun paginate(body: Element): List<List<Node>> {
        val units = ArrayList<Node>()
        fun collect(container: Element) {
            for (n in container.childNodes().toList()) {
                if (n is TextNode && n.isBlank) continue
                if (n is Element && isBlockContainer(n)) collect(n) else units += n
            }
        }
        collect(body)
        val pages = ArrayList<MutableList<Node>>()
        var cur = ArrayList<Node>(); var left = BUDGET
        fun newPage() { if (cur.isNotEmpty()) pages += cur; cur = ArrayList(); left = BUDGET }
        for (u in units) {
            val w = weight(u) + BLOCK_COST
            if (w <= left) { cur += u; left -= w; continue }
            val splittable = u is Element && u.children().none { it.normalName() in BLOCKS } && u.select("img, svg, video").isEmpty() && textLen(u) > 0
            if (!splittable) {
                newPage(); cur += u; left -= w
                if (left < 0) newPage()
                continue
            }
            // A long paragraph: in parts, between sentences (its child nodes), each part in a copy of the paragraph.
            val el = u as Element
            if (left < BUDGET / 4) newPage()
            var shell = el.shallowClone()
            left -= BLOCK_COST
            for (c in el.childNodes().toList()) {
                val pieces: List<Node> = if (c is TextNode && c.text().length > BUDGET / 2) splitWords(c) else listOf(c)
                for (piece in pieces) {
                    val cw = textLen(piece)
                    if (cw > left && shell.childNodeSize() > 0) {
                        cur += shell; newPage()
                        shell = el.shallowClone().also { it.removeAttr("id") }
                        left -= BLOCK_COST
                    }
                    shell.appendChild(piece); left -= cw
                }
            }
            if (shell.childNodeSize() > 0) cur += shell
            if (left <= 0) newPage()
        }
        newPage()
        if (pages.isEmpty()) pages += ArrayList<Node>()
        return pages
    }

    /** A long text node in pieces of whole words, each under half a page. */
    private fun splitWords(t: TextNode): List<Node> {
        val out = ArrayList<Node>(); val s = t.wholeText; var start = 0
        while (start < s.length) {
            var end = (start + BUDGET / 2).coerceAtMost(s.length)
            if (end < s.length) { val sp = s.lastIndexOf(' ', end); if (sp > start) end = sp + 1 }
            out += TextNode(s.substring(start, end)); start = end
        }
        return out
    }
}
