package com.example.reader

import android.content.Context
import com.example.data.local.AppDatabase
import com.example.data.local.DocumentEntity
import com.example.server.LibraryImporter
import com.example.server.LibraryOps
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Dispatches: a temporary reading inbox for news and other passing things.
 *
 * - An item is a library document with category DISPATCH, kept in Readmark/Dispatches/<Title>/.
 * - A web page (a shared link, or an uploaded .html such as a SingleFile page) is saved as a small
 *   clean EPUB made by [DispatchSnapshot], so it reads and takes notes like any article on the
 *   tablet and in the web view. PDFs and EPUBs are kept as they are.
 * - After [LIFETIME_DAYS] days an item without notes is deleted. An item with notes (highlights)
 *   is kept for good: it moves to Articles, tagged "dispatch", and its saved copy stays with the
 *   notes as the frozen text they point into.
 * - "Keep" does the same at any time.
 */
object Dispatches {
    const val CATEGORY = "DISPATCH"
    const val LIFETIME_DAYS = 7
    const val LIFETIME_MS = LIFETIME_DAYS * 24L * 60 * 60 * 1000
    const val KEPT_TAG = "dispatch"

    private val sweepLock = Mutex()
    @Volatile private var lastSweep = 0L

    fun isDispatch(d: DocumentEntity) = d.category.equals(CATEGORY, true)

    fun expiresAt(d: DocumentEntity) = d.dateAdded + LIFETIME_MS

    /** Whole days left, rounded up (0 = expires today). */
    fun daysLeft(d: DocumentEntity, now: Long = System.currentTimeMillis()): Int =
        ((expiresAt(d) - now).coerceAtLeast(0L) + 86_399_999L).div(86_400_000L).toInt()

    /** “5 days left”, or what happens to an item with notes. */
    fun statusLabel(d: DocumentEntity, noteCount: Int, now: Long = System.currentTimeMillis()): String {
        val left = daysLeft(d, now)
        val whenText = when (left) { 0 -> "today"; 1 -> "in 1 day"; else -> "in $left days" }
        return if (noteCount > 0) "Has notes · moves to Articles $whenText" else "Deleted $whenText"
    }

    // ------------------------------------------------------------------ front page

    /** What the newspaper-style front page shows of an item: its lead photo (if any), the site and date line, and an excerpt. */
    class Preview(val hasPhoto: Boolean, val kicker: String, val excerpt: String)

    private val previews = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Preview>>()

