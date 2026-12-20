package com.example.reader

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import com.example.data.local.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * This device (usually a phone) paired with a Marginalia tablet: Settings → Connect to a tablet.
 *
 * Pairing: the tablet shows a QR code (marginalia://pair?c=CODE&t=ID&n=NAME&u=URL…); the code is traded
 * once at `POST /api/pair` for a device key, sent with every request after that. The tablet's addresses
 * are tried in turn, the last one that answered first.
 *
 * Books are downloaded with the tablet's book ID (uuid), so they can be matched later. Listening places
 * sync both ways, newest change wins, with the tablet's clock difference taken into account. Nothing is
 * lost when the tablet can't be reached: the phone keeps its place with its time, and the next sync sends it.
 */
object TabletLink {
    private const val PREFS = "tablet_link"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var pending: Job? = null

    data class Link(val urls: List<String>, val tabletId: String, val tabletName: String, val key: String, val deviceId: String)
    data class Offer(val code: String, val tabletId: String, val tabletName: String, val urls: List<String>)
    data class Remote(
        val id: Long, val uuid: String, val title: String, val author: String, val fileType: String, val size: Long, val audiobook: Boolean,
        val progress: Double = 0.0, val place: String = "", val coverVersion: Long = 0, val category: String = "",
        /** A printed book on a shelf at home, its pages photographed on the phone; [location]: where it is kept. */
        val physical: Boolean = false, val location: String = "", val pages: Int = 0
    )

    /** One line for the settings: when it last synced, or why it couldn't. */
    val status = mutableStateOf("")
    val busy = mutableStateOf(false)
    val paired = mutableStateOf(false)
    /** null: not tried yet; true: the last sync reached the tablet; false: it could not. */
    val reachable = mutableStateOf<Boolean?>(null)
    /** When the last sync reached the tablet (this clock), 0 if never. */
    val lastSyncAt = mutableStateOf(0L)
    /** The tablet's library as last seen, so the phone can show it away from home. */
    val remoteBooks = mutableStateOf<List<Remote>>(emptyList())

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun init(ctx: Context) {
        paired.value = link(ctx) != null
        if (status.value.isBlank()) status.value = prefs(ctx).getString("status", "").orEmpty()
        if (lastSyncAt.value == 0L) lastSyncAt.value = prefs(ctx).getLong("lastSyncAt", 0L)
        if (remoteBooks.value.isEmpty()) remoteBooks.value = parseRemote(runCatching { JSONArray(prefs(ctx).getString("remoteList", "[]")) }.getOrDefault(JSONArray()))
    }

    private fun parseRemote(a: JSONArray): List<Remote> = (0 until a.length()).map { a.getJSONObject(it) }
        .filter { !it.optBoolean("folder") && !it.optBoolean("placeholder") && it.optString("uuid").isNotBlank() }
        .map { Remote(it.getLong("id"), it.getString("uuid"), it.optString("title"), it.optString("displayAuthor", it.optString("author")), it.optString("fileType"),
            it.optLong("size"), it.optBoolean("audiobook"), it.optDouble("progress", 0.0).let { p -> if (p.isNaN()) 0.0 else p },
            it.optString("chapter").ifBlank { it.optString("placeLabel") }, it.optLong("coverVersion"), it.optString("category"),
            it.optBoolean("physical"), it.optString("locationLabel"), it.optInt("physicalPages")) }

    fun link(ctx: Context): Link? {
        val p = prefs(ctx)
        val key = p.getString("key", null) ?: return null
        return Link(p.getString("urls", "")!!.split('\n').filter { it.isNotBlank() }, p.getString("tabletId", "")!!, p.getString("tabletName", "")!!, key, p.getString("deviceId", "")!!)
    }

    /** Reads the QR code's text (or a pasted marginalia://pair link). */
    fun parse(text: String): Offer? = runCatching {
        val u = Uri.parse(text.trim())
        if (u.scheme != "marginalia" || u.authority != "pair") return null
        Offer(u.getQueryParameter("c").orEmpty(), u.getQueryParameter("t").orEmpty(), u.getQueryParameter("n").orEmpty(), u.getQueryParameters("u").filter { it.startsWith("http") })
    }.getOrNull()?.takeIf { it.code.isNotBlank() && it.urls.isNotEmpty() }

    /** A typed address (e.g. 192.168.1.20:8080) made into a URL. */
    fun addressToUrl(a: String): String {
        val t = a.trim().trimEnd('/')
        val withScheme = if (t.startsWith("http://") || t.startsWith("https://")) t else "http://$t"
        return if (Regex(":\\d+$").containsMatchIn(withScheme.substringAfter("://"))) withScheme else "$withScheme:8080"
    }

    /** Pairs with the tablet. Returns null when it worked, or the reason it didn't. */
    suspend fun pair(ctx: Context, offer: Offer): String? = withContext(Dispatchers.IO) { pairNow(ctx, offer) }

    private fun pairNow(ctx: Context, offer: Offer): String? {
        val name = listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.distinct().joinToString(" ").replaceFirstChar { it.uppercase() }
        var lastError = "The tablet did not answer."
        for (url in offer.urls) {
            try {
                val r = JSONObject(http(url, "/api/pair", "POST", JSONObject().put("code", offer.code).put("name", name).toString(), key = null, timeoutMs = 8000))
                prefs(ctx).edit()
                    .putString("urls", (listOf(url) + offer.urls).distinct().joinToString("\n"))
                    .putString("tabletId", r.optString("tabletId", offer.tabletId)).putString("tabletName", r.optString("tabletName", offer.tabletName))
                    .putString("key", r.getString("key")).putString("deviceId", r.optString("deviceId"))
                    .putLong("clockOffset", r.optLong("now", System.currentTimeMillis()) - System.currentTimeMillis())
                    .apply()
                paired.value = true
                setStatus(ctx, "Paired with ${r.optString("tabletName", "the tablet")}.")
                return null
            } catch (e: HttpError) { return e.message } catch (e: Exception) { lastError = "Could not reach the tablet at $url (${e.message ?: e.javaClass.simpleName}). Is its server on, and are both on the same Wi‑Fi?" }
        }
        return lastError
    }

    fun forget(ctx: Context) {
        prefs(ctx).edit().clear().apply()
        paired.value = false; status.value = ""
    }

    // ------------------------------------------------------------------------------- library and downloads

    suspend fun remoteLibrary(ctx: Context): List<Remote> = withContext(Dispatchers.IO) { remoteLibraryNow(ctx) }

    private fun remoteLibraryNow(ctx: Context): List<Remote> {
        val o = JSONObject(call(ctx, "/api/library"))
        val a = o.optJSONArray("documents") ?: JSONArray()
        // Kept (small fields only) for showing the library away from home.
        val keep = JSONArray()
        for (i in 0 until a.length()) a.getJSONObject(i).let { d ->
            keep.put(JSONObject().apply { listOf("id", "uuid", "title", "author", "displayAuthor", "fileType", "size", "audiobook", "progress", "chapter", "placeLabel", "coverVersion", "category", "folder", "placeholder", "physical", "locationLabel", "physicalPages").forEach { k -> if (d.has(k)) put(k, d.get(k)) } })
        }
        prefs(ctx).edit().putString("remoteList", keep.toString()).apply()
        return parseRemote(a).also { list -> remember(ctx, list); remoteBooks.value = list }
    }

    /** Remote ID by uuid, so a sync can reach a downloaded book's audiobook without listing the library. */
    private fun remember(ctx: Context, list: List<Remote>) {
        val m = remoteIds(ctx); list.forEach { m.put(it.uuid, it.id) }
        prefs(ctx).edit().putString("remoteIds", m.toString()).apply()
    }

    private fun remoteIds(ctx: Context) = runCatching { JSONObject(prefs(ctx).getString("remoteIds", "{}")!!) }.getOrDefault(JSONObject())

    /** True when the item with this uuid is also on the paired tablet (downloaded from it, or sent to it). */
    /** The book's ID on the tablet, when the phone has seen it in the tablet's library. */
    fun remoteId(ctx: Context, uuid: String): Long? = remoteIds(ctx).optLong(uuid, 0L).takeIf { uuid.isNotBlank() && it > 0 }

    // ------------------------------------------------------------------------- Read-along EPUB export

    /** What the tablet's export dialog would offer for the book (EPUB version, audio, the computer). */
    suspend fun readAlongInfo(ctx: Context, id: Long): JSONObject = withContext(Dispatchers.IO) {
        JSONObject(call(ctx, "/api/doc/$id/audiobook/export-epub"))
    }

    /** Asks Marginalia Companion, through the tablet, to build the EPUB; it asks on the computer where it goes. */
    suspend fun readAlongOnComputer(ctx: Context, id: Long, opts: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        JSONObject(callBytes(ctx, "/api/doc/$id/audiobook/export-epub/computer", "POST", opts.toString().toByteArray()))
    }

    /**
     * Builds the EPUB on the tablet (it stays in the book's folder there too) and downloads it to [out].
     * The tablet answers only when it is done, which can take many minutes when audio is converted.
     */
    suspend fun readAlongOnTablet(ctx: Context, id: Long, opts: JSONObject, out: File, progress: (String) -> Unit): JSONObject = withContext(Dispatchers.IO) {
        val l = link(ctx) ?: throw IllegalStateException("Not paired with a tablet.")
        progress("Building on the tablet… (large audiobooks take a few minutes)")
        var last: Exception? = null
        var r: JSONObject? = null
        for (url in l.urls) {
            try {
                r = LanHttp.request(url, "/api/doc/$id/audiobook/export-epub", "POST", l.key, opts.toString().toByteArray(), 8000, readTimeoutMs = 2 * 3600_000).use { res ->
                    if (res.code !in 200..299) throw HttpError(res.code, errorText(res))
                    JSONObject(res.body.readBytes().toString(Charsets.UTF_8))
                }
                good(ctx, l, url); break
            } catch (e: HttpError) { throw e } catch (e: Exception) { last = e }
        }
        val made = r ?: throw (last ?: IllegalStateException("The tablet has no address."))
        val size = made.optLong("size")
        fetchToFile(ctx, "/api/doc/$id/files?rel=${java.net.URLEncoder.encode(made.getString("name"), "UTF-8").replace("+", "%20")}&download=1", out) { done ->
            progress("Copying it to the phone: ${mb(done)} of ${mb(size)}")
        }
        made
    }

    fun knows(ctx: Context, uuid: String): Boolean = uuid.isNotBlank() && link(ctx) != null && remoteIds(ctx).has(uuid)

    private fun rememberId(ctx: Context, uuid: String, id: Long) {
        val m = remoteIds(ctx); m.put(uuid, id)
        prefs(ctx).edit().putString("remoteIds", m.toString()).apply()
    }

    /** Books here that came from the tablet: uuid → local book ID. */
    suspend fun downloaded(ctx: Context): Map<String, Long> = withContext(Dispatchers.IO) { downloadedNow(ctx) }

    private suspend fun downloadedNow(ctx: Context): Map<String, Long> {
        val dao = AppDatabase.getInstance(ctx).documentDao()
        val ids = remoteIds(ctx)
        val out = HashMap<String, Long>()
        for (u in ids.keys().asSequence().toList()) dao.getDocumentByUuid(u)?.let { out[u] = it.id }
        return out
    }

    /**
     * Downloads a book from the tablet, with its audiobook and sentence map when it has them.
     * [progress]: a line to show while it runs.
     */
    suspend fun download(ctx: Context, r: Remote, withAudio: Boolean, progress: (String) -> Unit) = withContext(Dispatchers.IO) { downloadNow(ctx, r, withAudio, progress) }

    private suspend fun downloadNow(ctx: Context, r: Remote, withAudio: Boolean, progress: (String) -> Unit) {
        val dao = AppDatabase.getInstance(ctx).documentDao()
        var doc = dao.getDocumentByUuid(r.uuid)
        if (doc == null) {
            progress("Downloading “${r.title}”…")
            val tmp = File(ctx.cacheDir, "tablet-${System.nanoTime()}.part")
            try {
                val name = fetchToFile(ctx, "/api/doc/${r.id}/file?download=1", tmp) { done -> progress("Downloading “${r.title}”… ${mb(done)} of ${mb(r.size)}") }
                val ext = when (r.fileType.uppercase()) { "PDF" -> "pdf"; "EPUB" -> "epub"; "DAISY" -> "zip"; "MD" -> "md"; "HTML" -> "html"; "TXT" -> "txt"; else -> name.substringAfterLast('.', "epub") }
                val fileName = if (name.contains('.')) name else "${r.title.ifBlank { "Book" }}.$ext"
                doc = com.example.server.LibraryImporter.import(ctx, com.example.server.LibraryOps(ctx), tmp, fileName, "BOOK")
                dao.setUuid(doc.id, r.uuid)
                doc = dao.getDocumentById(doc.id) ?: doc
            } finally { tmp.delete() }
        }
        remember(ctx, listOf(r))
        // The book's notes so far (later ones come with each sync).
        runCatching {
            progress("Notes…")
            val offset = prefs(ctx).getLong("clockOffset", 0L)
            val body = JSONObject().put("docs", JSONArray(listOf(r.uuid))).put("since", 0L).put("push", JSONObject())
            NoteSync.apply(ctx, JSONObject(call(ctx, "/api/sync/notes", "POST", body.toString())), -offset)
        }.onFailure { Log.w("TabletLink", "Notes not fetched", it) }
        if (!withAudio || !r.audiobook) return
        val ab = JSONObject(call(ctx, "/api/doc/${r.id}/audiobook"))
        val files = ab.optJSONArray("files") ?: JSONArray()
        if (Audiobooks.files(ctx, doc!!.id).size < files.length()) {
            Audiobooks.remove(ctx, doc, null)
            for (i in 0 until files.length()) {
                val f = files.getJSONObject(i)
                val tmp = Audiobooks.incoming(ctx)
                try {
                    fetchToFile(ctx, "/api/doc/${r.id}/audiobook/file/${f.getInt("index")}?download=1", tmp) { done ->
                        progress("Audiobook, file ${i + 1} of ${files.length()}: ${mb(done)} of ${mb(f.optLong("size"))}")
                    }
                    Audiobooks.add(ctx, doc, tmp, f.optString("name", "part-$i.mp3"))
                } finally { tmp.delete() }
            }
        }
        progress("Sentence map…")
        runCatching { AudiobookSync.saveMap(ctx, doc, JSONObject(call(ctx, "/api/doc/${r.id}/audiobook/sync"))) }
            .onFailure { if (it !is HttpError) Log.w("TabletLink", "No map", it) }
        // Start where the tablet is.
        val offset = prefs(ctx).getLong("clockOffset", 0L)
        Audiobooks.savePosition(ctx, doc.id, ab.optLong("positionMs"), ab.optDouble("speed", 1.0), at = ab.optLong("updatedAt") - offset)
    }

    /** The tablet's cover for [r], cached on this phone (null when it has none or can't be reached). */
    suspend fun cover(ctx: Context, r: Remote): File? = withContext(Dispatchers.IO) {
        val dir = File(ctx.cacheDir, "tablet-covers").apply { mkdirs() }
        val f = File(dir, "${r.uuid}-${r.coverVersion}.img")
        if (f.isFile && f.length() > 0) return@withContext f
        val missing = File(dir, "${r.uuid}-${r.coverVersion}.none")
        if (missing.isFile && System.currentTimeMillis() - missing.lastModified() < 24 * 3600_000L) return@withContext null
        if (link(ctx) == null || reachable.value == false) return@withContext null
        runCatching {
            val tmp = File(dir, f.name + ".part")
            fetchToFile(ctx, "/api/doc/${r.id}/cover", tmp) {}
            dir.listFiles()?.filter { it.name.startsWith(r.uuid + "-") && it.name != tmp.name }?.forEach { it.delete() }
            tmp.renameTo(f); f
        }.getOrElse { e -> if (e is HttpError && e.code == 404) missing.writeText(""); null }
    }

    /** The audiobook on the tablet (length, files, place), or null. */
    suspend fun remoteAudiobook(ctx: Context, r: Remote): JSONObject? = withContext(Dispatchers.IO) {
        runCatching { JSONObject(call(ctx, "/api/doc/${r.id}/audiobook")) }.getOrNull()
    }

    /** What Marginalia Companion on a computer is doing, as the tablet last heard it. */
    suspend fun companionStatus(ctx: Context) = withContext(Dispatchers.IO) {
        if (link(ctx) == null) return@withContext
        val o = JSONObject(call(ctx, "/api/companion/status"))
        CompanionStatus.update(ctx, o, o.optLong("age"))
    }

    /** Only the audiobook leaves this phone; the book and its notes stay. */
    suspend fun removeAudioFromPhone(ctx: Context, docId: Long) = withContext(Dispatchers.IO) {
        val doc = AppDatabase.getInstance(ctx).documentDao().getDocumentById(docId) ?: return@withContext
        Audiobooks.remove(ctx, doc, null)
    }

    /**
     * Takes a book downloaded from the tablet off this phone: its file, audiobook and rows here. The sync
     * triggers are off meanwhile, so nothing is recorded as deleted: the book and its notes stay on the
     * tablet, and come back with it when downloaded again.
     */
    suspend fun removeFromPhone(ctx: Context, docId: Long) = withContext(Dispatchers.IO) {
        val dao = AppDatabase.getInstance(ctx).documentDao()
        val doc = dao.getDocumentById(docId) ?: return@withContext
        runCatching { Audiobooks.remove(ctx, doc, null) }
        runCatching { File(doc.filePath).takeIf { it.isFile }?.delete() }
        runCatching { doc.coverUri?.let { File(it) }?.takeIf { it.isFile }?.delete() }
        val d = AppDatabase.getInstance(ctx).openHelper.writableDatabase
        d.beginTransaction()
        try {
            com.example.data.local.SyncTriggers.drop(d::execSQL)
            d.delete("highlights", "documentId = ?", arrayOf(docId))
            d.delete("documents", "id = ?", arrayOf(docId))
            com.example.data.local.SyncTriggers.create(d::execSQL)
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
        runCatching { com.example.data.local.SyncTriggers.create(d::execSQL) }
    }

    // ------------------------------------------------------------------------------- sync

    /** A sync in a moment (several calls close together make one). */
    fun syncSoon(ctx: Context, delayMs: Long = 1500) {
        val app = ctx.applicationContext
        if (link(app) == null) return
        pending?.cancel()
        pending = scope.launch { delay(delayMs); syncNow(app) }
    }

    /** Syncs the listening places of the books downloaded from the tablet. Returns the status line. */
    suspend fun syncNow(ctx: Context): String = withContext(Dispatchers.IO) { mutex.withLock {
        val app = ctx.applicationContext
        link(app) ?: return@withLock ""
        busy.value = true
        try {
            val session = JSONObject(call(app, "/api/session"))
            if (!session.optBoolean("signedIn")) { setStatus(app, "The tablet no longer knows this phone. Pair it again."); return@withLock status.value }
            val offset = session.optLong("now", System.currentTimeMillis()) - System.currentTimeMillis()
            prefs(app).edit().putLong("clockOffset", offset).apply()
            val ids = remoteIds(app)
            val dao = AppDatabase.getInstance(app).documentDao()
            var sent = 0; var taken = 0
            for (u in ids.keys().asSequence().toList()) {
                val local = dao.getDocumentByUuid(u) ?: continue
                if (Audiobooks.files(app, local.id).isEmpty()) continue
                val remote = JSONObject(runCatching { call(app, "/api/doc/${ids.getLong(u)}/audiobook") }.getOrNull() ?: continue)
                if (!remote.optBoolean("exists")) continue
                val mine = Audiobooks.json(app, local.id)
                val mineAt = mine.optLong("updatedAt")
                val theirsAt = remote.optLong("updatedAt") - offset   // on this phone's clock
                val playingHere = AudiobookPlayer.state.value.let { it.docId == local.id && it.playing }
                when {
                    mineAt > theirsAt + 1000 && mine.optLong("positionMs") != remote.optLong("positionMs") -> {
                        val r = JSONObject(call(app, "/api/doc/${ids.getLong(u)}/audiobook/position", "PUT",
                            JSONObject().put("positionMs", mine.optLong("positionMs")).put("speed", mine.optDouble("speed", 1.0)).toString()))
                        if (!r.optBoolean("tabletPlaying")) sent++
                    }
                    theirsAt > mineAt + 1000 && !playingHere && mine.optLong("positionMs") != remote.optLong("positionMs") -> {
                        Audiobooks.savePosition(app, local.id, remote.optLong("positionMs"), null, at = theirsAt)
                        AudiobookPlayer.positionFromElsewhere(local.id, remote.optLong("positionMs"))
                        taken++
                    }
                }
            }
            // Dispatches saved on this phone go to the tablet, which keeps their seven days and their notes from now on.
            val dispatched = runCatching { sendDispatches(app, offset) }.onFailure { Log.w("TabletLink", "Dispatches not sent", it) }.getOrDefault(0)
            // Pages of physical books photographed here (and books made here), to the tablet.
            val pages = runCatching { sendCaptures(app) }.onFailure { Log.w("TabletLink", "Pages not sent", it) }.getOrDefault(0 to 0)
            val notes = syncNotes(app, remoteIds(app).keys().asSequence().toList(), offset)
            val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date())
            val parts = listOfNotNull(
                if (sent > 0) "$sent place${if (sent == 1) "" else "s"} sent" else null,
                if (taken > 0) "$taken place${if (taken == 1) "" else "s"} from the tablet" else null,
                if (notes.first > 0) "${notes.first} note${if (notes.first == 1) "" else "s"} sent" else null,
                if (notes.second > 0) "${notes.second} note change${if (notes.second == 1) "" else "s"} from the tablet" else null,
                if (dispatched > 0) "$dispatched dispatch${if (dispatched == 1) "" else "es"} sent" else null,
                if (pages.first > 0) "${pages.first} page${if (pages.first == 1) "" else "s"} sent" else null,
                if (pages.second > 0) "${pages.second} to decide on the tablet (taken before)" else null
            )
            setStatus(app, "Synced at $time" + if (parts.isEmpty()) "." else parts.joinToString(", ", ": ", "."))
            reachable.value = true; lastSyncAt.value = System.currentTimeMillis(); prefs(app).edit().putLong("lastSyncAt", lastSyncAt.value).apply()
            runCatching { remoteLibraryNow(app) }.onSuccess { list ->
                runCatching { mirrorDispatches(app, list) }
                runCatching { refreshPhysical(app, list) }
            }
        } catch (e: HttpError) {
            setStatus(app, if (e.code == 401) "The tablet no longer knows this phone. Pair it again." else "Sync failed: ${e.message}")
        } catch (e: Exception) {
            reachable.value = false
            setStatus(app, "The tablet is not reachable now (its server off, or another Wi‑Fi). This phone keeps its places and sends them next time.")
        } finally { busy.value = false }
        status.value
    } }

    /**
     * Highlights and notes of the downloaded books, both ways, in one request. The phone's changes go on the
     * tablet's clock (+[offset]); the tablet's come back onto this one. Returns (sent, received).
     */
    private fun syncNotes(ctx: Context, docUuids: List<String>, offset: Long): Pair<Int, Int> {
        if (docUuids.isEmpty()) return 0 to 0
        val p = prefs(ctx)
        val pulledAt = p.getLong("notesPulledAt", 0L)   // tablet clock
        val pushedAt = p.getLong("notesPushedAt", 0L)   // this clock
        val started = System.currentTimeMillis()
        val mine = NoteSync.changes(ctx, docUuids, pushedAt)
        val push = shifted(mine, offset)
        val body = JSONObject().put("docs", JSONArray(docUuids)).put("since", pulledAt).put("push", push)
        val theirs = JSONObject(call(ctx, "/api/sync/notes", "POST", body.toString()))
        val r = NoteSync.apply(ctx, theirs, -offset)
        p.edit().putLong("notesPulledAt", theirs.optLong("now", pulledAt)).putLong("notesPushedAt", started).apply()
        return (push.getJSONArray("highlights").length() + push.getJSONArray("deleted").length()) to r.total
    }

    // ------------------------------------------------------------------------------- dispatches from the phone

    /** Sends the dispatches saved on this phone that the tablet does not have yet. Returns how many went. */
    private suspend fun sendDispatches(ctx: Context, offset: Long): Int {
        val dao = AppDatabase.getInstance(ctx).documentDao()
        val ids = remoteIds(ctx)
        var sent = 0
        for (d in dao.getAllDocumentsSnapshot()) {
            if (!Dispatches.isDispatch(d) || d.uuid.isBlank() || ids.has(d.uuid)) continue
            val f = File(d.filePath)
            if (!f.isFile || f.length() > 60L * 1024 * 1024) continue
            val path = "/api/upload?name=" + java.net.URLEncoder.encode(f.name, "UTF-8") + "&category=DISPATCH&uuid=" +
                java.net.URLEncoder.encode(d.uuid, "UTF-8") + "&added=" + (d.dateAdded + offset)
            val r = JSONObject(callBytes(ctx, path, "POST", f.readBytes()))
            rememberId(ctx, d.uuid, r.getLong("id"))
            sent++
        }
        return sent
    }

    /**
     * The tablet owns a dispatch's seven days: when it is gone there, it goes here too (its notes are on the
     * tablet); when it was kept there (moved to Articles), it is kept here too.
     */
    private suspend fun mirrorDispatches(ctx: Context, list: List<Remote>) {
        if (list.isEmpty()) return
        val byUuid = list.associateBy { it.uuid }
        val dao = AppDatabase.getInstance(ctx).documentDao()
        for (d in dao.getAllDocumentsSnapshot()) {
            if (!Dispatches.isDispatch(d) || !knows(ctx, d.uuid)) continue
            val r = byUuid[d.uuid]
            when {
                r == null -> { if (System.currentTimeMillis() >= Dispatches.expiresAt(d)) removeFromPhone(ctx, d.id) }
                r.category.equals("ARTICLE", true) -> Dispatches.keep(ctx, d)
            }
        }
    }

    // ------------------------------------------------------------------------------- physical books

    /** Makes the physical books made on this phone, then sends the photographed pages. Returns (sent, waiting for a decision). */
    private suspend fun sendCaptures(ctx: Context): Pair<Int, Int> {
        for (b in PageCapture.newBooks(ctx)) {
            val body = JSONObject().put("uuid", b.uuid).put("title", b.title).put("author", b.author)
                .put("location", JSONObject().put("room", b.room).put("shelf", b.shelf).put("note", b.note))
            val r = JSONObject(call(ctx, "/api/physical", "POST", body.toString()))
            rememberId(ctx, b.uuid, r.getLong("id"))
            PageCapture.newBookMade(ctx, b.uuid)
        }
        var sent = 0; var pending = 0
        for (q in PageCapture.queued(ctx)) {
            val ids = remoteIds(ctx)
            if (!ids.has(q.bookUuid)) { runCatching { remoteLibraryNow(ctx) } }
            val rid = remoteIds(ctx).optLong(q.bookUuid, 0L).takeIf { it > 0 } ?: continue
            val o = JSONObject(java.io.File(q.dir, "capture.json").readText())
            val body = JSONObject().put("photo", android.util.Base64.encodeToString(PageCapture.photo(q).readBytes(), android.util.Base64.NO_WRAP))
                .put("printed", q.printed).put("words", o.optJSONArray("words") ?: JSONArray()).put("w", o.optInt("w")).put("h", o.optInt("h"))
                .put("capturedAt", q.capturedAt).put("captureId", q.id).put("mode", q.mode)
            val r = JSONObject(callBytes(ctx, "/api/doc/$rid/physical/pages", "POST", body.toString().toByteArray()))
            if (r.optString("result") == "pending") pending++ else sent++
            r.optJSONObject("book")?.optJSONArray("pages")?.let { PageCapture.saveKnownPages(ctx, q.bookUuid, it) }
            PageCapture.remove(ctx, q)
        }
        return sent to pending
    }

    /** The pages of the tablet's physical books, with small photos, so a page taken again is spotted here even away from home. */
    private fun refreshPhysical(ctx: Context, list: List<Remote>) {
        var fetched = 0
        for (r in list.filter { it.physical }) {
            val o = runCatching { JSONObject(call(ctx, "/api/doc/${r.id}/physical")) }.getOrNull() ?: continue
            val pages = o.optJSONArray("pages") ?: JSONArray()
            PageCapture.saveKnownPages(ctx, r.uuid, pages)
            for (i in 0 until pages.length()) {
                if (fetched >= 300) return
                val pid = pages.optJSONObject(i)?.optString("id").orEmpty()
                if (pid.isBlank()) continue
                if (PageCapture.cachedThumb(ctx, r.uuid, pid) != null) continue
                val f = PageCapture.thumbFile(ctx, r.uuid, pid)
                val tmp = File(f.parentFile, f.name + ".part")
                runCatching { fetchToFile(ctx, "/api/doc/${r.id}/physical/pages/$pid/photo?w=480", tmp) {}; tmp.renameTo(f); fetched++ }.onFailure { tmp.delete() }
            }
        }
    }

    /** Asks the tablet to make a physical book now (when it is reachable); null when it is not. */
    suspend fun createPhysicalNow(ctx: Context, b: PageCapture.NewBook): Remote? = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("uuid", b.uuid).put("title", b.title).put("author", b.author)
                .put("location", JSONObject().put("room", b.room).put("shelf", b.shelf).put("note", b.note))
            val r = JSONObject(call(ctx, "/api/physical", "POST", body.toString()))
            rememberId(ctx, b.uuid, r.getLong("id"))
            PageCapture.newBookMade(ctx, b.uuid)
            remoteLibraryNow(ctx).firstOrNull { it.uuid == b.uuid }
        }.getOrNull()
    }

    private fun shifted(c: JSONObject, by: Long): JSONObject {
        val h = c.optJSONArray("highlights") ?: JSONArray(); val d = c.optJSONArray("deleted") ?: JSONArray()
        for (i in 0 until h.length()) h.getJSONObject(i).let { o ->
            o.put("updatedAt", o.optLong("updatedAt") + by)
            if (o.has("createdTimestamp")) o.put("createdTimestamp", o.optLong("createdTimestamp") + by)
        }
        for (i in 0 until d.length()) d.getJSONObject(i).let { o -> o.put("deletedAt", o.optLong("deletedAt") + by) }
        return c
    }

    private fun setStatus(ctx: Context, s: String) { status.value = s; prefs(ctx).edit().putString("status", s).apply() }

    // ------------------------------------------------------------------------------- HTTP

    class HttpError(val code: Int, message: String) : Exception(message)

    /** A request to the paired tablet, trying its addresses in turn. */
    private fun call(ctx: Context, path: String, method: String = "GET", body: String? = null): String {
        val l = link(ctx) ?: throw IllegalStateException("Not paired with a tablet.")
        var last: Exception? = null
        for (url in l.urls) {
            try { return http(url, path, method, body, l.key).also { good(ctx, l, url) } }
            catch (e: HttpError) { throw e } catch (e: Exception) { last = e }
        }
        throw last ?: IllegalStateException("The tablet has no address.")
    }

    /** A request with a large body (a file, a photo), trying the tablet's addresses in turn. */
    private fun callBytes(ctx: Context, path: String, method: String, body: ByteArray, connectTimeoutMs: Int = 8000): String {
        val l = link(ctx) ?: throw IllegalStateException("Not paired with a tablet.")
        var last: Exception? = null
        for (url in l.urls) {
            try {
                return LanHttp.request(url, path, method, l.key, body, connectTimeoutMs).use { r ->
                    if (r.code !in 200..299) throw HttpError(r.code, errorText(r))
                    r.body.readBytes().toString(Charsets.UTF_8)
                }.also { good(ctx, l, url) }
            } catch (e: HttpError) { throw e } catch (e: Exception) { last = e }
        }
        throw last ?: IllegalStateException("The tablet has no address.")
    }

    /** Streams a download to [out]; returns the file name the tablet gave. */
    private fun fetchToFile(ctx: Context, path: String, out: File, progress: (Long) -> Unit): String {
        val l = link(ctx) ?: throw IllegalStateException("Not paired with a tablet.")
        var last: Exception? = null
        for (url in l.urls) {
            try {
                LanHttp.request(url, path, "GET", l.key, null, 15000).use { r ->
                    if (r.code !in 200..299) throw HttpError(r.code, errorText(r))
                    val name = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)").find(r.header("content-disposition"))?.groupValues?.get(1)
                        ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }.orEmpty()
                    var done = 0L; var shown = 0L
                    out.outputStream().use { o ->
                        val buf = ByteArray(256 * 1024)
                        while (true) { val n = r.body.read(buf); if (n < 0) break; o.write(buf, 0, n); done += n
                            if (done - shown > 2_000_000) { shown = done; progress(done) } }
                    }
                    val expected = r.header("content-length").toLongOrNull()
                    if (expected != null && done != expected) throw java.io.IOException("The download stopped after ${mb(done)} of ${mb(expected)}.")
                    good(ctx, l, url)
                    return name
                }
            } catch (e: HttpError) { throw e } catch (e: Exception) { last = e }
        }
        throw last ?: IllegalStateException("The tablet has no address.")
    }

    /** The address that answered goes first next time. */
    private fun good(ctx: Context, l: Link, url: String) {
        if (l.urls.firstOrNull() != url) prefs(ctx).edit().putString("urls", (listOf(url) + l.urls).distinct().joinToString("\n")).apply()
    }

    private fun http(base: String, path: String, method: String, body: String?, key: String?, timeoutMs: Int = 5000): String =
        LanHttp.request(base, path, method, key, body?.toByteArray(), timeoutMs).use { r ->
            if (r.code !in 200..299) throw HttpError(r.code, errorText(r))
            r.body.readBytes().toString(Charsets.UTF_8)
        }

    private fun errorText(r: LanHttp.Response): String {
        val t = runCatching { r.body.readBytes().toString(Charsets.UTF_8) }.getOrDefault("")
        return runCatching { JSONObject(t).optString("error") }.getOrNull()?.takeIf { it.isNotBlank() } ?: "The tablet answered ${r.code}."
    }

    private fun mb(b: Long) = if (b <= 0) "?" else "%.1f MB".format(b / 1_000_000.0)
}
