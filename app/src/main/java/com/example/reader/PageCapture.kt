package com.example.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * On the phone: a page of a physical book, photographed. The photo is turned upright, made smaller,
 * and read here with ML Kit (no network): its words with their places, and the printed page number.
 *
 * Captures wait in a queue on the phone (filesDir/page-captures/<id>/: photo.jpg, capture.json) and go
 * to the tablet with the next sync, so a page can be taken away from home. A physical book can be made
 * on the phone too, away from home: it is made on the tablet with the same ID at the next sync.
 */
object PageCapture {
    /** Long side of the kept photo, in pixels: sharp enough to read on the tablet, small enough to send. */
    private const val MAX_SIDE = 2200

    class Processed(val photo: File, val width: Int, val height: Int, val words: JSONArray, val printed: String, val lineCount: Int)

    data class Queued(
        val id: String, val bookUuid: String, val bookTitle: String, val printed: String, val capturedAt: Long,
        val mode: String, val dir: File
    )

    /** A book made on this phone, waiting to be made on the tablet. */
    data class NewBook(val uuid: String, val title: String, val author: String, val room: String, val shelf: String, val note: String)

    private val _queue = MutableStateFlow(0)
    /** Bumped when the queue changes. */
    val changes: StateFlow<Int> = _queue

    private fun root(ctx: Context) = File(ctx.filesDir, "page-captures").apply { mkdirs() }

    // ------------------------------------------------------------------ reading a photo

