package com.example.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.example.data.StorageManager
import com.example.data.local.AppDatabase
import com.example.data.local.DocumentEntity
import com.example.server.LibraryImporter
import com.example.server.LibraryOps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Physical books: printed books on a shelf at home, read on paper, with pages photographed on the phone.
 *
 * A physical book is an ordinary library book (category BOOK) whose file is a PDF made here from the
 * photographed pages: each page is the photo with the words read off it (OCR, on the phone) laid over it
 * as invisible text. So the text can be selected, highlighted and noted in the tablet's PDF reader and in
 * the web view, like any PDF, and the notes are saved like any other book's.
 *
 * What makes it physical is the folder `.physical` beside the PDF:
 *  - `book.json`: where the book is kept (room, shelf, a note), the pages in reading order, captures that
 *    wait for a decision (a page that was photographed before), and the captures already received.
 *  - `pages/<id>.jpg` and `pages/<id>.json` (the words on it, each as [text, left, top, right, bottom], 0–1).
 *
 * Pages are kept in the order of their printed numbers (roman before arabic, pages without a number last),
 * and the PDF is made again whenever a page is added, replaced, renumbered or removed. Notes follow their
 * page when the order changes, and a replaced page keeps the notes of the one it replaces.
 */
object PhysicalBooks {
    private const val DIR = ".physical"
    private val lock = Mutex()

    private val _changes = MutableStateFlow(0L)
    /** Bumped when a physical book's pages or place change (screens that show them watch it). */
    val changes: StateFlow<Long> = _changes

    data class Location(val room: String = "", val shelf: String = "", val note: String = "") {
        fun label(): String = listOf(room, shelf).filter { it.isNotBlank() }.joinToString(", ").let { if (note.isNotBlank()) (if (it.isBlank()) note else "$it ($note)") else it }
        fun toJson(): JSONObject = JSONObject().put("room", room).put("shelf", shelf).put("note", note)
        companion object {
            fun of(o: JSONObject?) = Location(o?.optString("room").orEmpty(), o?.optString("shelf").orEmpty(), o?.optString("note").orEmpty())
        }
    }

    /** One photographed page. [duplicateOf]: for a capture waiting for a decision, the page it seems to repeat. */
    data class Page(
        val id: String, val printed: String, val capturedAt: Long, val width: Int, val height: Int,
        val captureId: String = "", val duplicateOf: String = ""
    ) {
        fun toJson(): JSONObject = JSONObject().put("id", id).put("printed", printed).put("capturedAt", capturedAt).put("w", width).put("h", height)
            .put("captureId", captureId).apply { if (duplicateOf.isNotBlank()) put("duplicateOf", duplicateOf) }
        companion object {
            fun of(o: JSONObject) = Page(o.getString("id"), o.optString("printed"), o.optLong("capturedAt"), o.optInt("w"), o.optInt("h"),
                o.optString("captureId"), o.optString("duplicateOf"))
        }
    }

