package com.example.reader

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Turns a saved web page (a SingleFile .html, or a page fetched from a shared link) into a small,
 * clean EPUB: the article's headline, standfirst, byline, text and pictures, without the site's
 * menus, ads, players and sign-up boxes. Both the tablet reader and the web view read and annotate
 * EPUBs, so a dispatch is read like any other article, and the EPUB is also the frozen copy of
 * the text that is kept with the notes when a dispatch expires.
 *
 * Plain JVM code (jsoup only), so it can be tested without a device.
 */
object DispatchSnapshot {

    class Image(val name: String, val mime: String, val bytes: ByteArray)

    class Article(
        val title: String,
        val authors: List<String>,
        val site: String,
        val url: String,
        val published: String,      // as shown, e.g. "2 December 2026"
        val publishedIso: String,   // for the EPUB's dc:date, may be blank
        val savedAt: Long,
        val lang: String,
        val standfirst: String,
        val bodyXhtml: String,
        val images: List<Image>,
        val wordCount: Int
    )

    private const val MAX_IMAGES = 40
    private const val MIN_IMAGE_BYTES = 4_000

    // ------------------------------------------------------------------ public

    /**
     * Reads the article out of [html]. [pageUrl] is where it came from when known (a saved
     * SingleFile page names it itself). [loadImage] fetches an http(s) picture; without it only
     * pictures inlined in the page (data: URLs, as SingleFile saves them) are kept.
     */
    fun fromHtml(
        html: String,
        pageUrl: String? = null,
        savedAt: Long = System.currentTimeMillis(),
        loadImage: ((String) -> ByteArray?)? = null
    ): Article {
        val head = html.take(4000)
        val singleFileUrl = Regex("""saved with SingleFile[\s\S]*?url:\s*(\S+)""", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)
        val doc = Jsoup.parse(html, pageUrl ?: singleFileUrl ?: "")
        val ld = jsonLdArticle(doc)

        val url = firstNonBlank(
            pageUrl, singleFileUrl, meta(doc, "og:url"), doc.selectFirst("link[rel=canonical]")?.absUrl("href"), ld["url"]
        )
        val site = firstNonBlank(
            meta(doc, "og:site_name"), ld["publisher"], meta(doc, "application-name"), hostOf(url)
        )
        val rawTitle = firstNonBlank(
            ld["headline"], meta(doc, "og:title"), meta(doc, "twitter:title"),
            doc.selectFirst("article h1, main h1, h1")?.text(), doc.title()
        )
        val title = stripSiteSuffix(rawTitle, site).ifBlank { "Untitled dispatch" }
        val authors = authorsOf(doc, ld, site)
        val publishedIso = firstNonBlank(
            ld["datePublished"], meta(doc, "article:published_time"), meta(doc, "date"),
            doc.selectFirst("time[datetime]")?.attr("datetime")
        )
        val lang = firstNonBlank(doc.selectFirst("html")?.attr("lang"), meta(doc, "og:locale")?.substringBefore('_'))
            .substringBefore('-').lowercase(Locale.ROOT).ifBlank { "en" }
        val description = firstNonBlank(ld["description"], meta(doc, "og:description"), meta(doc, "description"))

        // ---- clean the page and find the article in it
        removeControls(doc)
        removeJunk(doc.body())
        val root = findRoot(doc)
        removeLinkLists(root)
        // The headline is written by us above the text.
        root.select("h1").filter { sameText(it.text(), title) || sameText(it.text(), rawTitle) }.forEach { it.remove() }

        val images = ImageCollector(loadImage)
        val body = Converter(images).convert(root)

        // The standfirst: the page's own description, unless the text already begins with it.
        val bodyText = Jsoup.parse(body.xhtml).text()
        val standfirst = description.takeIf { d ->
            d.isNotBlank() && !normalize(bodyText.take(d.length + 200)).contains(normalize(d).take(60))
        }.orEmpty()

        return Article(
            title = title,
            authors = authors,
            site = site,
            url = url,
            published = displayDate(publishedIso),
            publishedIso = publishedIso,
            savedAt = savedAt,
            lang = lang,
            standfirst = standfirst,
            bodyXhtml = body.xhtml,
            images = images.images,
            wordCount = (standfirst + " " + bodyText).split(Regex("\\s+")).count { it.isNotBlank() }
        )
    }