    /** Upright, smaller, read: the photo at [uri] made ready to keep. */
    suspend fun process(ctx: Context, uri: Uri): Processed = withContext(Dispatchers.Default) {
        val bmp = withContext(Dispatchers.IO) { loadUpright(ctx, uri) } ?: throw IllegalStateException("The photo could not be opened.")
        val dir = File(ctx.cacheDir, "page-capture").apply { mkdirs() }
        val out = File(dir, "page-${System.nanoTime()}.jpg")
        withContext(Dispatchers.IO) { out.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) } }
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val text = try { recognizer.process(InputImage.fromBitmap(bmp, 0)).await() } finally { recognizer.close() }
        val w = bmp.width.toFloat(); val h = bmp.height.toFloat()
        val words = JSONArray()
        val lines = ArrayList<PageNumberFinder.Line>()
        for (block in text.textBlocks) for (line in block.lines) {
            val lb = line.boundingBox ?: continue
            lines.add(PageNumberFinder.Line(line.text, lb.left / w, lb.top / h, lb.right / w, lb.bottom / h))
            for (el in line.elements) {
                val r = el.boundingBox ?: continue
                words.put(JSONArray().put(el.text).put(r.left / w).put(r.top / h).put(r.right / w).put(r.bottom / h))
            }
        }
        Processed(out, bmp.width, bmp.height, words, PageNumberFinder.find(lines), lines.size)
    }

    private fun loadUpright(ctx: Context, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val raw = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) } ?: return null
        val degrees = runCatching {
            ctx.contentResolver.openInputStream(uri)?.use { s ->
                when (android.media.ExifInterface(s).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                    android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        }.getOrDefault(0)
        val scale = MAX_SIDE.toFloat() / maxOf(raw.width, raw.height)
        val m = Matrix().apply { if (scale < 1f) postScale(scale, scale); if (degrees != 0) postRotate(degrees.toFloat()) }
        return if (m.isIdentity) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    }

    // ------------------------------------------------------------------ the queue

    /** Keeps a capture until the next sync. [mode]: "ask", "add" or "replace:<pageId>" (see [PhysicalBooks.addPage]). */
    fun enqueue(ctx: Context, p: Processed, bookUuid: String, bookTitle: String, printed: String, mode: String): Queued {
        val id = UUID.randomUUID().toString()
        val dir = File(root(ctx), id).apply { mkdirs() }
        val photo = File(dir, "photo.jpg")
        if (!p.photo.renameTo(photo)) { p.photo.copyTo(photo, true); p.photo.delete() }
        val now = System.currentTimeMillis()
        JSONObject().put("id", id).put("bookUuid", bookUuid).put("bookTitle", bookTitle).put("printed", PhysicalBooks.cleanLabel(printed))
            .put("w", p.width).put("h", p.height).put("words", p.words).put("capturedAt", now).put("mode", mode)
            .let { File(dir, "capture.json").writeText(it.toString()) }
        _queue.value++
        return Queued(id, bookUuid, bookTitle, PhysicalBooks.cleanLabel(printed), now, mode, dir)
    }

    fun queued(ctx: Context): List<Queued> = root(ctx).listFiles()?.mapNotNull { d ->
        runCatching {
            val o = JSONObject(File(d, "capture.json").readText())
            if (!File(d, "photo.jpg").isFile) return@runCatching null
            Queued(o.getString("id"), o.getString("bookUuid"), o.optString("bookTitle"), o.optString("printed"), o.optLong("capturedAt"), o.optString("mode", "ask"), d)
        }.getOrNull()
    }.orEmpty().sortedBy { it.capturedAt }

    fun remove(ctx: Context, q: Queued) { q.dir.deleteRecursively(); _queue.value++ }

    fun photo(q: Queued) = File(q.dir, "photo.jpg")

    // ------------------------------------------------------------------ books made on the phone

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("page_capture", Context.MODE_PRIVATE)

    fun newBooks(ctx: Context): List<NewBook> = runCatching {
        val a = JSONArray(prefs(ctx).getString("newBooks", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map { NewBook(it.getString("uuid"), it.optString("title"), it.optString("author"), it.optString("room"), it.optString("shelf"), it.optString("note")) }
    }.getOrDefault(emptyList())

    fun addNewBook(ctx: Context, title: String, author: String, room: String, shelf: String, note: String): NewBook {
        val b = NewBook(UUID.randomUUID().toString(), title.trim(), author.trim(), room.trim(), shelf.trim(), note.trim())
        saveNewBooks(ctx, newBooks(ctx) + b)
        _queue.value++
        return b
    }

    fun newBookMade(ctx: Context, uuid: String) { saveNewBooks(ctx, newBooks(ctx).filter { it.uuid != uuid }); _queue.value++ }

    private fun saveNewBooks(ctx: Context, list: List<NewBook>) {
        prefs(ctx).edit().putString("newBooks", JSONArray().apply { list.forEach { put(JSONObject().put("uuid", it.uuid).put("title", it.title).put("author", it.author).put("room", it.room).put("shelf", it.shelf).put("note", it.note)) } }.toString()).apply()
    }

    // ------------------------------------------------------------------ what the tablet has (for spotting a page taken before)

    /** The pages of the tablet's physical books as last synced: book uuid → (page id, printed number). */
    fun knownPages(ctx: Context, bookUuid: String): List<Pair<String, String>> = runCatching {
        val a = JSONObject(prefs(ctx).getString("known", "{}")).optJSONArray(bookUuid) ?: JSONArray()
        (0 until a.length()).map { a.getJSONObject(it) }.map { it.getString("id") to it.optString("printed") }
    }.getOrDefault(emptyList())

    fun saveKnownPages(ctx: Context, bookUuid: String, pages: JSONArray) {
        val all = runCatching { JSONObject(prefs(ctx).getString("known", "{}")) }.getOrDefault(JSONObject())
        all.put(bookUuid, JSONArray().apply { for (i in 0 until pages.length()) pages.optJSONObject(i)?.let { put(JSONObject().put("id", it.optString("id")).put("printed", it.optString("printed"))) } })
        prefs(ctx).edit().putString("known", all.toString()).apply()
    }

    /** A cached small photo of a page on the tablet (for the side-by-side comparison), or null. */
    fun cachedThumb(ctx: Context, bookUuid: String, pageId: String): File? =
        File(File(ctx.cacheDir, "physical-thumbs"), "$bookUuid-$pageId.jpg").takeIf { it.isFile && it.length() > 0 }

    fun thumbFile(ctx: Context, bookUuid: String, pageId: String): File =
        File(File(ctx.cacheDir, "physical-thumbs").apply { mkdirs() }, "$bookUuid-$pageId.jpg")

    /** The page already captured (on the tablet, or waiting here) with the same printed number, if any. */
    fun earlier(ctx: Context, bookUuid: String, printed: String): Earlier? {
        val k = PhysicalBooks.orderKey(printed)
        if (k.first == 2) return null
        queued(ctx).lastOrNull { it.bookUuid == bookUuid && PhysicalBooks.orderKey(it.printed) == k }?.let { return Earlier(null, it, it.printed) }
        knownPages(ctx, bookUuid).firstOrNull { PhysicalBooks.orderKey(it.second) == k }?.let { return Earlier(it.first, null, it.second) }
        return null
    }

    /** [tabletPageId]: a page on the tablet; [queued]: a photo still waiting on this phone. */
    class Earlier(val tabletPageId: String?, val queued: Queued?, val printed: String)
}

/**
 * Finds the printed page number among the lines read off a photo: a line that is only a number (arabic or
 * roman) near the top or bottom of the page, or a running head that starts or ends with one.
 * Places are fractions of the photo (0–1). Returns "" when none is found.
 */
object PageNumberFinder {
    data class Line(val text: String, val left: Float, val top: Float, val right: Float, val bottom: Float)

    private val roman = Regex("^[ivxlc]{1,7}$")

    private fun number(token: String): String? {
        val t = token.trim().trim('—', '–', '-', '·', '.', '[', ']', '(', ')', '|', '•', ',')
        if (t.isEmpty()) return null
        if (t.all { it.isDigit() } && t.length <= 4) return t.toInt().takeIf { it in 1..3000 }?.toString()
        val low = t.lowercase()
        if (roman.matches(low) && PhysicalBooks.romanValue(low) != null) return low
        return null
    }

    fun find(lines: List<Line>): String {
        if (lines.isEmpty()) return ""
        val top = lines.minOf { it.top }; val bottom = lines.maxOf { it.bottom }
        val span = (bottom - top).coerceAtLeast(0.01f)
        class Hit(val label: String, val score: Double)
        val hits = ArrayList<Hit>()
        for (l in lines) {
            val mid = (l.top + l.bottom) / 2
            val fromTop = (mid - top) / span; val fromBottom = (bottom - mid) / span
            val edge = minOf(fromTop, fromBottom)
            if (edge > 0.12f) continue
            val tokens = l.text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            if (tokens.isEmpty()) continue
            val closeness = 1.0 - edge / 0.12
            if (tokens.size == 1) {
                number(tokens[0])?.let { n -> hits.add(Hit(n, 3.0 + closeness + (if (n.first().isDigit()) 0.2 else 0.0))) }
            } else if (tokens.size <= 9) {
                // A running head: "42  THE REPUBLIC" or "CHAPTER TWO  43" (roman numerals here would too often be words).
                val first = number(tokens.first())?.takeIf { it.first().isDigit() }
                val last = number(tokens.last())?.takeIf { it.first().isDigit() }
                (first ?: last)?.let { n -> hits.add(Hit(n, 2.0 + closeness)) }
            }
        }
        return hits.maxByOrNull { it.score }?.label.orEmpty()
    }
}