    data class Book(val location: Location, val pages: List<Page>, val pending: List<Page>, val captures: List<String>) {
        fun toJson(): JSONObject = JSONObject().put("version", 1).put("location", location.toJson())
            .put("pages", JSONArray().apply { pages.forEach { put(it.toJson()) } })
            .put("pending", JSONArray().apply { pending.forEach { put(it.toJson()) } })
            .put("captures", JSONArray(captures.takeLast(2000)))
        companion object {
            fun of(o: JSONObject): Book {
                fun list(n: String) = o.optJSONArray(n)?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { Page.of(it) } }.orEmpty()
                return Book(Location.of(o.optJSONObject("location")), list("pages"), list("pending"),
                    o.optJSONArray("captures")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty())
            }
        }
    }

    // ------------------------------------------------------------------ where things are

    private fun folder(d: DocumentEntity): File? = File(d.filePath).parentFile?.takeIf { !StorageManager.isShelfFolderName(it.name) }
    private fun dir(d: DocumentEntity): File? = folder(d)?.let { File(it, DIR) }
    private fun bookFile(d: DocumentEntity): File? = dir(d)?.let { File(it, "book.json") }
    private fun pagesDir(d: DocumentEntity): File? = dir(d)?.let { File(it, "pages") }

    fun isPhysical(d: DocumentEntity): Boolean = runCatching { bookFile(d)?.isFile == true }.getOrDefault(false)

    fun read(d: DocumentEntity): Book? = runCatching { bookFile(d)?.takeIf { it.isFile }?.let { Book.of(JSONObject(it.readText())) } }.getOrNull()

    private fun write(d: DocumentEntity, b: Book) {
        val f = bookFile(d) ?: throw IllegalStateException("This book has no folder of its own.")
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(b.toJson().toString())
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    fun photo(d: DocumentEntity, pageId: String): File? =
        pagesDir(d)?.let { File(it, safeId(pageId) + ".jpg") }?.takeIf { it.isFile }

    fun words(d: DocumentEntity, pageId: String): JSONArray =
        runCatching { pagesDir(d)?.let { File(it, safeId(pageId) + ".json") }?.takeIf { it.isFile }?.let { JSONArray(it.readText()) } }.getOrNull() ?: JSONArray()

    private fun safeId(s: String) = s.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64).ifBlank { "page" }

    /** A small copy of a page's photo (for the side-by-side comparison and the page lists), cached beside it. */
    fun thumbnail(d: DocumentEntity, pageId: String, width: Int = 360): File? {
        val src = photo(d, pageId) ?: return null
        val out = File(src.parentFile, "${safeId(pageId)}.w$width.jpg")
        if (out.isFile && out.lastModified() >= src.lastModified()) return out
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(src.path, opts)
            var sample = 1
            while (opts.outWidth / (sample * 2) >= width) sample *= 2
            val bmp = BitmapFactory.decodeFile(src.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val scaled = if (bmp.width > width) Bitmap.createScaledBitmap(bmp, width, (bmp.height * width.toFloat() / bmp.width).toInt().coerceAtLeast(1), true) else bmp
            out.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            out
        }.getOrNull()
    }

    // ------------------------------------------------------------------ order and page numbers

    /** Sort key of a printed page number: roman numerals (front matter) first, then arabic, then pages without a number. */
    fun orderKey(printed: String): Pair<Int, Int> {
        val t = printed.trim().lowercase()
        t.toIntOrNull()?.let { return 1 to it }
        romanValue(t)?.let { return 0 to it }
        return 2 to 0
    }

    fun romanValue(s: String): Int? {
        if (s.isEmpty() || !s.matches(Regex("[ivxlcdm]+"))) return null
        val v = mapOf('i' to 1, 'v' to 5, 'x' to 10, 'l' to 50, 'c' to 100, 'd' to 500, 'm' to 1000)
        var total = 0
        for (i in s.indices) {
            val a = v[s[i]]!!; val b = if (i + 1 < s.length) v[s[i + 1]]!! else 0
            total += if (a < b) -a else a
        }
        return total.takeIf { it > 0 && PageNumbering.toRoman(it) == s }
    }

    /** The pages in reading order (printed number, then when they were taken). */
    fun ordered(pages: List<Page>): List<Page> =
        pages.sortedWith(compareBy<Page>({ orderKey(it.printed).first }, { orderKey(it.printed).second }, { it.capturedAt }))

    /** The same printed page as [printed], if the book has it. */
    fun samePage(pages: List<Page>, printed: String): Page? {
        val k = orderKey(printed)
        if (k.first == 2) return null
        return pages.firstOrNull { orderKey(it.printed) == k }
    }

    /** Printed numbers laid down as page-number sections, so notes, the readers and the web view show them. */
    fun sectionsFor(pages: List<Page>): List<PageNumbering.Section> {
        val out = ArrayList<PageNumbering.Section>()
        var prev: Pair<Int, Int>? = null
        pages.forEachIndexed { i, p ->
            val k = orderKey(p.printed)
            if (k.first == 2) { prev = null; return@forEachIndexed }
            val follows = prev?.let { it.first == k.first && it.second + 1 == k.second } == true
            if (!follows) out.add(PageNumbering.Section(i + 1, k.second, k.first == 0))
            prev = k
        }
        return out
    }

    // ------------------------------------------------------------------ making a physical book

    /**
     * Adds a physical book to the library: a title page stands in until the first page arrives.
     * [uuid]: kept when given (a book first made on the phone keeps its ID), so later captures find it.
     */
    suspend fun create(context: Context, title: String, author: String, location: Location, uuid: String = ""): DocumentEntity = lock.withLock {
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val dao = AppDatabase.getInstance(app).documentDao()
            if (uuid.isNotBlank()) dao.getDocumentByUuid(uuid)?.let { return@withContext it }
            val cleanTitle = title.trim().ifBlank { throw IllegalArgumentException("Give the book a title.") }
            val tmpDir = File(app.cacheDir, "physical-${System.nanoTime()}").apply { mkdirs() }
            try {
                val pdf = File(tmpDir, StorageManager.sanitizeName(cleanTitle).take(90).ifBlank { "Physical book" } + ".pdf")
                writePdf(app, pdf, cleanTitle, author.trim(), location, emptyList()) { _, _ -> null }
                val ops = LibraryOps(app)
                var doc = LibraryImporter.import(app, ops, pdf, pdf.name, "BOOK")
                if (uuid.isNotBlank()) dao.setUuid(doc.id, uuid)
                doc = dao.getDocumentById(doc.id) ?: doc
                // Its own title and author (not what was read from the stand-in page), a printed-book cover, and the text as it is in the file.
                val cover = runCatching { EpubParser.generateBookCoverBitmap(cleanTitle, author.trim().ifBlank { "Physical book" }) }.getOrNull()
                doc = ops.updateDocumentInfo(doc, cleanTitle, author.trim(), doc.tags, newCoverBitmap = cover)
                runCatching { dao.updateDocumentTextExtractionConfig(doc.id, "ORIGINAL", "", "AUTO") }
                doc = dao.getDocumentById(doc.id) ?: doc
                write(doc, Book(location, emptyList(), emptyList(), emptyList()))
                _changes.value++
                doc
            } finally { tmpDir.deleteRecursively() }
        }
    }

    suspend fun setLocation(context: Context, d: DocumentEntity, location: Location) = lock.withLock {
        withContext(Dispatchers.IO) {
            val b = read(d) ?: throw IllegalArgumentException("“${d.title}” is not a physical book.")
            write(d, b.copy(location = location))
            if (b.pages.isEmpty()) rebuild(context, d, b.copy(location = location), emptyMap())
            _changes.value++
        }
    }

    // ------------------------------------------------------------------ adding pages

    sealed class AddResult {
        data class Added(val page: Page, val replaced: Page?) : AddResult()
        /** Looks like a page already in the book: kept aside until the reader decides (see [resolve]). */
        data class NeedsDecision(val pending: Page, val existing: Page) : AddResult()
        data class AlreadyHad(val pageId: String) : AddResult()
    }

    /**
     * A photographed page arrives. [mode]: "add" (a new page, even if the number is taken: keep both),
     * "replace:<pageId>" (instead of that page, keeping its notes), or "ask" (if the number is taken, wait
     * for a decision). [captureId] makes sending the same capture twice harmless.
     */
    suspend fun addPage(
        context: Context, d: DocumentEntity, jpeg: ByteArray, printed: String, words: JSONArray,
        width: Int, height: Int, capturedAt: Long, captureId: String, mode: String
    ): AddResult = lock.withLock {
        withContext(Dispatchers.IO) {
            val b = read(d) ?: throw IllegalArgumentException("“${d.title}” is not a physical book.")
            if (captureId.isNotBlank() && captureId in b.captures) {
                val had = (b.pages + b.pending).firstOrNull { it.captureId == captureId }
                return@withContext AddResult.AlreadyHad(had?.id.orEmpty())
            }
            require(jpeg.size > 1000) { "The photo is empty." }
            val id = "p" + UUID.randomUUID().toString().replace("-", "").take(16)
            val dir = pagesDir(d)!!.apply { mkdirs() }
            File(dir, "$id.jpg").writeBytes(jpeg)
            File(dir, "$id.json").writeText(words.toString())
            val clean = cleanLabel(printed)
            val page = Page(id, clean, capturedAt.takeIf { it > 0 } ?: System.currentTimeMillis(), width, height, captureId)
            val captures = if (captureId.isNotBlank()) b.captures + captureId else b.captures
            val target = mode.substringAfter("replace:", "").takeIf { mode.startsWith("replace:") }?.let { t -> b.pages.firstOrNull { it.id == t } }
            when {
                target != null -> {
                    val next = b.copy(pages = b.pages.map { if (it.id == target.id) page else it }, captures = captures)
                    rebuild(context, d, next, mapOf(target.id to id))
                    discardFiles(d, target.id)
                    _changes.value++
                    AddResult.Added(page, target)
                }
                mode == "ask" && samePage(b.pages, clean) != null -> {
                    val existing = samePage(b.pages, clean)!!
                    val pending = page.copy(duplicateOf = existing.id)
                    write(d, b.copy(pending = b.pending + pending, captures = captures))
                    _changes.value++
                    AddResult.NeedsDecision(pending, existing)
                }
                else -> {
                    rebuild(context, d, b.copy(pages = b.pages + page, captures = captures), emptyMap())
                    _changes.value++
                    AddResult.Added(page, null)
                }
            }
        }
    }

    /**
     * The decision on a capture that looked like a page already in the book: "replace" (the new photo takes
     * the old one's place and notes), "both" (keep both), "renumber" (it is another page: [label] is its
     * number) or "discard" (keep the old one only).
     */
    suspend fun resolve(context: Context, d: DocumentEntity, pendingId: String, action: String, label: String = "") = lock.withLock {
        withContext(Dispatchers.IO) {
            val b = read(d) ?: throw IllegalArgumentException("“${d.title}” is not a physical book.")
            val p = b.pending.firstOrNull { it.id == pendingId } ?: throw NoSuchElementException("That photo has already been dealt with.")
            val rest = b.pending.filter { it.id != pendingId }
            val fresh = p.copy(duplicateOf = "")
            when (action) {
                "replace" -> {
                    val old = b.pages.firstOrNull { it.id == p.duplicateOf }
                    if (old == null) rebuild(context, d, b.copy(pages = b.pages + fresh, pending = rest), emptyMap())
                    else {
                        rebuild(context, d, b.copy(pages = b.pages.map { if (it.id == old.id) fresh.copy(printed = old.printed) else it }, pending = rest), mapOf(old.id to fresh.id))
                        discardFiles(d, old.id)
                    }
                }
                "both" -> rebuild(context, d, b.copy(pages = b.pages + fresh, pending = rest), emptyMap())
                "renumber" -> {
                    val l = cleanLabel(label)
                    require(l.isNotBlank()) { "Type the page number printed on this page." }
                    rebuild(context, d, b.copy(pages = b.pages + fresh.copy(printed = l), pending = rest), emptyMap())
                }
                "discard" -> { write(d, b.copy(pending = rest)); discardFiles(d, p.id) }
                else -> throw IllegalArgumentException("Unknown choice.")
            }
            _changes.value++
        }
    }

    /** A page's printed number, corrected by hand: the page moves to its place and keeps its notes. */
    suspend fun renumber(context: Context, d: DocumentEntity, pageId: String, label: String) = lock.withLock {
        withContext(Dispatchers.IO) {
            val b = read(d) ?: throw IllegalArgumentException("“${d.title}” is not a physical book.")
            require(b.pages.any { it.id == pageId }) { "No such page." }
            rebuild(context, d, b.copy(pages = b.pages.map { if (it.id == pageId) it.copy(printed = cleanLabel(label)) else it }), emptyMap())
            _changes.value++
        }
    }

    /** Takes a page out of the book (its notes stay in the notes list, without their page). */
    suspend fun removePage(context: Context, d: DocumentEntity, pageId: String) = lock.withLock {
        withContext(Dispatchers.IO) {
            val b = read(d) ?: throw IllegalArgumentException("“${d.title}” is not a physical book.")
            require(b.pages.any { it.id == pageId }) { "No such page." }
            rebuild(context, d, b.copy(pages = b.pages.filter { it.id != pageId }), emptyMap())
            discardFiles(d, pageId)
            _changes.value++
        }
    }

    fun cleanLabel(s: String): String {
        val t = s.trim().trim('.', '·', '-', '–', '—', '[', ']', '(', ')').trim()
        if (t.isEmpty()) return ""
        if (t.toIntOrNull() != null) return t.toInt().toString()
        val low = t.lowercase()
        return if (romanValue(low) != null) low else t.take(12)
    }

    private fun discardFiles(d: DocumentEntity, pageId: String) {
        val dir = pagesDir(d) ?: return
        dir.listFiles()?.filter { it.name.startsWith(safeId(pageId) + ".") }?.forEach { it.delete() }
    }

    // ------------------------------------------------------------------ the PDF

    /**
     * Writes the book again from its pages, in order: the PDF (photos with their words), the page numbers,
     * and the notes moved to their pages' new places. [replaced]: old page id → the page that took its place.
     */
    private suspend fun rebuild(context: Context, d: DocumentEntity, b: Book, replaced: Map<String, String>) {
        val app = context.applicationContext
        val old = read(d)?.pages.orEmpty()
        val pages = ordered(b.pages)
        val target = File(d.filePath)
        val tmp = File(target.parentFile, ".${target.name}.new")
        writePdf(app, tmp, d.title, d.author, b.location, pages) { id, _ -> photo(d, id) }
        if (!tmp.renameTo(target)) { target.delete(); if (!tmp.renameTo(target)) { tmp.copyTo(target, true); tmp.delete() } }
        write(d, b.copy(pages = pages))

        val db = AppDatabase.getInstance(app)
        db.documentDao().getDocumentById(d.id)?.let { cur ->
            val total = pages.size.coerceAtLeast(1)
            db.documentDao().updateDocument(cur.copy(totalPages = total, currentPage = cur.currentPage.coerceIn(1, total)))
        }
        val sections = sectionsFor(pages)
        PageNumbering.setSections(app, d.id, sections)

        // Notes follow their page: old position → page id → new position.
        val newIndex = pages.mapIndexed { i, p -> p.id to i + 1 }.toMap()
        fun moved(oldPage: Int): Int? {
            if (old.isEmpty()) return null
            val id = old.getOrNull(oldPage - 1)?.id ?: return null
            return newIndex[replaced[id] ?: id]
        }
        if (old.isNotEmpty()) {
            for (h in db.highlightDao().getHighlightsListForDocument(d.id)) {
                val np = moved(h.pageNumber) ?: continue
                val pdfPart = Regex("\\|PDF:(\\d+)(?:[–-](\\d+))?").find(h.printedPageLabel)
                val endOld = pdfPart?.groupValues?.getOrNull(2)?.toIntOrNull()
                val endNew = endOld?.let { moved(it) }
                val base = h.printedPageLabel.substringBefore("|PDF:")
                val stored = if (endNew != null && endNew > np) "$base|PDF:$np–$endNew" else base
                val label = if (PageNumbering.isManual(app, h.id)) h.printedPageLabel else PageNumbering.relabel(sections, np, stored)
                if (np != h.pageNumber || label != h.printedPageLabel) runCatching { db.highlightDao().updateHighlight(h.copy(pageNumber = np, printedPageLabel = label)) }
            }
        }
    }

    /** Page width in the PDF, in points (a little larger than a paperback). */
    private const val PAGE_W = 432f

    /**
     * The PDF: one page per photo, the photo filling it, and over it the words read off the photo as
     * invisible text in their places (so they can be selected, searched and highlighted). With no pages yet,
     * a title page that says where the book is and how to add pages.
     */
    private fun writePdf(context: Context, out: File, title: String, author: String, location: Location, pages: List<Page>, photoOf: (String, Int) -> File?) {
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(context)
        val font = com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA
        com.tom_roush.pdfbox.pdmodel.PDDocument().use { doc ->
            doc.documentInformation.title = title
            if (author.isNotBlank()) doc.documentInformation.author = author
            doc.documentInformation.subject = "Physical book" + location.label().let { if (it.isBlank()) "" else " · $it" }
            if (pages.isEmpty()) {
                val pg = com.tom_roush.pdfbox.pdmodel.PDPage(com.tom_roush.pdfbox.pdmodel.common.PDRectangle(PAGE_W, PAGE_W * 1.5f))
                doc.addPage(pg)
                com.tom_roush.pdfbox.pdmodel.PDPageContentStream(doc, pg).use { cs ->
                    var y = PAGE_W * 1.5f - 120f
                    fun line(text: String, size: Float, bold: Boolean = false) {
                        val f = if (bold) com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA_BOLD else font
                        for (part in wrap(encodable(f, text), f, size, PAGE_W - 96f)) {
                            cs.beginText(); cs.setFont(f, size); cs.newLineAtOffset(48f, y); cs.showText(part); cs.endText()
                            y -= size * 1.4f
                        }
                    }
                    line(title, 24f, bold = true)
                    if (author.isNotBlank()) { y -= 4f; line(author, 14f) }
                    y -= 30f
                    line("PHYSICAL BOOK", 9f, bold = true)
                    line(location.label().ifBlank { "Where it is kept: not given yet" }, 12f)
                    y -= 30f
                    line("No pages photographed yet. On the phone, choose Photograph a page and pick this book: the page is read and added here, with its text ready to highlight.", 11f)
                }
            }
            for (p in pages) {
                val photo = photoOf(p.id, 0) ?: continue
                val w = if (p.width > 0) p.width else 1000
                val hgt = if (p.height > 0) p.height else 1500
                val pw = PAGE_W; val ph = PAGE_W * hgt / w
                val pg = com.tom_roush.pdfbox.pdmodel.PDPage(com.tom_roush.pdfbox.pdmodel.common.PDRectangle(pw, ph))
                doc.addPage(pg)
                val img = photo.inputStream().use { com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory.createFromStream(doc, it) }
                val words = runCatching { JSONArray(File(photo.parentFile, photo.nameWithoutExtension + ".json").readText()) }.getOrDefault(JSONArray())
                com.tom_roush.pdfbox.pdmodel.PDPageContentStream(doc, pg).use { cs ->
                    cs.drawImage(img, 0f, 0f, pw, ph)
                    cs.beginText()
                    cs.setRenderingMode(com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode.NEITHER)
                    for (i in 0 until words.length()) {
                        val wd = words.optJSONArray(i) ?: continue
                        val text = encodable(font, wd.optString(0)).trim()
                        if (text.isEmpty()) continue
                        val l = wd.optDouble(1).toFloat(); val t = wd.optDouble(2).toFloat(); val r = wd.optDouble(3).toFloat(); val bt = wd.optDouble(4).toFloat()
                        if (r <= l || bt <= t) continue
                        val boxH = (bt - t) * ph; val boxW = (r - l) * pw
                        val size = (boxH * 0.92f).coerceIn(2f, 200f)
                        val natural = runCatching { font.getStringWidth(text) / 1000f * size }.getOrDefault(0f)
                        if (natural <= 0f) continue
                        cs.setFont(font, size)
                        cs.setHorizontalScaling((boxW / natural * 100f).coerceIn(10f, 1000f))
                        // Baseline about a fifth of the box up from its bottom (room for descenders).
                        cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix.getTranslateInstance(l * pw, ph - bt * ph + boxH * 0.2f))
                        runCatching { cs.showText("$text ") }
                    }
                    cs.endText()
                }
            }
            if (doc.numberOfPages == 0) doc.addPage(com.tom_roush.pdfbox.pdmodel.PDPage(com.tom_roush.pdfbox.pdmodel.common.PDRectangle(PAGE_W, PAGE_W * 1.5f)))
            doc.save(out)
        }
    }

    /** Only the letters the PDF's built-in font can carry; others lose their accents, or go. */
    private fun encodable(font: com.tom_roush.pdfbox.pdmodel.font.PDFont, s: String): String {
        val sb = StringBuilder()
        for (ch in s) {
            val c = if (ch == '­' || ch == '\n' || ch == '\t') ' ' else ch
            if (canEncode(font, c.toString())) { sb.append(c); continue }
            val plain = java.text.Normalizer.normalize(c.toString(), java.text.Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "")
            when {
                c == '‘' || c == '’' -> sb.append('\'')
                c == '“' || c == '”' || c == '„' -> sb.append('"')
                plain.isNotEmpty() && plain.all { canEncode(font, it.toString()) } -> sb.append(plain)
            }
        }
        return sb.toString()
    }

    private val encodeCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private fun canEncode(font: com.tom_roush.pdfbox.pdmodel.font.PDFont, s: String): Boolean =
        encodeCache.getOrPut(font.name + s) { runCatching { font.encode(s); true }.getOrDefault(false) }

    private fun wrap(text: String, font: com.tom_roush.pdfbox.pdmodel.font.PDFont, size: Float, width: Float): List<String> {
        val out = ArrayList<String>(); var line = ""
        for (w in text.split(' ').filter { it.isNotEmpty() }) {
            val next = if (line.isEmpty()) w else "$line $w"
            val wNext = runCatching { font.getStringWidth(next) / 1000f * size }.getOrDefault(0f)
            if (wNext > width && line.isNotEmpty()) { out.add(line); line = w } else line = next
        }
        if (line.isNotEmpty()) out.add(line)
        return out
    }

    // ------------------------------------------------------------------ for the web view and the phone

    fun json(d: DocumentEntity): JSONObject {
        val b = read(d) ?: return JSONObject().put("physical", false)
        return JSONObject().put("physical", true).put("location", b.location.toJson()).put("locationLabel", b.location.label())
            .put("pages", JSONArray().apply { ordered(b.pages).forEachIndexed { i, p -> put(p.toJson().put("pdfPage", i + 1)) } })
            .put("pending", JSONArray().apply { b.pending.forEach { p ->
                put(p.toJson().put("existing", b.pages.firstOrNull { it.id == p.duplicateOf }?.toJson() ?: JSONObject.NULL))
            } })
    }
}