    /** Text shared without a link (or a page that could not be read): one paragraph per blank-line block. */
    fun fromText(text: String, title: String, url: String = "", savedAt: Long = System.currentTimeMillis()): Article {
        val paras = text.split(Regex("\\n\\s*\\n")).map { it.trim() }.filter { it.isNotBlank() }
        val body = paras.joinToString("\n") { p -> "<p>" + esc(p).replace("\n", "<br/>") + "</p>" }
        return Article(
            title = title.ifBlank { "Untitled dispatch" }, authors = emptyList(), site = hostOf(url), url = url,
            published = "", publishedIso = "", savedAt = savedAt, lang = "en", standfirst = "",
            bodyXhtml = body, images = emptyList(), wordCount = text.split(Regex("\\s+")).count { it.isNotBlank() }
        )
    }

    /** Writes the article as an EPUB 3 with one chapter. */
    fun writeEpub(a: Article, target: File) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        val cover = a.images.firstOrNull()
        ZipOutputStream(FileOutputStream(tmp)).use { zip ->
            val mt = "application/epub+zip".toByteArray()
            zip.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED; size = mt.size.toLong(); compressedSize = mt.size.toLong()
                crc = CRC32().apply { update(mt) }.value
            })
            zip.write(mt); zip.closeEntry()
            fun text(name: String, s: String) { zip.putNextEntry(ZipEntry(name)); zip.write(s.toByteArray(Charsets.UTF_8)); zip.closeEntry() }
            text("META-INF/container.xml", """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
            text("OEBPS/content.opf", opf(a, cover))
            text("OEBPS/nav.xhtml", nav(a))
            text("OEBPS/style.css", CSS)
            text("OEBPS/article.xhtml", chapter(a))
            a.images.forEach { img ->
                zip.putNextEntry(ZipEntry("OEBPS/images/${img.name}"))
                zip.write(img.bytes); zip.closeEntry()
            }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) { tmp.copyTo(target, overwrite = true); tmp.delete() }
    }

    /** True when there is so little text that the page was probably a paywall, a consent page or empty. */
    fun looksEmpty(a: Article): Boolean = a.wordCount < 80

    // ------------------------------------------------------------------ metadata

    private fun meta(doc: Document, key: String): String? =
        doc.selectFirst("meta[property=$key], meta[name=$key], meta[itemprop=$key]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }

    private fun firstNonBlank(vararg v: String?): String = v.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()

    private fun hostOf(url: String?): String =
        runCatching { java.net.URI(url ?: "").host.orEmpty().removePrefix("www.") }.getOrDefault("")

    private fun stripSiteSuffix(title: String, site: String): String {
        var t = title.trim()
        if (site.isNotBlank()) {
            for (sep in listOf(" | ", " - ", " – ", " — ", " · ")) {
                if (t.endsWith(sep + site, true)) t = t.dropLast(sep.length + site.length).trim()
                if (t.startsWith(site + sep, true)) t = t.drop(site.length + sep.length).trim()
            }
        }
        return t
    }

    /** headline, author(s), publisher, dates and description from the page's schema.org JSON-LD. */
    private fun jsonLdArticle(doc: Document): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for (s in doc.select("script[type=application/ld+json]")) {
            val raw = s.data().ifBlank { s.html() }
            val objects = runCatching { flattenLd(org.json.JSONTokener(raw).nextValue()) }.getOrNull() ?: continue
            val art = objects.firstOrNull { o ->
                val t = o.opt("@type")
                val types = if (t is org.json.JSONArray) (0 until t.length()).map { t.optString(it) } else listOf(t?.toString().orEmpty())
                types.any { it.endsWith("Article", true) || it.equals("BlogPosting", true) || it.equals("Report", true) }
            } ?: continue
            fun names(v: Any?): List<String> = when (v) {
                is org.json.JSONArray -> (0 until v.length()).flatMap { names(v.opt(it)) }
                is org.json.JSONObject -> listOfNotNull(v.optString("name").takeIf { it.isNotBlank() })
                is String -> listOf(v).filter { it.isNotBlank() }
                else -> emptyList()
            }
            art.optString("headline").takeIf { it.isNotBlank() }?.let { out["headline"] = it }
            art.optString("description").takeIf { it.isNotBlank() }?.let { out["description"] = it }
            art.optString("datePublished").takeIf { it.isNotBlank() }?.let { out["datePublished"] = it }
            art.optString("url").takeIf { it.startsWith("http") }?.let { out["url"] = it }
            names(art.opt("author")).takeIf { it.isNotEmpty() }?.let { out["authors"] = it.joinToString("\u0001") }
            names(art.opt("publisher")).firstOrNull()?.let { out["publisher"] = it }
            if (out.isNotEmpty()) break
        }
        return out
    }

    private fun flattenLd(v: Any?): List<org.json.JSONObject> = when (v) {
        is org.json.JSONArray -> (0 until v.length()).flatMap { flattenLd(v.opt(it)) }
        is org.json.JSONObject -> listOf(v) + (v.optJSONArray("@graph")?.let { flattenLd(it) } ?: emptyList())
        else -> emptyList()
    }

    private fun authorsOf(doc: Document, ld: Map<String, String>, site: String): List<String> {
        val fromLd = ld["authors"]?.split('\u0001').orEmpty()
        val found = fromLd.ifEmpty {
            doc.select("[itemprop=author] [itemprop=name], [itemprop=author], [rel=author], .byline-name, [class*=author-name], [data-test-tag*=author-name]")
                .map { it.text() }
        }.ifEmpty { listOfNotNull(meta(doc, "author"), meta(doc, "article:author")?.takeIf { !it.startsWith("http") }) }
        return found.map { it.trim().removePrefix("By ").removePrefix("by ").trim() }
            .filter { it.isNotBlank() && it.length < 80 && !it.equals(site, true) }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .take(8)
    }

    private fun displayDate(iso: String): String {
        if (iso.isBlank()) return ""
        val fmt = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH)
        return runCatching { OffsetDateTime.parse(iso).atZoneSameInstant(ZoneId.systemDefault()).format(fmt) }
            .recoverCatching { ZonedDateTime.parse(iso).format(fmt) }
            .recoverCatching { java.time.LocalDate.parse(iso.take(10)).format(fmt) }
            .getOrDefault("")
    }

    fun savedDate(ms: Long): String =
        DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH).format(java.time.Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

    // ------------------------------------------------------------------ cleaning

    private val JUNK_TAGS = setOf(
        "script", "style", "noscript", "template", "iframe", "svg", "video", "audio", "canvas", "object", "embed",
        "button", "input", "select", "textarea", "label", "form", "nav", "dialog", "link", "meta", "head", "footer"
    )
    private val JUNK_TOKENS = setOf(
        "ad", "ads", "advert", "advertisement", "banner", "newsletter", "share", "sharing", "social", "promo",
        "related", "recirculation", "subscribe", "subscription", "cookie", "consent", "byline", "breadcrumb",
        "breadcrumbs", "timestamp", "comment", "comments", "sidebar", "toolbar", "popup", "modal", "sponsor",
        "sponsored", "outbrain", "taboola", "teaser", "widget", "skip", "running", "dateline", "paywall-message"
    )
    private val JUNK_PREFIXES = listOf("advert", "jw-", "jwplayer", "vgp-", "ad-", "ads-", "social-", "share-", "newsletter")
    private val CONTAINERS = setOf("div", "section", "aside", "header", "ul", "ol", "span", "table")
    private val CONTENT_TAGS = setOf("p", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "li", "figure", "figcaption", "pre")

    /** A sign-up box, a player or a share bar: the smallest block around a button or form field that has no article text. */
    private fun removeControls(doc: Document) {
        val controls = doc.select("button, input, select, textarea, label, [role=button], video, audio, iframe")
        for (c in controls) {
            if (c.parent() == null) continue
            var cand: Element = c
            for (i in 0 until 6) {
                val p = cand.parent() ?: break
                if (p.tagName() in setOf("body", "html", "article", "main")) break
                if (p.text().length >= 250) break
                if (p.selectFirst("figure, h1, h2, h3, blockquote") != null) break
                if (p.select("p").any { it.text().length > 120 }) break
                cand = p
            }
            cand.remove()
        }
    }

    private fun removeJunk(body: Element?) {
        if (body == null) return
        body.select(JUNK_TAGS.joinToString(",")).remove()
        body.select("[hidden], .sf-hidden").remove()
        body.select("[aria-hidden=true]").filter { it.tagName() != "span" && it.closest("figcaption") == null && it.select("p").isEmpty() }
            .forEach { if (it.parent() != null) it.remove() }
        body.select("[style]").filter { el ->
            val st = el.attr("style").replace(" ", "").lowercase(Locale.ROOT)
            "display:none" in st || "visibility:hidden" in st || ("width:1px" in st && "height:1px" in st)
        }.forEach { it.remove() }
        // Containers named as boilerplate (never a paragraph or heading itself, never inside a caption).
        body.getAllElements().filter { el ->
            el.tagName() in CONTAINERS && el.parent() != null && el.closest("figcaption") == null && isJunkName(el) &&
                el.select("p").sumOf { it.text().length } < 500
        }.forEach { if (it.parent() != null) it.remove() }
        body.select("[role=navigation], [role=banner], [role=contentinfo], [role=complementary], [role=dialog]").remove()
        // The page's own header (logo, menu, account) when it is not part of the article.
        body.select("header").filter { it.closest("article") == null }.forEach { it.remove() }
    }

    private fun isJunkName(el: Element): Boolean {
        val names = (el.className() + " " + el.id() + " " + el.attr("data-test-tag") + " " + el.attr("data-testid")).lowercase(Locale.ROOT)
        if (names.isBlank()) return false
        val tokens = names.split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
        if (tokens.any { it in JUNK_TOKENS }) return true
        return names.split(Regex("\\s+")).any { n -> JUNK_PREFIXES.any { n.startsWith(it) } }
    }

    /** The element holding the article: the <article> (or articleBody) with the most paragraph text, else the best-scored block. */
    private fun findRoot(doc: Document): Element {
        val body = doc.body() ?: return doc
        fun pText(e: Element) = e.select("p").sumOf { it.text().length }
        val marked = (doc.select("[itemprop=articleBody]") + doc.select("article") + doc.select("main, [role=main]"))
            .maxByOrNull { pText(it) }
        if (marked != null && pText(marked) >= 400) return marked
        val scores = HashMap<Element, Double>()
        for (p in body.select("p, pre, blockquote")) {
            val len = p.text().length
            if (len < 25) continue
            val s = 1.0 + minOf(len / 100.0, 3.0) + p.text().count { it == ',' } * 0.1
            p.parent()?.let { scores[it] = (scores[it] ?: 0.0) + s }
            p.parent()?.parent()?.let { scores[it] = (scores[it] ?: 0.0) + s / 2 }
        }
        val best = scores.maxByOrNull { it.value }?.key
        return if (best != null && pText(best) >= 200) best else marked ?: body
    }

    /** Lists and blocks that are mostly links (tags, "read more", section links). */
    private fun removeLinkLists(root: Element) {
        root.select("div, section, ul, ol, aside, span").filter { el ->
            val text = el.text().length
            if (text == 0) return@filter el.selectFirst("img, figure") == null
            if (text > 300) return@filter false
            val linkText = el.select("a").sumOf { it.text().length }
            linkText > text * 0.6 && el.select("p").none { it.text().length > 80 }
        }.forEach { if (it.parent() != null && it != root) it.remove() }
    }

    private fun normalize(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
    private fun sameText(a: String?, b: String?) = !a.isNullOrBlank() && !b.isNullOrBlank() && normalize(a) == normalize(b)

    // ------------------------------------------------------------------ pictures

    private class ImageCollector(val load: ((String) -> ByteArray?)?) {
        val images = mutableListOf<Image>()
        private val byHash = HashMap<String, String>()

        /** The file name of the picture in the EPUB, or null when it is not worth keeping (icon, tracker, missing). */
        fun add(img: Element): String? {
            if (images.size >= MAX_IMAGES) return null
            val w = img.attr("width").toIntOrNull(); val h = img.attr("height").toIntOrNull()
            if ((w != null && w in 1..119) || (h != null && h in 1..79)) return null
            val bytes = sources(img).asSequence().mapNotNull { fetch(it) }.firstOrNull() ?: return null
            if (bytes.size < MIN_IMAGE_BYTES) return null
            val mime = sniff(bytes) ?: return null
            val hash = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
            byHash[hash]?.let { return it }
            val ext = when (mime) { "image/png" -> "png"; "image/gif" -> "gif"; "image/webp" -> "webp"; "image/avif" -> "avif"; else -> "jpg" }
            val name = "img${images.size + 1}.$ext"
            images += Image(name, mime, bytes)
            byHash[hash] = name
            return name
        }

        /** Candidate addresses, best first: the widest srcset entry, then the lazy-loading attributes, then src. */
        private fun sources(img: Element): List<String> {
            val out = mutableListOf<String>()
            fun srcset(s: String) {
                if (s.isBlank()) return
                // data: URLs contain commas, so split on ", " followed by something that starts a URL.
                val parts = s.split(Regex(",\\s+(?=(?:data:|https?:|/|[a-zA-Z0-9._-]+[/.]))")).map { it.trim() }.filter { it.isNotBlank() }
                parts.map { p ->
                    val u = p.substringBefore(' ')
                    val d = p.substringAfter(' ', "").trim()
                    u to (d.removeSuffix("w").removeSuffix("x").toDoubleOrNull() ?: 1.0)
                }.sortedByDescending { it.second }.forEach { out += it.first }
            }
            srcset(img.attr("srcset")); srcset(img.attr("data-srcset"))
            img.parent()?.takeIf { it.tagName() == "picture" }?.select("source")?.forEach { srcset(it.attr("srcset")); srcset(it.attr("data-srcset")) }
            listOf("data-src", "data-original", "data-lazy-src", "src").forEach { a -> img.attr(a).takeIf { it.isNotBlank() }?.let { out += it } }
            return out.map { u ->
                if (u.startsWith("data:") || u.startsWith("http://") || u.startsWith("https://")) u
                else runCatching { java.net.URI(img.baseUri()).resolve(u.replace(" ", "%20")).toString() }.getOrDefault(u)
            }.distinct()
        }

        private fun fetch(u: String): ByteArray? = runCatching {
            when {
                u.startsWith("data:") -> {
                    val header = u.substringBefore(',')
                    if (!header.contains(";base64", true) || header.contains("svg", true)) return@runCatching null
                    Base64.getMimeDecoder().decode(u.substringAfter(','))
                }
                u.startsWith("http://") || u.startsWith("https://") -> load?.invoke(u)
                else -> null
            }
        }.getOrNull()

        private fun sniff(b: ByteArray): String? = when {
            b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "image/jpeg"
            b.size > 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() -> "image/png"
            b.size > 6 && String(b, 0, 3, Charsets.ISO_8859_1) == "GIF" -> "image/gif"
            b.size > 12 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "image/webp"
            b.size > 12 && String(b, 4, 8, Charsets.ISO_8859_1).let { it == "ftypavif" || it == "ftypavis" } -> "image/avif"
            else -> null
        }
    }

    // ------------------------------------------------------------------ HTML → XHTML

    private class Converter(val images: ImageCollector) {
        class Result(val xhtml: String)

        private val out = StringBuilder()
        private val pending = StringBuilder()

        private val INLINE_KEEP = mapOf(
            "em" to "em", "i" to "em", "strong" to "strong", "b" to "strong", "u" to "u", "sub" to "sub", "sup" to "sup",
            "code" to "code", "q" to "q", "cite" to "cite", "small" to "small", "mark" to "mark", "s" to "s", "del" to "del", "ins" to "ins"
        )
        private val BLOCKS = setOf(
            "p", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "ul", "ol", "li", "figure", "figcaption", "pre", "table",
            "hr", "div", "section", "article", "main", "header", "aside", "dl", "dt", "dd", "picture", "address", "details", "summary"
        )

        fun convert(root: Element): Result {
            blocks(root)
            flush()
            return Result(out.toString())
        }

        private fun flush() {
            val t = pending.toString().trim().replace(Regex("^(<br/>\\s*)+|(\\s*<br/>)+$"), "")
            if (hasText(t)) out.append("<p>").append(t).append("</p>\n")
            pending.setLength(0)
        }

        private fun hasText(x: String) = x.replace(Regex("<[^>]+>"), "").isNotBlank()

        private fun blocks(el: Element) {
            for (n in el.childNodes()) block(n)
        }

        private fun block(n: Node) {
            if (n is TextNode) { pending.append(collapse(n.wholeText)); return }
            if (n !is Element) return
            val tag = n.tagName().lowercase(Locale.ROOT)
            when {
                tag == "p" || tag == "address" || tag == "summary" || tag == "dt" || tag == "dd" -> {
                    flush()
                    val after = mutableListOf<String>()
                    val s = inline(n, after).trim()
                    if (hasText(s)) out.append("<p>").append(s).append("</p>\n")
                    after.forEach { out.append(it) }
                }
                tag.length == 2 && tag[0] == 'h' && tag[1] in '1'..'6' -> {
                    flush()
                    val level = (tag[1] - '0').coerceAtLeast(2).coerceAtMost(4)
                    val s = inline(n, mutableListOf()).trim()
                    if (hasText(s)) out.append("<h$level>").append(s).append("</h$level>\n")
                }
                tag == "blockquote" -> {
                    flush(); out.append("<blockquote>\n"); blocks(n); flush(); out.append("</blockquote>\n")
                }
                tag == "ul" || tag == "ol" -> {
                    flush()
                    val items = n.children().filter { it.tagName() == "li" }
                        .map { li -> inline(li, mutableListOf()).trim() }.filter { hasText(it) }
                    if (items.isNotEmpty()) {
                        out.append("<$tag>\n"); items.forEach { out.append("<li>").append(it).append("</li>\n") }; out.append("</$tag>\n")
                    }
                }
                tag == "figure" || tag == "picture" -> {
                    flush()
                    val names = n.select("img").mapNotNull { images.add(it) }
                    val cap = n.selectFirst("figcaption")?.let { inline(it, mutableListOf()).trim() }.orEmpty()
                    if (names.isNotEmpty()) {
                        out.append("<figure>")
                        names.forEach { out.append("<img src=\"images/$it\" alt=\"\"/>") }
                        if (hasText(cap)) out.append("<figcaption>").append(cap).append("</figcaption>")
                        out.append("</figure>\n")
                    } else if (hasText(cap)) {
                        out.append("<p class=\"caption\">").append(cap).append("</p>\n")
                    }
                }
                tag == "img" -> {
                    images.add(n)?.let { flush(); out.append("<figure><img src=\"images/$it\" alt=\"\"/></figure>\n") }
                }
                tag == "pre" -> {
                    flush(); out.append("<pre>").append(esc(n.wholeText())).append("</pre>\n")
                }
                tag == "hr" -> { flush(); out.append("<hr/>\n") }
                tag == "br" -> pending.append("<br/>")
                tag == "table" -> { flush(); table(n) }
                tag == "figcaption" -> {
                    flush()
                    val s = inline(n, mutableListOf()).trim()
                    if (hasText(s)) out.append("<p class=\"caption\">").append(s).append("</p>\n")
                }
                tag in BLOCKS -> { flush(); blocks(n); flush() }
                else -> {
                    val after = mutableListOf<String>()
                    pending.append(inline(n, after))
                    if (after.isNotEmpty()) { flush(); after.forEach { out.append(it) } }
                }
            }
        }

        /** The element's content as inline XHTML; pictures found inside go to [after] (shown after the paragraph). */
        private fun inline(el: Element, after: MutableList<String>): String {
            val sb = StringBuilder()
            for (n in el.childNodes()) inlineNode(n, sb, after)
            return sb.toString().replace(Regex(" {2,}"), " ")
        }

        private fun inlineNode(n: Node, sb: StringBuilder, after: MutableList<String>) {
            if (n is TextNode) { sb.append(collapse(n.wholeText)); return }
            if (n !is Element) return
            val tag = n.tagName().lowercase(Locale.ROOT)
            when {
                tag == "br" -> sb.append("<br/>")
                tag == "img" -> images.add(n)?.let { after += "<figure><img src=\"images/$it\" alt=\"\"/></figure>\n" }
                tag == "a" -> {
                    val href = n.absUrl("href")
                    val inner = inline(n, after)
                    if (href.startsWith("http") && hasText(inner)) sb.append("<a href=\"").append(escAttr(href)).append("\">").append(inner).append("</a>")
                    else sb.append(inner)
                }
                tag in INLINE_KEEP -> {
                    val t = INLINE_KEEP.getValue(tag)
                    val inner = inline(n, after)
                    if (hasText(inner)) sb.append("<$t>").append(inner).append("</$t>") else sb.append(inner)
                }
                tag in BLOCKS -> { sb.append(' ').append(inline(n, after).trim()).append(' ') }
                else -> sb.append(inline(n, after))
            }
        }

        private fun table(t: Element) {
            val rows = t.select("tr").filter { it.closest("table") == t }
            if (rows.isEmpty()) return
            out.append("<table>\n")
            rows.forEach { r ->
                out.append("<tr>")
                r.children().filter { it.tagName() == "td" || it.tagName() == "th" }.forEach { c ->
                    val tag = c.tagName()
                    out.append("<$tag>").append(inline(c, mutableListOf()).trim()).append("</$tag>")
                }
                out.append("</tr>\n")
            }
            out.append("</table>\n")
        }

        private fun collapse(s: String) = esc(s.replace(' ', ' ').replace(Regex("\\s+"), " "))
    }

    // ------------------------------------------------------------------ EPUB parts

    private fun esc(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when (ch) {
                '&' -> sb.append("&amp;"); '<' -> sb.append("&lt;"); '>' -> sb.append("&gt;")
                else -> if (ch == '\t' || ch == '\n' || ch == '\r' || ch >= ' ') sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun escAttr(s: String) = esc(s).replace("\"", "&quot;")

    private fun joinNames(n: List<String>) = when (n.size) {
        0 -> ""; 1 -> n[0]; 2 -> "${n[0]} and ${n[1]}"; else -> n.dropLast(1).joinToString(", ") + " and " + n.last()
    }

    private fun chapter(a: Article): String {
        val kicker = listOf(a.site, a.published).filter { it.isNotBlank() }.joinToString(" · ")
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="${escAttr(a.lang)}" lang="${escAttr(a.lang)}">
<head><meta charset="UTF-8"/><title>${esc(a.title)}</title><link rel="stylesheet" type="text/css" href="style.css"/></head>
<body>
<section epub:type="chapter">
""")
        if (kicker.isNotBlank()) sb.append("<p class=\"kicker\">").append(esc(kicker)).append("</p>\n")
        sb.append("<h1>").append(esc(a.title)).append("</h1>\n")
        if (a.standfirst.isNotBlank()) sb.append("<p class=\"standfirst\">").append(esc(a.standfirst)).append("</p>\n")
        if (a.authors.isNotEmpty()) sb.append("<p class=\"byline\">").append(esc(joinNames(a.authors))).append("</p>\n")
        sb.append(a.bodyXhtml)
        val from = if (a.url.isNotBlank()) "Saved from <a href=\"${escAttr(a.url)}\">${esc(a.site.ifBlank { a.url })}</a>" else "Saved"
        sb.append("<p class=\"saved\">").append(from).append(" on ").append(esc(savedDate(a.savedAt))).append(".</p>\n")
        sb.append("</section>\n</body>\n</html>\n")
        return sb.toString()
    }

    private fun nav(a: Article) = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="${escAttr(a.lang)}" lang="${escAttr(a.lang)}">