    /**
     * Read from the saved EPUB: the lead photo is its cover image (the same picture the library shows as
     * the item's cover), the kicker line is "Site · date", the excerpt is the standfirst or first paragraph.
     * A PDF or other file has no photo and no excerpt. Cached per file and modification time.
     */
    fun preview(d: DocumentEntity): Preview {
        val f = File(d.filePath)
        if (!f.isFile || !d.fileType.equals("EPUB", true)) return Preview(false, "", "")
        val key = f.absolutePath
        previews[key]?.let { (mtime, p) -> if (mtime == f.lastModified()) return p }
        val p = runCatching {
            java.util.zip.ZipFile(f).use { zip ->
                val opf = zip.entries().asSequence().firstOrNull { it.name.endsWith(".opf") }?.let { e -> zip.getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) } }.orEmpty()
                val hasPhoto = opf.contains("cover-image")
                val chapter = zip.getEntry("OEBPS/article.xhtml")?.let { e -> zip.getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) } }.orEmpty()
                val doc = org.jsoup.Jsoup.parse(chapter)
                val kicker = doc.selectFirst("p.kicker")?.text().orEmpty()
                val excerpt = (doc.selectFirst("p.standfirst") ?: doc.select("p").firstOrNull { p ->
                    p.classNames().none { it in setOf("kicker", "byline", "saved", "caption") } && p.text().length > 40
                })?.text().orEmpty()
                Preview(hasPhoto, kicker, if (excerpt.length > 320) excerpt.take(317).substringBeforeLast(' ') + "…" else excerpt)
            }
        }.getOrDefault(Preview(false, "", ""))
        previews[key] = f.lastModified() to p
        return p
    }

    // ------------------------------------------------------------------ expiry

    /** Runs [sweep] at most once an hour (app start, opening the library in the browser). */
    suspend fun sweepThrottled(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastSweep < 60 * 60 * 1000L) return
        lastSweep = now
        runCatching { sweep(context) }
    }

    /** Expires dispatches older than [LIFETIME_DAYS]: kept as articles when they have notes, otherwise deleted. Returns how many expired. */
    suspend fun sweep(context: Context, now: Long = System.currentTimeMillis()): Int = sweepLock.withLock {
        val app = context.applicationContext
        val db = AppDatabase.getInstance(app)
        val ops = LibraryOps(app)
        // On a phone paired with a tablet, a dispatch already sent to the tablet is the tablet's to expire or keep
        // (its notes are there too); the phone follows at its next sync (TabletLink.mirrorDispatches).
        val due = db.documentDao().getAllDocumentsSnapshot().filter { isDispatch(it) && expiresAt(it) <= now && !TabletLink.knows(app, it.uuid) }
        for (d in due) {
            runCatching {
                if (db.highlightDao().getHighlightsListForDocument(d.id).isNotEmpty()) keep(app, d)
                else ops.deleteDocument(d)
            }
        }
        due.size
    }

    /** Keeps a dispatch for good: it becomes an article (tagged “dispatch”), with its saved copy and notes. */
    suspend fun keep(context: Context, d: DocumentEntity): DocumentEntity {
        val ops = LibraryOps(context.applicationContext)
        val moved = ops.changeCategory(d, "ARTICLE")
        val tags = moved.tags.split(',').map { it.trim() }.filter { it.isNotBlank() }
        if (tags.any { it.equals(KEPT_TAG, true) }) return moved
        val tagged = moved.copy(tags = (tags + KEPT_TAG).joinToString(", "))
        ops.repository.updateDocument(tagged)
        return tagged
    }

    // ------------------------------------------------------------------ saving

    class Saved(val document: DocumentEntity, val wordCount: Int, val thin: Boolean)

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).followRedirects(true).build()
    }
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    /** The first web address in shared text (browsers share “Title https://…” or just the address). */
    fun linkIn(text: String?): String? =
        text?.let { Regex("""https?://[^\s<>"]+""").find(it)?.value?.trimEnd('.', ',', ')', ']', '»', '"') }

    /**
     * Saves a snapshot of the page at [url]: fetched here, cleaned and made into an EPUB.
     * Pages behind a paywall or a consent screen may give little text; [Saved.thin] says so.
     */
    suspend fun saveLink(context: Context, url: String, sharedText: String? = null, category: String = CATEGORY): Saved {
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/pdf;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "nb-NO,nb;q=0.9,no;q=0.8,en;q=0.7").build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("The page answered ${res.code}.")
            val type = res.header("Content-Type").orEmpty().lowercase()
            val body = res.body ?: throw IllegalStateException("The page was empty.")
            val finalUrl = res.request.url.toString()
            if (type.contains("pdf") || finalUrl.lowercase().substringBefore('?').endsWith(".pdf")) {
                val tmp = File(context.cacheDir, "dispatch-${System.nanoTime()}.pdf")
                tmp.outputStream().use { out -> body.byteStream().use { it.copyTo(out) } }
                return try {
                    val name = finalUrl.substringBefore('?').substringAfterLast('/').ifBlank { "document.pdf" }
                    Saved(LibraryImporter.import(context, LibraryOps(context.applicationContext), tmp, name, category), 0, false)
                } finally { tmp.delete() }
            }
            val html = body.string()
            val article = DispatchSnapshot.fromHtml(html, finalUrl, loadImage = ::download)
            val fallbackTitle = sharedText?.replace(url, "")?.trim()?.lineSequence()?.firstOrNull { it.isNotBlank() }?.take(140)
            val usable = if (article.title == "Untitled dispatch" && !fallbackTitle.isNullOrBlank())
                DispatchSnapshot.Article(fallbackTitle, article.authors, article.site, article.url, article.published, article.publishedIso,
                    article.savedAt, article.lang, article.standfirst, article.bodyXhtml, article.images, article.wordCount)
            else article
            return Saved(importArticle(context, usable, category), usable.wordCount, DispatchSnapshot.looksEmpty(usable))
        }
    }

    /** Saves shared text that has no link. */
    suspend fun saveText(context: Context, text: String, title: String, category: String = CATEGORY): Saved {
        val a = DispatchSnapshot.fromText(text, title)
        return Saved(importArticle(context, a, category), a.wordCount, false)
    }

    /** An .html file (e.g. saved with SingleFile) made into the EPUB snapshot. Returns the EPUB, in the cache folder. */
    fun htmlFileToEpub(context: Context, html: File, originalName: String): File {
        val a = DispatchSnapshot.fromHtml(html.readText(Charsets.UTF_8))
        val out = File(context.cacheDir, "dispatch-${System.nanoTime()}/" + epubName(a.title.ifBlank { originalName.substringBeforeLast('.') }))
        DispatchSnapshot.writeEpub(a, out)
        return out
    }

    private suspend fun importArticle(context: Context, a: DispatchSnapshot.Article, category: String): DocumentEntity {
        val out = File(context.cacheDir, "dispatch-${System.nanoTime()}/" + epubName(a.title))
        DispatchSnapshot.writeEpub(a, out)
        return try {
            LibraryImporter.import(context, LibraryOps(context.applicationContext), out, out.name, category)
        } finally {
            out.parentFile?.deleteRecursively()
        }
    }

    private fun epubName(title: String) =
        com.example.data.StorageManager.sanitizeName(title).take(90).ifBlank { "Dispatch" } + ".epub"

    private fun download(u: String): ByteArray? = runCatching {
        http.newCall(Request.Builder().url(u).header("User-Agent", USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return@use null
            val len = r.body?.contentLength() ?: -1
            if (len > 8L * 1024 * 1024) return@use null
            r.body?.bytes()
        }
    }.getOrNull()
}