<head><meta charset="UTF-8"/><title>${esc(a.title)}</title></head>
<body><nav epub:type="toc" id="toc"><h1>Contents</h1><ol><li><a href="article.xhtml">${esc(a.title)}</a></li></ol></nav></body>
</html>
"""

    private fun opf(a: Article, cover: Image?): String {
        val modified = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .format(java.time.Instant.ofEpochMilli(a.savedAt).atZone(ZoneId.of("UTC")))
        val id = "urn:uuid:" + UUID.nameUUIDFromBytes((a.url.ifBlank { a.title } + a.savedAt).toByteArray())
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid" xml:lang="${escAttr(a.lang)}">
<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
<dc:identifier id="uid">$id</dc:identifier>
<dc:title>${esc(a.title)}</dc:title>
<dc:language>${esc(a.lang)}</dc:language>
""")
        a.authors.forEach { sb.append("<dc:creator>").append(esc(it)).append("</dc:creator>\n") }
        if (a.site.isNotBlank()) sb.append("<dc:publisher>").append(esc(a.site)).append("</dc:publisher>\n")
        if (a.url.isNotBlank()) sb.append("<dc:source>").append(esc(a.url)).append("</dc:source>\n")
        if (a.publishedIso.isNotBlank()) sb.append("<dc:date>").append(esc(a.publishedIso)).append("</dc:date>\n")
        if (a.standfirst.isNotBlank()) sb.append("<dc:description>").append(esc(a.standfirst)).append("</dc:description>\n")
        if (cover != null) sb.append("<meta name=\"cover\" content=\"cover-image\"/>\n")
        sb.append("<meta property=\"dcterms:modified\">$modified</meta>\n</metadata>\n<manifest>\n")
        sb.append("<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>\n")
        sb.append("<item id=\"css\" href=\"style.css\" media-type=\"text/css\"/>\n")
        sb.append("<item id=\"article\" href=\"article.xhtml\" media-type=\"application/xhtml+xml\"/>\n")
        a.images.forEachIndexed { i, img ->
            val itemId = if (img === cover) "cover-image" else "img$i"
            val props = if (img === cover) " properties=\"cover-image\"" else ""
            sb.append("<item id=\"$itemId\" href=\"images/${img.name}\" media-type=\"${img.mime}\"$props/>\n")
        }
        sb.append("</manifest>\n<spine>\n<itemref idref=\"article\"/>\n</spine>\n</package>\n")
        return sb.toString()
    }

    private val CSS = """
body { margin: 0 4%; font-family: serif; line-height: 1.5; }
.kicker { font-family: sans-serif; font-size: 0.75em; letter-spacing: 0.08em; text-transform: uppercase; border-bottom: 1px solid #000; padding-bottom: 0.3em; margin: 0 0 0.8em; }
h1 { font-size: 1.7em; line-height: 1.2; margin: 0 0 0.4em; }
h2, h3, h4 { margin: 1.4em 0 0.4em; line-height: 1.25; }
.standfirst { font-size: 1.12em; font-style: italic; margin: 0 0 0.8em; }
.byline { font-family: sans-serif; font-size: 0.85em; border-top: 1px solid #000; border-bottom: 1px solid #000; padding: 0.3em 0; margin: 0 0 1.2em; }
p { margin: 0 0 0.8em; }
figure { margin: 1em 0; }
figure img { max-width: 100%; height: auto; display: block; }
figcaption, .caption { font-family: sans-serif; font-size: 0.8em; margin-top: 0.3em; }
blockquote { margin: 1em 0; padding-left: 1em; border-left: 2px solid #000; }
table { border-collapse: collapse; font-size: 0.9em; }
td, th { border-bottom: 1px solid #000; padding: 0.2em 0.5em; text-align: left; }
.saved { font-family: sans-serif; font-size: 0.75em; border-top: 1px solid #000; padding-top: 0.4em; margin-top: 2em; }
"""
}
