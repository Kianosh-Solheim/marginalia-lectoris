package com.example.server

import android.content.Context
import android.os.Build
import android.util.Log
import com.example.data.local.AppDatabase
import com.example.data.local.DocumentEntity
import com.example.data.local.HighlightEntity
import com.example.reader.BibField
import com.example.reader.BibRecord
import com.example.reader.BibStore
import com.example.reader.ChapterExporter
import com.example.reader.CitationStyle
import com.example.reader.Citations
import com.example.reader.EditedVolumes
import com.example.reader.FolderBooks
import com.example.reader.Knowledge
import com.example.reader.KnowledgeLinks
import com.example.reader.MarkdownExporter
import com.example.reader.PdfChapterHelper
import com.example.reader.PdfDocumentRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The web server's routes: the page itself (from assets/web), sign-in with the PIN, and a JSON API
 * for the library, notes, bibliography, exports, uploads and reading. Every change goes through
 * [LibraryOps], which does exactly what the app does for the same change.
 */
class LibraryApi(private val context: Context, private val pinMatches: (String) -> Boolean) {
    private val notePagesLock = Any()
    private fun notePagesFile() = java.io.File(context.filesDir, "note_pages.json")

    private val ops = LibraryOps(context)
    private val db = AppDatabase.getInstance(context)
    private val settingsApi = SettingsApi(context)
    private val backupApi = BackupApi(context)
    private val zoteroApi = ZoteroApi(context)
    private val writingApi = WritingApi(context)
    private val failures = ConcurrentHashMap<String, Pair<Int, Long>>()
    private val seen = ConcurrentHashMap<String, Long>()
    private val renderers = LinkedHashMap<Long, PdfDocumentRenderer>()

    init {
        BibStore.init(context)
        EditedVolumes.init(context)
        FolderBooks.init(context)
    }

    fun close() {
        synchronized(renderers) { renderers.values.forEach { runCatching { it.close() } }; renderers.clear() }
    }

    fun activeBrowsers(): Int {
        val cutoff = System.currentTimeMillis() - 120_000
        return seen.values.count { it > cutoff }
    }

    // ------------------------------------------------------------------------------- routing

    fun handle(req: HttpRequest): HttpResponse {
        val p = req.path
        // Where Google sends the browser after “Sign in with Google” (http://127.0.0.1:<port>/?code=…&state=…). Needs no
        // PIN: it only acts on a sign-in that a signed-in page started (the state is a secret only that page was given).
        if (p == "/" && req.method == "GET" && req.query["state"]?.let { com.example.reader.GoogleCalendar.isPending(it) } == true) {
            val html = runBlocking(Dispatchers.IO) { com.example.reader.GoogleCalendar.callbackPage(context, req.query) }
            return HttpResponse.text(200, html, "text/html; charset=utf-8").header("Cache-Control", "no-store")
        }
        if (!p.startsWith("/api/")) return static(p)

        if (p == "/api/login" && req.method == "POST") return login(req)
        if (p == "/api/pair" && req.method == "POST") return pair(req)
        if (p == "/api/session") {
            // "now" lets a paired phone measure how far its clock is from the tablet's (for "newest change wins").
            return HttpResponse.json(JSONObject().put("signedIn", authed(req)).put("device", deviceName())
                .put("tabletId", PairedDevices.tabletId(context)).put("now", System.currentTimeMillis()).toString())
        }
        // The tablet's own presenter screen (a WebView on 127.0.0.1) signs in with a token only the app knows.
        if (p == "/api/local-login" && (req.remote.startsWith("127.") || req.remote == "::1" || req.remote.endsWith(":127.0.0.1")) &&
            WebServer.localToken.isNotBlank() && req.query["t"] == WebServer.localToken) {
            val token = Sessions.create(context)
            val next = req.query["next"].orEmpty().takeIf { it.startsWith("#/") } ?: "#/"
            return HttpResponse.text(302, "").header("Location", "/$next")
                .header("Set-Cookie", "$COOKIE=$token; Path=/; Max-Age=${30 * 24 * 3600}; HttpOnly; SameSite=Strict")
        }
        if (!authed(req)) return HttpResponse.error(401, "Sign in with the PIN shown on the tablet.")
        if (req.method != "GET" && req.method != "HEAD" && req.header("x-marginalia") != "1") {
            return HttpResponse.error(403, "Missing request header.")
        }
        WebServer.lastActivity = System.currentTimeMillis()
        seen[req.remote] = System.currentTimeMillis()

        val seg = p.removePrefix("/api/").trimEnd('/').split('/')
        return runBlocking(Dispatchers.IO) {
            try {
                route(req, seg)
            } catch (e: NoSuchElementException) {
                HttpResponse.error(404, e.message ?: "Not found")
            } catch (e: IllegalArgumentException) {
                HttpResponse.error(400, e.message ?: "Bad request")
            } catch (e: Throwable) {
                Log.e("LibraryApi", "Failed: ${req.method} ${req.path}", e)
                HttpResponse.error(500, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private suspend fun route(req: HttpRequest, s: List<String>): HttpResponse {
        val m = req.method
        when {
            s == listOf("logout") && m == "POST" -> {
                Sessions.remove(context, req.cookie(COOKIE))
                return HttpResponse.json("{}").header("Set-Cookie", "$COOKIE=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict")
            }
            s == listOf("library") && m == "GET" -> return HttpResponse.json(library().toString())
            // Marginalia Companion on a computer says what it is doing; shown on the tablet, a phone and the web view.
            s == listOf("companion", "status") && (m == "PUT" || m == "POST") -> {
                com.example.reader.CompanionStatus.update(context, JSONObject(req.bodyText(1024 * 1024)))
                return HttpResponse.json(JSONObject().put("ok", true).toString())
            }
            s == listOf("companion", "status") && m == "GET" -> return HttpResponse.json(com.example.reader.CompanionStatus.json().toString())
            // Work asked of the companion (a read-along EPUB to build), each handed out once.
            s == listOf("companion", "requests") && m == "GET" -> return HttpResponse.json(JSONObject().put("requests", com.example.reader.CompanionRequests.take()).toString())
            // A paired phone's notes: its changes (already on this tablet's clock) in, this tablet's changes since its last sync out.
            s == listOf("sync", "notes") && m == "POST" -> {
                val b = JSONObject(req.bodyText(32 * 1024 * 1024))
                val docs = b.optJSONArray("docs")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
                val r = withContext(Dispatchers.IO) { com.example.reader.NoteSync.apply(context, b.optJSONObject("push") ?: JSONObject(), 0L) }
                val out = withContext(Dispatchers.IO) { com.example.reader.NoteSync.changes(context, docs, b.optLong("since")) }
                return HttpResponse.json(out.put("applied", r.total).toString())
            }
            s.firstOrNull() == "knowledge" -> return knowledgeRoute(req, s.drop(1))
            s.firstOrNull() == "dictation" -> return dictationRoute(req, s.drop(1))
            s.firstOrNull() == "voice" -> return voiceRoute(req, s.drop(1))
            s.firstOrNull() == "lexicon" -> return lexiconRoute(req, s.drop(1))
            s.firstOrNull() == "screen" -> return screenRoute(req, s.drop(1))
            s.firstOrNull() == "relay" -> {
                val ok = { o: JSONObject -> HttpResponse.json(o.toString()).header("Cache-Control", "no-store") }
                val b = if (m == "POST") runCatching { JSONObject(req.bodyText()) }.getOrDefault(JSONObject()) else JSONObject()
                return when (s.getOrNull(1)) {
                    null -> {
                        val client = req.query["client"].orEmpty()
                        require(client.isNotBlank()) { "No client." }
                        val seen = req.query["seen"].orEmpty().split(',').filter { it.isNotBlank() }.toSet()
                        ok(NoteRelay.poll(client, seen, req.query["wait"]?.toLongOrNull() ?: 0L))
                    }
                    "claim" -> { NoteRelay.claim(b.optString("client").ifBlank { throw IllegalArgumentException("No client.") }); ok(JSONObject().put("active", true)) }
                    "release" -> { NoteRelay.release(b.optString("client")); ok(JSONObject().put("active", false)) }
                    "done" -> { NoteRelay.done(b.optLong("id")); ok(JSONObject().put("ok", true)) }
                    "continue" -> { NoteRelay.requestContinue(b.optLong("id")); ok(JSONObject().put("ok", true)) }
                    else -> throw NoSuchElementException("No such relay route.")
                }
            }
            s == listOf("style-check") && m == "POST" -> return styleCheck(req)
            s == listOf("rephrase") && m == "POST" -> return rephrase(req)
            s == listOf("highlights") && m == "GET" -> return HttpResponse.json(allHighlights().toString())
            s == listOf("tags") && m == "GET" -> {
                val t = com.example.ui.TagIndex.load(context)
                return HttpResponse.json(JSONObject().put("documents", JSONArray(t.documents)).put("notes", JSONArray(t.notes)).toString())
            }
            s == listOf("upload") && m == "POST" -> return upload(req)
            // A physical book (a printed book on a shelf): made here, or on a paired phone (with its own ID).
            s == listOf("physical") && m == "POST" -> {
                val b = JSONObject(req.bodyText())
                val doc = com.example.reader.PhysicalBooks.create(context, b.optString("title"), b.optString("author"),
                    com.example.reader.PhysicalBooks.Location.of(b.optJSONObject("location") ?: b), b.optString("uuid"))
                return HttpResponse.json(docJson(db.documentDao().getDocumentById(doc.id) ?: doc, 0).toString(), 201)
            }
            s.firstOrNull() == "zotero" -> return zoteroApi.route(req, s.drop(1))
            s.firstOrNull() == "gcal" -> return gcalRoute(req, s.drop(1))
            s.firstOrNull() == "writing" -> return writingApi.route(req, s.drop(1))
            // Handwriting kept with notes (NoteInk): ?key=h12 for one note, no key for the index used by search.
            s == listOf("note-ink") && m == "GET" -> {
                val key = req.query["key"].orEmpty()
                val out = if (key.isBlank()) com.example.reader.NoteInk.index(context)
                    else com.example.reader.NoteInk.read(context, key) ?: JSONObject().put("key", key).put("lines", JSONArray())
                return HttpResponse.json(out.toString()).header("Cache-Control", "no-store")
            }
            s == listOf("note-ink") && (m == "PUT" || m == "POST") -> {
                val key = req.query["key"].orEmpty()
                require(com.example.reader.NoteInk.validKey(key)) { "Bad key" }
                val lines = JSONObject(req.bodyText(16 * 1024 * 1024)).optJSONArray("lines") ?: JSONArray()
                if (m == "PUT") com.example.reader.NoteInk.write(context, key, lines) else com.example.reader.NoteInk.append(context, key, lines)
                return HttpResponse.json(JSONObject().put("ok", true).toString())
            }
            // Handwriting from the web view (a pen or touch screen there) read on the tablet, Norwegian and English.
            s == listOf("ink", "recognize") && m == "POST" -> {
                val b = JSONObject(req.bodyText(8 * 1024 * 1024))
                val arr = b.getJSONArray("strokes")
                val strokes = (0 until arr.length()).map { i -> val a = arr.getJSONArray(i); FloatArray(a.length()) { a.getDouble(it).toFloat() } }
                val r = com.example.reader.InkRecognizer.recognize(context, strokes, b.optDouble("w", 800.0).toFloat(), b.optDouble("h", 200.0).toFloat(), b.optString("before"))
                return HttpResponse.json(JSONObject().put("text", r.text).put("lang", r.lang).put("altText", r.altText).put("altLang", r.altLang).toString())
            }
            s == listOf("ink", "lang") && m == "PUT" -> {
                com.example.reader.InkRecognizer.setPreferred(context, JSONObject(req.bodyText()).optString("lang"))
                return HttpResponse.json(JSONObject().put("ok", true).toString())
            }
            // The arrangement of the overview pages in the notes view (headings and the order of the notes), by page key.
            s == listOf("note-pages") && m == "GET" -> return HttpResponse.json(notePagesFile().let { if (it.isFile) it.readText() else "{}" })
            s == listOf("note-pages") && m == "PUT" -> {
                val b = JSONObject(req.bodyText()); val key = b.optString("key")
                if (key.isBlank()) return HttpResponse.error(400, "key")
                synchronized(notePagesLock) {
                    val f = notePagesFile()
                    val all = try { if (f.isFile) JSONObject(f.readText()) else JSONObject() } catch (_: Exception) { JSONObject() }
                    if (b.isNull("page")) all.remove(key) else all.put(key, b.getJSONObject("page"))
                    val tmp = java.io.File(f.parentFile, f.name + ".tmp"); tmp.writeText(all.toString()); tmp.renameTo(f)
                }
                return HttpResponse.json("{\"ok\":true}")
            }
            // Courses: programmes, semesters, courses, teachers, sessions and their readings (one document, kept whole).
            s == listOf("courses") && m == "GET" -> return HttpResponse.json(com.example.reader.Courses.read(context)).header("Cache-Control", "no-store")
            s == listOf("courses") && m == "PUT" -> {
                val b = JSONObject(req.bodyText())
                return HttpResponse.json(com.example.reader.Courses.write(context, b.getJSONObject("data"), b.optLong("version", -1)).toString())
            }
            // A syllabus PDF → its text (for the outline dialog; nothing leaves the tablet).
            s == listOf("courses", "pdf-text") && m == "POST" -> {
                val bytes = req.body.readBytes(); require(bytes.size in 1..40 * 1024 * 1024) { "The file is empty or too large (40 MB at most)." }
                val text = kotlinx.coroutines.withContext(Dispatchers.IO) { com.example.reader.Courses.pdfText(context, bytes) }
                return HttpResponse.json(JSONObject().put("text", text).toString()).header("Cache-Control", "no-store")
            }
            // A session's own page: slide notes, ink, recordings (kept in the session's folder).
            s.size >= 4 && s[0] == "courses" && s[1] == "session" -> return sessionRoute(req, s[2], s[3], s.drop(4))
            s.size == 2 && s[0] == "courses" && m == "POST" -> {
                val b = runCatching { JSONObject(req.bodyText()) }.getOrDefault(JSONObject())
                val out = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    when (s[1]) {
                        "fetch-page" -> com.example.reader.Courses.fetchCourse(context, b.optString("url").trim())
                        "fetch-person" -> com.example.reader.Courses.fetchPerson(context, b.optString("url").trim())
                        "parse-outline" -> com.example.reader.Courses.parseOutline(context, b.optString("text"), b.optString("year"))
                        "tp-semesters" -> com.example.reader.Courses.tpSemesters(b.optString("url").trim())
                        "tp-fetch" -> com.example.reader.Courses.tpFetch(b.optString("url").trim(), b.optString("sem").trim())
                        else -> throw NoSuchElementException("No such action")
                    }
                }
                return HttpResponse.json(out.toString()).header("Cache-Control", "no-store")
            }
            s.size == 2 && s[0] == "course-photo" && m == "GET" -> return HttpResponse.FileBody(com.example.reader.Courses.photo(context, s[1]), if (s[1].endsWith(".png")) "image/png" else "image/jpeg").header("Cache-Control", "max-age=31536000, immutable")
            s == listOf("course-photo") && m == "POST" -> return HttpResponse.json(JSONObject().put("name", com.example.reader.Courses.savePhoto(context, req.body.readBytes().also { require(it.size <= 6 * 1024 * 1024) { "The picture is too large" } }, req.header("content-type"))).toString())
            s == listOf("search") && m == "GET" -> return searchAll(req)
            s == listOf("ai-status") && m == "GET" -> return HttpResponse.json(com.example.reader.AiSearch.statusJson(context).toString())
            s == listOf("ai-index") && m == "POST" -> {
                val b = JSONObject(req.bodyText()); val src = b.optString("src")
                when (b.optString("action")) {
                    "start" -> com.example.reader.AiSearch.start(context, src)
                    "stop" -> com.example.reader.AiSearch.stop()
                    "delete" -> com.example.reader.AiSearch.delete(context, src, b.optBoolean("model"))
                    "download" -> com.example.reader.AiSearch.downloadModel(context)
                }
                return HttpResponse.json(com.example.reader.AiSearch.statusJson(context).toString())
            }
            s == listOf("ai-search") && m == "GET" -> return aiSearch(req)
            s == listOf("search-saved") && m == "GET" -> return HttpResponse.json(com.example.reader.SearchIndex.savedSearches(context).toString())
            s == listOf("search-saved") && m == "POST" -> {
                val b = JSONObject(req.bodyText())
                return HttpResponse.json(com.example.reader.SearchIndex.updateSaved(context, b.optString("action"), b.optJSONObject("entry")).toString())
            }
            s == listOf("search-synonyms") && m == "GET" -> return HttpResponse.json(JSONArray().apply { com.example.reader.SearchIndex.synonyms(context).forEach { put(JSONArray(it)) } }.toString())
            s == listOf("search-synonyms") && m == "PUT" -> {
                val a = JSONArray(req.bodyText())
                com.example.reader.SearchIndex.setSynonyms(context, (0 until a.length()).map { i -> a.getJSONArray(i).let { g -> (0 until g.length()).map { g.getString(it) } } })
                return HttpResponse.json(JSONArray().apply { com.example.reader.SearchIndex.synonyms(context).forEach { put(JSONArray(it)) } }.toString())
            }
            s == listOf("search-status") && m == "GET" -> {
                com.example.reader.SearchIndex.kick(context)
                return HttpResponse.json(JSONObject().put("indexing", progressJson()).toString())
            }
            s.firstOrNull() == "bulk" && s.size >= 2 -> return bulk(req, s[1])
            s.firstOrNull() == "presentations" -> return presentationsRoute(req, s.drop(1))
            s.firstOrNull() == "live" -> return liveRoute(req, s.drop(1))
            s.firstOrNull() == "backup" -> return backupApi.route(req, s.drop(1))
            // The bin (Readmark/_to_delete): deleted and replaced files, to open, put back or delete for good
            s == listOf("trash") && m == "GET" -> return HttpResponse.json(withContext(Dispatchers.IO) { com.example.reader.TrashBin.list(context) }.toString()).header("Cache-Control", "no-store")
            s == listOf("trash", "file") && m == "GET" -> {
                val f = withContext(Dispatchers.IO) { com.example.reader.TrashBin.resolve(context, req.query["rel"].orEmpty()) }
                require(f.isFile) { "A folder cannot be opened here: put it back to see what is in it." }
                val type = when (f.extension.lowercase(Locale.ROOT)) { "mp3" -> "audio/mpeg"; "m4a", "m4b", "aac" -> "audio/mp4"; "ogg", "oga", "opus" -> "audio/ogg"; "flac" -> "audio/flac"; "wav" -> "audio/wav"; "mp4" -> "video/mp4"; "webm" -> "video/webm"; else -> MiniHttpServer.mimeFor(f.name) }
                return HttpResponse.FileBody(f, type, if (req.query["download"] == "1") f.name else null)
            }
            s == listOf("trash", "restore") && m == "POST" -> {
                val rel = JSONObject(req.bodyText()).optString("rel")
                val to = withContext(Dispatchers.IO) { com.example.reader.TrashBin.restore(context, rel) }
                return HttpResponse.json(JSONObject().put("to", to.absolutePath).put("name", to.name).toString())
            }
            s == listOf("trash") && m == "DELETE" -> {
                val rel = req.query["rel"].orEmpty()
                return if (rel.isNotEmpty()) { withContext(Dispatchers.IO) { com.example.reader.TrashBin.erase(context, rel) }; HttpResponse.json("{}") }
                else { require(req.query["all"] == "1") { "Say which file, or all=1 to empty the bin" }; HttpResponse.json(JSONObject().put("deleted", withContext(Dispatchers.IO) { com.example.reader.TrashBin.empty(context) }).toString()) }
            }
            s == listOf("diagnostics", "exits") && m == "GET" -> return HttpResponse.json(com.example.CrashLog.exitsJson(context).toString()).header("Cache-Control", "no-store")
            s == listOf("settings") && m == "GET" -> return HttpResponse.json(settingsApi.get().toString()).header("Cache-Control", "no-store")
            s == listOf("settings") && (m == "PUT" || m == "PATCH") -> return HttpResponse.json(settingsApi.put(JSONObject(req.bodyText())).toString())
            s == listOf("settings", "ai-key") && m == "POST" -> return HttpResponse.json(settingsApi.setKey(JSONObject(req.bodyText())).toString())
            s == listOf("settings", "check-folders") && m == "POST" -> return HttpResponse.json(settingsApi.checkFolders().toString())
            s == listOf("reader-settings") && m == "GET" -> return HttpResponse.json(readerSettingsJson().toString()).header("Cache-Control", "no-store")
            s == listOf("reader-settings") && (m == "PUT" || m == "PATCH") -> {
                saveReaderSettings(JSONObject(req.bodyText()))
                return HttpResponse.json(readerSettingsJson().toString())
            }
            s == listOf("citation-style") && m == "POST" -> {
                val st = runCatching { CitationStyle.valueOf(JSONObject(req.bodyText()).optString("style")) }
                    .getOrElse { throw IllegalArgumentException("Unknown citation style.") }
                Citations.setDefaultStyle(context, st)
                return HttpResponse.json(JSONObject().put("defaultStyle", st.name).toString())
            }
            s == listOf("folders") && m == "POST" -> {
                val b = JSONObject(req.bodyText())
                val title = b.optString("title").trim()
                require(title.isNotBlank()) { "Give the book a title." }
                val f = FolderBooks.create(context, title, b.optString("editors"), if (b.optString("category").equals("ARTICLE", true)) "ARTICLE" else "BOOK")
                if (b.optString("tags").isNotBlank() || b.optString("summary").isNotBlank()) {
                    FolderBooks.updateInfo(context, f.id, title, b.optString("editors"), b.optString("tags"), b.optString("summary"))
                }
                val ids = b.optJSONArray("parts")?.let { a -> (0 until a.length()).map { a.getLong(it) } }.orEmpty()
                if (ids.isNotEmpty()) FolderBooks.addParts(context, f.id, ids)
                return HttpResponse.json(docJson(db.documentDao().getDocumentById(f.id) ?: f, 0).toString(), 201)
            }
            s.size >= 2 && s[0] == "highlight" -> {
                val h = db.highlightDao().getHighlightById(s[1].toLong()) ?: throw NoSuchElementException("No such note.")
                return when (m) {
                    "PATCH" -> {
                        val b = JSONObject(req.bodyText())
                        val updated = h.copy(
                            title = b.optString("title", h.title).trim().ifBlank { h.title },
                            userNotes = b.optString("userNotes", h.userNotes),
                            tags = if (b.has("tags")) com.example.reader.NoteSuggestionEngine.joinTagsList(
                                com.example.reader.NoteSuggestionEngine.parseTagsList(b.optString("tags"))) else h.tags,
                            colorHex = b.optString("colorHex", h.colorHex).ifBlank { h.colorHex },
                            highlightedText = b.optString("highlightedText", h.highlightedText).ifBlank { h.highlightedText },
                            // Its place in the EPUB, when the file was replaced by a new version of itself.
                            epubCfi = if (b.has("epubCfi")) b.optString("epubCfi").trim() else h.epubCfi,
                            // The printed page typed in by hand; the pages in the file ("|PDF:4–5") stay as they are.
                            // "auto": found in the file, so a page typed in by hand earlier is kept.
                            printedPageLabel = if (b.has("printedPageLabel") && !(b.optBoolean("auto") && com.example.reader.PageNumbering.isManual(context, h.id))) {
                                val typed = b.optString("printedPageLabel").trim().replace(Regex("\\s*[-–—]+\\s*"), "–")
                                val pdf = h.printedPageLabel.substringAfter("|PDF:", "")
                                if (pdf.isNotBlank()) "$typed|PDF:$pdf" else typed
                            } else h.printedPageLabel
                        )
                        if (b.has("printedPageLabel") && !b.optBoolean("auto") && updated.printedPageLabel != h.printedPageLabel) com.example.reader.PageNumbering.setManual(context, h.id, true)
                        ops.updateHighlight(updated)
                        HttpResponse.json(hlJson(updated).toString())
                    }
                    "DELETE" -> { ops.deleteHighlight(h); HttpResponse.json("{}") }
                    else -> HttpResponse.json(hlJson(h).toString())
                }
            }
            s.size >= 2 && s[0] == "doc" -> {
                val id = s[1].toLong()
                val r = docRoute(req, id, s.drop(2))
                // A book kept in step with Zotero: its changed details are sent there.
                if (m != "GET" && s.getOrNull(2) != "attach-file") com.example.reader.ZoteroPlaceholders.pushSoon(context, id)
                return r
            }
        }
        throw NoSuchElementException("Unknown address.")
    }

    private suspend fun docRoute(req: HttpRequest, id: Long, rest: List<String>): HttpResponse {
        val doc = com.example.reader.ItemFiles.repairType(context, db.documentDao().getDocumentById(id) ?: throw NoSuchElementException("This book is no longer in the library."))
        val m = req.method
        val what = rest.firstOrNull().orEmpty()
        return when {
            what == "" && m == "GET" -> {
                val o = detail(doc)
                // Starts the browser-friendly copy of a large PDF; the reader uses it once it is ready.
                if (isPdf(doc)) o.put("webCopy", PdfWebCopy.copyFor(context, doc.id, File(doc.filePath)) != null)
                HttpResponse.json(o.toString())
            }
            what == "" && m == "PATCH" && FolderBooks.isFolder(doc) -> {
                val b = JSONObject(req.bodyText())
                if (b.has("category")) ops.changeCategory(doc, b.optString("category"))
                FolderBooks.updateInfo(context, doc.id, b.optString("title", doc.title), b.optString("author", EditedVolumes.editors(doc)),
                    b.optString("tags", doc.tags), b.optString("summary", doc.summary))
                HttpResponse.json(detail(db.documentDao().getDocumentById(doc.id) ?: doc).toString())
            }
            what == "parts" && m == "POST" -> {
                require(FolderBooks.isFolder(doc)) { "This is not a folder book." }
                val a = JSONObject(req.bodyText()).optJSONArray("ids") ?: org.json.JSONArray()
                FolderBooks.addParts(context, doc.id, (0 until a.length()).map { a.getLong(it) })
                HttpResponse.json(detail(db.documentDao().getDocumentById(doc.id) ?: doc).toString())
            }
            what == "parts" && rest.size >= 2 -> {
                require(FolderBooks.isFolder(doc)) { "This is not a folder book." }
                val pid = rest[1].toLong()
                when {
                    m == "DELETE" -> FolderBooks.removePart(context, doc.id, pid)
                    rest.getOrNull(2) == "move" -> FolderBooks.move(context, doc.id, pid, JSONObject(req.bodyText()).optInt("delta", 0))
                    else -> throw NoSuchElementException("Unknown address.")
                }
                HttpResponse.json(detail(db.documentDao().getDocumentById(doc.id) ?: doc).toString())
            }
            what == "ris" && m == "POST" -> {
                val b = JSONObject(req.bodyText())
                val res = com.example.reader.Ris.apply(context, doc, b.optString("text"), b.optBoolean("overwrite", false))
                HttpResponse.json(detail(res.document).put("risFilled", res.filled).toString())
            }
            what == "" && m == "PATCH" -> {
                val b = JSONObject(req.bodyText())
                val moved = when {
                    !b.has("category") -> doc
                    com.example.reader.Dispatches.isDispatch(doc) && b.optString("category").equals("ARTICLE", true) -> com.example.reader.Dispatches.keep(context, doc)
                    else -> ops.changeCategory(doc, b.optString("category"))
                }
                val updated = ops.updateDocumentInfo(
                    document = moved,
                    newTitle = b.optString("title", moved.title),
                    newAuthor = b.optString("author", moved.author),
                    newTags = b.optString("tags", moved.tags),
                    newSummary = b.optString("summary", moved.summary),
                    resetToDefaultCover = b.optBoolean("resetCover", false)
                )
                HttpResponse.json(detail(updated).toString())
            }
            what == "" && m == "DELETE" -> { ops.deleteDocument(doc); HttpResponse.json("{}") }
            what == "pin" && m == "POST" -> {
                val pinned = JSONObject(req.bodyText()).optBoolean("pinned", !doc.isPinnedToWidget)
                ops.repository.updateDocumentWidgetPin(doc.id, pinned, if (pinned) System.currentTimeMillis() else 0L)
                com.example.widget.PinnedBooksWidgetProvider.refreshAllWidgets(context)
                HttpResponse.json(JSONObject().put("pinned", pinned).toString())
            }
            what == "cover" && m == "POST" -> {
                require(req.contentLength > 0) { "The image is empty." }
                require(req.contentLength <= 30L * 1024 * 1024) { req.drain(); "The image is too large (30 MB at most)." }
                val bytes = req.body.readBytes()
                HttpResponse.json(detail(CoverChanger.setImage(context, ops, doc, bytes)).toString())
            }
            what == "cover" && m == "DELETE" -> HttpResponse.json(detail(CoverChanger.reset(context, ops, doc)).toString())
            what == "cover" -> cover(doc)
            what == "attach-file" && m == "POST" -> {
                val name = File(req.query["name"].orEmpty()).name.ifBlank { "document" }
                val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                require(ext in LibraryImporter.supportedExtensions) { "“$name” is not a PDF, EPUB, DAISY (.zip), HTML, Markdown or text file." }
                require(req.contentLength > 0) { "The file is empty." }
                val tmpDir = File(context.cacheDir, "web-uploads").apply { mkdirs() }
                val tmp = File(tmpDir, "${System.nanoTime()}.$ext")
                try {
                    tmp.outputStream().use { out -> req.body.copyTo(out, 256 * 1024) }
                    require(tmp.length() == req.contentLength) { "The upload was interrupted." }
                    val updated = com.example.reader.ZoteroPlaceholders.attach(context, doc.id, tmp, name)
                    HttpResponse.json(detail(updated).toString())
                } finally { tmp.delete() }
            }
            // The item's files: list, open or download one, add, rename, delete, make main, make cover.
            what == "files" && m == "GET" -> {
                val rel = req.query["rel"]
                if (rel == null) HttpResponse.json(com.example.reader.ItemFiles.json(context, doc).toString())
                else {
                    val f = com.example.reader.ItemFiles.resolve(context, doc, rel)
                    if (!f.isFile) throw NoSuchElementException("No such file")
                    HttpResponse.FileBody(f, MiniHttpServer.mimeFor(f.name), if (req.query["download"] == "1") f.name else null)
                }
            }
            // A file replaced by a new version of itself (same name: its notes and place stay with it).
            what == "files" && m == "POST" && req.query["op"] == "replace" -> {
                require(req.contentLength > 0) { "The file is empty." }
                val f = com.example.reader.ItemFiles.replace(context, doc, req.query["rel"].orEmpty(), req.body)
                HttpResponse.json(com.example.reader.ItemFiles.json(context, doc).put("replaced", f.name).toString())
            }
            // The page map made when an EPUB was given the printed pages of a PDF.
            what == "pagemap" && m == "GET" -> {
                val f = com.example.reader.ItemFiles.pageMap(context, doc)
                if (!f.isFile) throw NoSuchElementException("No page map") else HttpResponse.FileBody(f, "application/json")
            }
            what == "pagemap" && (m == "PUT" || m == "POST") -> {
                val f = com.example.reader.ItemFiles.pageMap(context, doc)
                f.parentFile?.mkdirs()
                val tmp = File(f.parentFile, ".marginalia-pages.json.part")
                tmp.outputStream().use { req.body.copyTo(it, 1 shl 16) }
                JSONObject(tmp.readText())   // only JSON is kept
                if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
                HttpResponse.json("{}")
            }
            what == "files" && m == "POST" && req.query["op"] == "upload" -> {
                val name = File(req.query["name"].orEmpty()).name.ifBlank { "file" }
                require(req.contentLength > 0) { "The file is empty." }
                val f = com.example.reader.ItemFiles.add(context, doc, name, req.body)
                HttpResponse.json(com.example.reader.ItemFiles.json(context, doc).put("added", f.name).toString(), 201)
            }
            what == "files" && m == "POST" -> {
                val b = JSONObject(req.bodyText()); val rel = b.getString("rel")
                var d2 = doc
                when (b.optString("op")) {
                    "rename" -> d2 = com.example.reader.ItemFiles.rename(context, doc, rel, b.getString("name"))
                    "delete" -> com.example.reader.ItemFiles.delete(context, doc, rel)
                    "main" -> d2 = com.example.reader.ItemFiles.setMain(context, doc, rel)
                    "cover" -> d2 = com.example.reader.ItemFiles.setCover(context, doc, rel)
                    else -> throw IllegalArgumentException("Unknown action")
                }
                HttpResponse.json(com.example.reader.ItemFiles.json(context, d2).put("doc", detail(d2)).toString())
            }
            // An imported file that belongs to another item: move it there and drop this new item.
            what == "attach-to" && m == "POST" -> {
                val target = db.documentDao().getDocumentById(JSONObject(req.bodyText()).getLong("target")) ?: throw NoSuchElementException("No such item")
                require(db.highlightDao().getHighlightsListForDocument(doc.id).isEmpty()) { "This item already has notes; it is kept as it is." }
                val f = com.example.reader.ItemFiles.mergeInto(context, doc, target) { ops.deleteDocument(it) }
                HttpResponse.json(JSONObject().put("target", target.id).put("file", f.name).toString())
            }
            what == "file" -> {
                if (com.example.reader.ZoteroPlaceholders.isPlaceholder(doc)) throw NoSuchElementException("This book has no file on the tablet yet.")
                val f = File(doc.filePath)
                if (!f.isFile) throw NoSuchElementException("The book file is missing on the tablet.")
                if (req.query["download"] == "1") {
                    HttpResponse.FileBody(f, MiniHttpServer.mimeFor(f.name), MarkdownExporter.formatExportedSourceFilename(doc).ifBlank { f.name })
                } else {
                    // Reading: a large PDF is served from its browser-friendly copy once that is ready.
                    val served = if (isPdf(doc) && req.query["web"] == "1") PdfWebCopy.readyCopy(context, doc.id, f) ?: f else f
                    HttpResponse.FileBody(served, MiniHttpServer.mimeFor(f.name)).header("Cache-Control", "no-store")
                }
            }
            what == "search" && m == "GET" -> {
                val q = req.query["q"].orEmpty()
                val whole = req.query["whole"] == "1"
                val exact = req.query["mode"] == "exact"
                val pq = withContext(Dispatchers.IO) { com.example.reader.SearchIndex.prepare(context, q, whole, exact, req.query["typos"] == "1", searchFilters(req)) }
                val hits = com.example.reader.SearchIndex.searchBook(context, doc, q, whole, exact, pq)
                val notes = com.example.reader.SearchIndex.searchNotes(context, q, whole, doc.id, exact = exact, prepared = pq)
                HttpResponse.json(JSONObject().put("q", q).put("count", hits.size).put("variants", variantsJson(pq)).put("query", pq.toJson()).put("status", searchStatusJson(doc)).put("indexing", progressJson())
                    .put("hits", JSONArray().apply { hits.forEach { put(hitJson(it)) } })
                    .put("notes", JSONArray().apply { notes.forEach { put(noteHitJson(it)) } }).toString())
            }
            what == "physical" -> physicalRoute(req, doc, rest.drop(1))
            // The printed page numbers of a PDF, laid down by hand (sections), and the notes that follow them.
            what == "page-numbers" && m == "GET" -> HttpResponse.json(JSONObject()
                .put("sections", JSONArray().apply { com.example.reader.PageNumbering.sections(context, doc.id).forEach { put(JSONObject().put("from", it.from).put("start", it.start).put("roman", it.roman)) } })
                .toString())
            what == "page-numbers" && m == "PUT" -> {
                val b = JSONObject(req.bodyText()); val arr = b.optJSONArray("sections") ?: JSONArray()
                val secs = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map {
                    com.example.reader.PageNumbering.Section(it.optInt("from", 1).coerceAtLeast(1), it.optInt("start", 1).coerceAtLeast(1), it.optBoolean("roman"))
                }.sortedBy { it.from }
                val changes = com.example.reader.PageNumbering.changes(context, doc.id, secs, ops.repository.getHighlightsListForDocument(doc.id))
                val save = b.optBoolean("save"); val renumber = save && b.optBoolean("renumber")
                if (save) {
                    com.example.reader.PageNumbering.setSections(context, doc.id, secs)
                    noPageLabels.remove(doc.id)
                    if (renumber) changes.forEach { c -> runCatching { ops.updateHighlight(c.note.copy(printedPageLabel = c.newLabel)) } }
                }
                HttpResponse.json(JSONObject().put("saved", save).put("renumbered", if (renumber) changes.size else 0)
                    .put("changes", JSONArray().apply { changes.forEach { c -> put(JSONObject().put("id", c.note.id).put("title", c.note.title).put("page", c.note.pageNumber)
                        .put("old", c.note.printedPageLabel.substringBefore("|PDF:").trim()).put("new", c.newLabel.substringBefore("|PDF:").trim())) } }).toString())
            }
            what == "highlights" && m == "GET" -> HttpResponse.json(JSONArray().apply {
                fillMissingPageLabels(doc, ops.repository.getHighlightsListForDocument(doc.id)).forEach { put(hlJson(it)) }
            }.toString())
            what == "highlights" && m == "POST" -> HttpResponse.json(hlJson(addHighlight(doc, JSONObject(req.bodyText()))).toString(), 201)
            what == "progress" && m == "POST" -> {
                val b = JSONObject(req.bodyText())
                if (isPdf(doc)) ops.updateReadingProgress(doc.id, b.getInt("page"), b.optInt("total", doc.totalPages))
                HttpResponse.json("{}")
            }
            what == "epub-index" -> {
                val index = EpubIndex.of(context, File(doc.filePath)) ?: throw IllegalArgumentException("Could not read this EPUB.")
                HttpResponse.json(EpubIndex.toJson(index).toString())
            }
            what == "pdf-label" -> {
                val page = req.query["page"]?.toIntOrNull() ?: 1
                HttpResponse.json(JSONObject().put("label", printedLabel(doc, page)).put("chapter", pdfChapter(doc, page)).toString())
            }
            what == "bib" && m == "GET" -> HttpResponse.json(bibJson(doc).toString())
            what == "bib" && (m == "PUT" || m == "PATCH") -> {
                val b = JSONObject(req.bodyText())
                var rec = BibStore.get(doc.id)
                BibField.entries.forEach { f ->
                    if (!b.has(f.name)) return@forEach
                    var v = b.optString(f.name).trim()
                    // A DOI pasted as a link (https://doi.org/10.…) is stored as the DOI itself.
                    if (f == BibField.DOI && v.isNotBlank()) v = com.example.reader.BibFieldCleaner.clean(BibField.DOI, v).ifBlank { v }
                    rec = rec.with(f, v)
                }
                if (b.has("_type")) rec = rec.copy(entryType = b.optString("_type"))
                BibStore.put(doc.id, rec)
                HttpResponse.json(bibJson(doc).toString())
            }
            what == "lookup" && m == "POST" -> {
                // The editor's current (unsaved) values: a DOI typed a moment ago is used at once.
                val b = JSONObject(req.bodyText())
                val fo = b.optJSONObject("fields") ?: JSONObject()
                var rec = BibRecord()
                BibField.entries.forEach { f -> fo.optString(f.name).takeIf { it.isNotBlank() }?.let { rec = rec.with(f, it) } }
                val res = if (b.optBoolean("search", false)) {
                    com.example.reader.MetadataLookup.search(b.optString("title"), b.optString("author")).map {
                        com.example.reader.MetadataLookup.Outcome(candidates = it, note = if (it.isEmpty()) "" else "Matches by title:")
                    }
                } else com.example.reader.MetadataLookup.run(rec, b.optString("title"), b.optString("author"))
                val out = res.getOrElse { throw IllegalArgumentException(it.message ?: "The lookup failed.") }
                HttpResponse.json(JSONObject()
                    .put("note", out.note)
                    .apply { out.found?.let { put("found", com.example.reader.MetadataLookup.toJson(it)) } }
                    .put("candidates", JSONArray().apply {
                        out.candidates.forEach { c -> put(JSONObject().put("label", c.label).put("detail", c.detail).put("found", com.example.reader.MetadataLookup.toJson(c.found))) }
                    }).toString())
            }
            what == "chapter" -> chapterRoute(doc, req)
            what == "text-config" && m == "GET" -> HttpResponse.json(textConfigJson(doc).toString())
            what == "text-config" && (m == "PUT" || m == "PATCH") -> HttpResponse.json(saveTextConfig(doc, JSONObject(req.bodyText())).toString())
            what == "page-text" -> HttpResponse.json(pageText(doc, req.query["page"]?.toIntOrNull() ?: 1).toString())
            what == "page-check" -> HttpResponse.json(pageCheck(doc, req.query["page"]?.toIntOrNull() ?: 1).toString())
            what == "recordings" -> recordingsRoute(doc, req, rest.drop(1))
            what == "audiobook" -> audiobookRoute(doc, req, rest.drop(1))
            what == "set-as" && m == "POST" && rest.getOrNull(1) == "preview" -> HttpResponse.json(setAsPreview(doc, JSONObject(req.bodyText())).toString())
            what == "set-as" && m == "POST" -> HttpResponse.json(setAs(doc, JSONObject(req.bodyText())).toString())
            what == "export" -> export(doc, rest.getOrNull(1).orEmpty(), req)
            else -> throw NoSuchElementException("Unknown address.")
        }
    }

    // ------------------------------------------------------------------------------- sign-in

    private fun authed(req: HttpRequest): Boolean = Sessions.valid(context, req.cookie(COOKIE)) ||
        (req.header("authorization").startsWith("Bearer ") && PairedDevices.check(context, req.header("authorization")) != null)

    /** A phone scanning the pairing QR code: the one-time code from it, for a device key. Wrong codes count like wrong PINs. */
    private fun pair(req: HttpRequest): HttpResponse {
        val now = System.currentTimeMillis()
        val (count, until) = failures[req.remote] ?: (0 to 0L)
        if (until > now) return HttpResponse.error(429, "Too many wrong codes. Try again in ${((until - now) / 1000) + 1} s.")
        val b = runCatching { JSONObject(req.bodyText(4096)) }.getOrDefault(JSONObject())
        val got = PairedDevices.redeem(context, b.optString("code"), b.optString("name"))
        if (got == null) {
            val n = count + 1
            failures[req.remote] = if (n >= 5) 0 to now + 60_000 else n to 0L
            return HttpResponse.error(401, "The code is wrong or has expired. Show a new one on the tablet: Settings → Library in the browser → Pair a phone.")
        }
        failures.remove(req.remote)
        WebServer.lastActivity = now
        return HttpResponse.json(JSONObject().put("ok", true).put("deviceId", got.first).put("key", got.second)
            .put("tabletId", PairedDevices.tabletId(context)).put("tabletName", deviceName()).put("now", now).toString())
    }

    private fun login(req: HttpRequest): HttpResponse {
        val now = System.currentTimeMillis()
        val (count, until) = failures[req.remote] ?: (0 to 0L)
        if (until > now) return HttpResponse.error(429, "Too many wrong PINs. Try again in ${((until - now) / 1000) + 1} s.")
        val pin = runCatching { JSONObject(req.bodyText(4096)).optString("pin") }.getOrDefault("").filter { it.isDigit() }
        if (pin.isEmpty() || !pinMatches(pin)) {
            val n = count + 1
            failures[req.remote] = if (n >= 5) 0 to now + 60_000 else n to 0L
            return HttpResponse.error(401, if (n >= 5) "Wrong PIN. Locked for one minute." else "Wrong PIN.")
        }
        failures.remove(req.remote)
        val token = Sessions.create(context)
        WebServer.lastActivity = now
        return HttpResponse.json(JSONObject().put("ok", true).toString())
            .header("Set-Cookie", "$COOKIE=$token; Path=/; Max-Age=${30 * 24 * 3600}; HttpOnly; SameSite=Strict")
    }

    private fun deviceName(): String = listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.distinct()
        .joinToString(" ").replaceFirstChar { it.titlecase(Locale.ROOT) }

    // ------------------------------------------------------------------------------- static page

    /** Google Calendar (read and write); every call to Google is made here on the tablet. */
    private suspend fun gcalRoute(req: HttpRequest, s: List<String>): HttpResponse {
        val g = com.example.reader.GoogleCalendar
        val m = req.method
        val b = if (m == "GET" || m == "DELETE") JSONObject() else runCatching { JSONObject(req.bodyText()) }.getOrDefault(JSONObject())
        val out: JSONObject = kotlinx.coroutines.withContext(Dispatchers.IO) {
            when {
                s == listOf("status") && m == "GET" -> g.status(context)
                s == listOf("client") && m == "POST" -> g.setClient(context, b.optString("id"), b.optString("secret"))
                s == listOf("client") && m == "DELETE" -> g.removeClient(context)
                s == listOf("auth") && m == "POST" -> g.startAuth(context, WebServer.port() ?: 8080)
                s == listOf("finish") && m == "POST" -> g.finish(context, b.optString("answer"), b.optString("state"))
                s == listOf("auth") && m == "DELETE" -> g.disconnect(context)
                s == listOf("calendars") && m == "GET" -> g.calendars(context)
                s == listOf("calendars") && m == "PUT" -> g.setChoice(context, b.optJSONArray("shown")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(), b.optString("writeTo"), b.optJSONObject("names"))
                s == listOf("events") && m == "GET" -> if (req.query["cached"] == "1") g.cached(context) else g.events(context, req.query["from"].orEmpty(), req.query["to"].orEmpty())
                s == listOf("event") && m == "POST" -> g.save(context, b)
                s == listOf("event") && m == "DELETE" -> g.delete(context, req.query["cal"].orEmpty(), req.query["id"].orEmpty())
                else -> throw NoSuchElementException("No such action")
            }
        }
        return HttpResponse.json(out.toString()).header("Cache-Control", "no-store")
    }

    private fun static(path: String): HttpResponse {
        val clean = path.trimStart('/').ifBlank { "index.html" }
        if (clean.contains("..")) return HttpResponse.error(400, "Bad path")
        val name = if (clean.startsWith("read/") || clean.startsWith("book/")) "index.html" else clean
        return try {
            val bytes = context.assets.open("web/$name").use { it.readBytes() }
            HttpResponse.Bytes(200, MiniHttpServer.mimeFor(name), bytes).apply {
                if (name.startsWith("lib/")) header("Cache-Control", "public, max-age=604800")
                else header("Cache-Control", "no-cache")
            }
        } catch (_: java.io.IOException) {
            HttpResponse.text(404, "Not found")
        }
    }

    // ------------------------------------------------------------------------------- JSON

    private fun isPdf(doc: DocumentEntity) = doc.fileType.equals("PDF", true) || doc.filePath.endsWith(".pdf", true)

    private suspend fun library(): JSONObject {
        com.example.reader.Dispatches.sweepThrottled(context)
        val docs = db.documentDao().getAllDocumentsOrderedByLastReadSnapshot()
        val counts = db.highlightDao().getAllHighlights().first().groupingBy { it.documentId }.eachCount()
        return JSONObject()
            .put("device", deviceName())
            .put("documents", JSONArray().apply { docs.forEach { put(docJson(it, counts[it.id] ?: 0)) } })
    }

    private fun docJson(d: DocumentEntity, highlightCount: Int): JSONObject {
        val f = File(d.filePath)
        val cover = d.coverUri?.let { File(it) }?.takeIf { it.isFile }
        return JSONObject()
            .put("id", d.id)
            .put("uuid", d.uuid)
            .put("audiobook", runCatching { com.example.reader.Audiobooks.files(context, d.id).isNotEmpty() }.getOrDefault(false))
            .put("updatedAt", d.updatedAt)
            .put("title", d.title)
            .put("author", d.author)
            .put("displayAuthor", runCatching { EditedVolumes.displayAuthor(d) }.getOrDefault(d.author))
            .put("category", d.category)
            .put("fileType", d.fileType)
            .put("tags", d.tags)
            .put("summary", d.summary)
            .put("currentPage", d.currentPage)
            .put("totalPages", d.totalPages)
            .put("progress", d.readingProgress.toDouble())
            .put("lastRead", d.lastReadTimestamp)
            .put("dateAdded", d.dateAdded)
            .put("expiresAt", if (com.example.reader.Dispatches.isDispatch(d)) com.example.reader.Dispatches.expiresAt(d) else 0L)
            .apply {
                if (com.example.reader.Dispatches.isDispatch(d)) {
                    val p = com.example.reader.Dispatches.preview(d)
                    put("photo", p.hasPhoto); put("kicker", p.kicker); put("excerpt", p.excerpt)
                }
            }
            .apply {
                // A printed book on a shelf, its pages photographed on the phone (see PhysicalBooks).
                com.example.reader.PhysicalBooks.read(d)?.let { b ->
                    put("physical", true); put("location", b.location.toJson()); put("locationLabel", b.location.label())
                    put("physicalPages", b.pages.size); put("physicalPending", b.pending.size)
                }
            }
            .put("pinned", d.isPinnedToWidget)
            .put("fileName", f.name)
            .put("size", if (f.isFile) f.length() else 0L)
            .put("highlights", highlightCount)
            .put("chapter", d.lastPositionChapter)
            .put("placeLabel", d.lastPositionLabel)
            .put("minutes", d.estimatedReadingMinutes)
            .put("coverRatio", d.coverAspectRatio.toDouble().takeIf { it.isFinite() } ?: 0.0)
            .put("coverVersion", (cover?.lastModified() ?: 0L) + d.title.hashCode())
            .put("editedVolume", !FolderBooks.isFolder(d) && runCatching { EditedVolumes.isEditedVolume(context, d) }.getOrDefault(false))
            .put("folder", FolderBooks.isFolder(d))
            .put("placeholder", com.example.reader.ZoteroPlaceholders.isPlaceholder(d))
            .put("zoteroSynced", com.example.reader.ZoteroPlaceholders.isSynced(context, d.id))
            .put("zoteroKey", com.example.reader.Zotero.linkOf(d.id) ?: "")
            .put("search", runCatching { searchStatusJson(d) }.getOrNull() ?: JSONObject().put("state", "none"))
            .apply {
                // For the details table: year, citation key, item type.
                val rec = runCatching { BibStore.get(d.id) }.getOrNull()
                put("year", rec?.get(BibField.YEAR)?.let { Regex("\\d{4}").find(it)?.value ?: it }.orEmpty()
                    .ifBlank { runCatching { if (rec != null) Citations.year(d, rec).takeIf { y -> y != "n.d." }.orEmpty() else "" }.getOrDefault("") })
                put("doi", rec?.get(BibField.DOI).orEmpty())
                put("citekey", runCatching { if (rec != null) Citations.citeKey(d, rec) else "" }.getOrDefault(""))
                put("entryType", rec?.entryType.orEmpty())
            }
            .apply {
                if (FolderBooks.isFolder(d)) put("partCount", FolderBooks.partsOf(d.id).size)
                FolderBooks.folderOf(d.id)?.let { put("inFolder", it) }
            }
    }

    private suspend fun detail(d: DocumentEntity): JSONObject {
        val hls = ops.repository.getHighlightsListForDocument(d.id)
        val o = docJson(d, hls.size)
        o.put("highlightList", JSONArray().apply { hls.forEach { put(hlJson(it)) } })
        o.put("bib", bibJson(d))
        runCatching { o.put("otherReadable", com.example.reader.ItemFiles.hasOtherReadable(d)).put("mainFile", File(d.filePath).name) }
        runCatching {
            o.put("citekey", Citations.citeKey(d, BibStore.get(d.id)))
            o.put("sourceFile", com.example.reader.MarkdownExporter.formatExportedSourceFilename(d))
            o.put("overviewLink", "[[" + com.example.reader.MarkdownExporter.getMocTitle(d.title, ops.repository.getSettings()) + "]]")
        }
        if (FolderBooks.isFolder(d)) {
            val all = db.highlightDao().getAllHighlights().first()
            val counts = all.groupingBy { it.documentId }.eachCount()
            val ids = FolderBooks.partsOf(d.id)
            val parts = ids.mapNotNull { db.documentDao().getDocumentById(it) }
            o.put("parts", JSONArray().apply { parts.forEachIndexed { i, p -> put(docJson(p, counts[p.id] ?: 0).put("number", i + 1)) } })
            o.put("highlightList", JSONArray().apply { all.filter { it.documentId in ids }.sortedWith(compareBy({ ids.indexOf(it.documentId) }, { it.pageNumber })).forEach { put(hlJson(it)) } })
            o.put("highlights", all.count { it.documentId in ids })
            o.put("resumeId", FolderBooks.readingOf(d.id)?.partId ?: ids.firstOrNull() ?: 0L)
            o.put("editors", EditedVolumes.editors(d))
        }
        FolderBooks.neighbours(d.id)?.let { (fid, prev, next) ->
            val f = db.documentDao().getDocumentById(fid)
            val ids = FolderBooks.partsOf(fid)
            o.put("folderNav", JSONObject()
                .put("id", fid).put("title", f?.title.orEmpty()).put("number", ids.indexOf(d.id) + 1).put("count", ids.size)
                .apply {
                    prev?.let { db.documentDao().getDocumentById(it) }?.let { put("prev", JSONObject().put("id", it.id).put("title", it.title).put("fileType", it.fileType)) }
                    next?.let { db.documentDao().getDocumentById(it) }?.let { put("next", JSONObject().put("id", it.id).put("title", it.title).put("fileType", it.fileType).put("author", it.author)) }
                })
        }
        val vol = runCatching { EditedVolumes.get(context, d.id) }.getOrNull()
        if (vol != null && vol.enabled && vol.chapters.isNotEmpty()) {
            val notesBy = runCatching { EditedVolumes.highlightsByChapter(vol, hls) }.getOrDefault(emptyMap())
            o.put("chapters", JSONArray().apply {
                vol.chapters.forEachIndexed { i, c ->
                    put(JSONObject()
                        .put("index", i)
                        .put("number", runCatching { EditedVolumes.numberOf(vol.chapters, i) }.getOrDefault(""))
                        .put("title", c.title)
                        .put("authors", c.authors)
                        .put("startPage", c.startPage)
                        .put("endPage", EditedVolumes.endPageOf(vol.chapters, i, vol.totalPages))
                        .put("printedPages", c.printedPages)
                        .put("zoteroKey", com.example.reader.Zotero.chapterLinkOf(d.id, i) ?: "")
                        .put("href", c.href)
                        .put("level", c.level)
                        .put("kind", when { c.isPart -> "part"; c.isMatter -> "matter"; c.isSection -> "section"; else -> "chapter" })
                        .put("tags", c.tags)
                        .put("abstract", c.abstract)
                        .put("doi", c.doi)
                        .put("progress", runCatching { EditedVolumes.progressOf(vol, i).toDouble() }.getOrDefault(0.0))
                        .put("notes", notesBy[i]?.size ?: 0))
                }
            })
        }
        return o
    }

    private fun hlJson(h: HighlightEntity): JSONObject = JSONObject()
        .put("file", com.example.reader.ItemFiles.noteFile(context, h.documentId, h.id) ?: "")
        .put("id", h.id)
        .put("documentId", h.documentId)
        .put("title", h.title)
        .put("highlightedText", h.highlightedText)
        .put("userNotes", h.userNotes)
        .put("pageNumber", h.pageNumber)
        .put("printedPageLabel", h.printedPageLabel.substringBefore("|PDF:").trim())
        .put("pdfPages", h.printedPageLabel.substringAfter("|PDF:", "").trim())
        .put("pageManual", com.example.reader.PageNumbering.isManual(context, h.id))
        .put("chapterTitle", if (madeUpChapter.matches(h.chapterTitle.trim())) "" else h.chapterTitle)
        .put("paragraphCitation", h.paragraphCitation)
        .put("pageEquivalent", h.pageEquivalent)
        .put("epubCfi", h.epubCfi)
        .put("colorHex", h.colorHex)
        .put("tags", h.tags)
        .put("created", h.createdTimestamp)

    // ------------------------------------------------------------------ person, concept and freehand notes

    private suspend fun knowledgeRoot(): java.io.File {
        val st = db.settingsDao().getSettingsSnapshot() ?: com.example.data.local.SettingsEntity()
        return com.example.data.StorageManager.getRootDirectory(context, st.customStoragePath, st.storageLocationType)
    }

    /**
     * knowledge                      GET: every note, the links of highlights to them, each item's author links
     * knowledge                      POST {kind, title, fields?, writing?}: a new note
     * knowledge/link                 POST {highlight, kind, name, on}: link a passage to a person or concept
     * knowledge/<kind>/<name>        GET (the .md), PUT {title?, fields?, writing?}, DELETE
     * knowledge/<kind>/<name>/convert POST {to}
     * knowledge/person/<name>/photo  GET, PUT (the picture's bytes; ?ext=jpg)
     */
    private suspend fun knowledgeRoute(req: HttpRequest, s: List<String>): HttpResponse {
        val m = req.method
        val root = knowledgeRoot()
        val links = KnowledgeLinks.get(context.filesDir)
        val noStore = { r: HttpResponse -> r.header("Cache-Control", "no-store") }
        fun entryJson(e: Knowledge.Entry) = HttpResponse.json(Knowledge.json(root, e).toString())
        when {
            s.isEmpty() && m == "GET" -> {
                val docs = db.documentDao().getAllDocumentsSnapshot()
                Knowledge.ensureAuthors(root, docs.flatMap { com.example.reader.FolderSync.authorLinksOf(it) })
                val hls = db.highlightDao().getAllHighlights().first()
                val all = links.snapshot()
                val byHl = JSONObject()
                hls.forEach { h -> all.optJSONObject(KnowledgeLinks.keyOf(h.uuid, h.id))?.let { byHl.put(h.id.toString(), it) } }
                val authors = JSONObject()
                docs.forEach { d -> authors.put(d.id.toString(), JSONArray(com.example.reader.FolderSync.authorLinksOf(d))) }
                runCatching { Knowledge.photosToWebp(root) }   // photos saved before as JPEG/PNG become WebP
                return noStore(HttpResponse.json(JSONObject()
                    .put("entries", JSONArray(Knowledge.list(root).map { Knowledge.json(root, it) }))
                    .put("links", byHl)
                    .put("authors", authors)
                    .put("folders", JSONObject().put("person", Knowledge.dir(root, Knowledge.Kind.PERSON).absolutePath).put("concept", Knowledge.dir(root, Knowledge.Kind.CONCEPT).absolutePath).put("note", Knowledge.dir(root, Knowledge.Kind.NOTE).absolutePath))
                    .toString()))
            }
            // Canvases (.canvas, JSON Canvas): boards, course maps and the graph (canvas.js).
            s == listOf("canvases") && m == "GET" -> return noStore(HttpResponse.json(JSONObject().put("canvases", com.example.reader.Canvases.list(root)).toString()))
            s == listOf("canvas") && m == "GET" -> return noStore(HttpResponse.json(withContext(Dispatchers.IO) { com.example.reader.Canvases.read(root, req.query["path"].orEmpty()) }))
            s == listOf("canvas") && (m == "PUT" || m == "POST") -> {
                val text = req.bodyText(8 * 1024 * 1024)
                withContext(Dispatchers.IO) { com.example.reader.Canvases.write(root, req.query["path"].orEmpty(), text) }
                return HttpResponse.json("{\"ok\":true}")
            }
            // The app's notes as rows for Obsidian bases, and the Pages/*.base files (bases.js).
            s == listOf("vault") && m == "GET" -> {
                val docs = db.documentDao().getAllDocumentsSnapshot()
                return noStore(HttpResponse.json(withContext(Dispatchers.IO) { com.example.reader.VaultIndex.json(root, docs) }.toString()))
            }
            s.isEmpty() && m == "POST" -> {
                val b = JSONObject(req.bodyText())
                val title = b.optString("title").trim(); require(title.isNotBlank()) { "Give the note a title." }
                val kind = Knowledge.Kind.of(b.optString("kind", "note"))
                if (kind == Knowledge.Kind.PERSON) Knowledge.findPerson(Knowledge.list(root), title)?.let { return entryJson(it) }
                return entryJson(Knowledge.create(root, kind, title, Knowledge.fieldsFrom(b.optJSONObject("fields")).orEmpty(), b.optString("writing")))
            }
            s == listOf("link") && m == "POST" -> {
                val b = JSONObject(req.bodyText())
                val h = db.highlightDao().getHighlightById(b.optLong("highlight")) ?: throw NoSuchElementException("No such note.")
                val kind = Knowledge.Kind.of(b.optString("kind"))
                var name = b.optString("name").trim(); require(name.isNotBlank()) { "Which note?" }
                val on = b.optBoolean("on", true)
                // A name with no note yet gets one (the subject of a biography, a new concept).
                if (on) {
                    val existing = if (kind == Knowledge.Kind.PERSON) Knowledge.findPerson(Knowledge.list(root), name) else Knowledge.read(root, kind, name)
                    name = (existing ?: Knowledge.create(root, kind, name)).name
                }
                links.set(KnowledgeLinks.keyOf(h.uuid, h.id), kind, name, on)
                val (p, c) = links.of(KnowledgeLinks.keyOf(h.uuid, h.id))
                return HttpResponse.json(JSONObject().put("name", name).put("people", JSONArray(p)).put("concepts", JSONArray(c)).toString())
            }
            s.size >= 2 -> {
                val kind = Knowledge.Kind.of(s[0]); val name = s[1]
                val rest = s.drop(2)
                when {
                    rest.isEmpty() && m == "GET" -> {
                        val f = Knowledge.file(root, kind, name); if (!f.isFile) throw NoSuchElementException("No such note.")
                        return noStore(HttpResponse.text(200, f.readText(), "text/markdown; charset=utf-8")
                            .header("Content-Disposition", "attachment; filename*=UTF-8''" + java.net.URLEncoder.encode(f.name, "UTF-8").replace("+", "%20")))
                    }
                    rest.isEmpty() && m == "PUT" -> {
                        val b = JSONObject(req.bodyText())
                        val title = if (b.has("title")) b.optString("title").trim().ifBlank { null } else null
                        val writing = if (b.has("writing")) b.optString("writing") else null
                        return entryJson(Knowledge.update(root, kind, name, title, Knowledge.fieldsFrom(b.optJSONObject("fields")), writing, links))
                    }
                    // Renames a person everywhere: the note, the books and articles that name them (author,
                    // editor, translator), [[links]] in notes and in other person/concept/freehand notes, and
                    // the passages linked to them. dryRun: only counts what would change.
                    kind == Knowledge.Kind.PERSON && rest == listOf("rename") && m == "POST" -> {
                        val b = JSONObject(req.bodyText())
                        val to = Knowledge.fileName(b.optString("to").trim()); require(to.isNotBlank()) { "Write the new name." }
                        val dry = b.optBoolean("dryRun", false)
                        val e = Knowledge.read(root, kind, name) ?: throw NoSuchElementException("No such person.")
                        val olds = e.names()
                        val docs = db.documentDao().getAllDocumentsSnapshot()
                        // (document, new author or null, changed editor/translator fields)
                        val docHits = ArrayList<Triple<DocumentEntity, String?, List<Pair<BibField, String>>>>()
                        docs.forEach { d ->
                            val newAuthor = Knowledge.replaceName(d.author, e.name, e.list("aliases"), to)
                            val rec = BibStore.get(d.id)
                            val bibChanges = listOf(BibField.EDITOR, BibField.TRANSLATOR).mapNotNull { f -> Knowledge.replaceName(rec[f], e.name, e.list("aliases"), to)?.let { f to it } }
                            if (newAuthor != null || bibChanges.isNotEmpty()) docHits += Triple(d, newAuthor, bibChanges)
                        }
                        val hls = db.highlightDao().getAllHighlights().first()
                        val noteHits = hls.mapNotNull { h -> Knowledge.relink(h.userNotes, olds, to)?.let { h to it } }
                        val passages = hls.count { h -> links.of(KnowledgeLinks.keyOf(h.uuid, h.id)).first.any { x -> olds.any { Knowledge.key(it) == Knowledge.key(x) } } }
                        val entryHits = Knowledge.relinkAll(root, olds, to, dryRun = true)
                        val clash = to != e.name && Knowledge.file(root, kind, to).exists() && !to.equals(e.name, true)
                        val out = JSONObject().put("from", e.name).put("to", to).put("books", docHits.size).put("bookTitles", JSONArray(docHits.take(12).map { it.first.title }))
                            .put("notes", noteHits.size).put("entries", entryHits).put("passages", passages).put("clash", clash)
                        if (dry) return HttpResponse.json(out.toString())
                        require(!clash) { "There is already a person note called “$to”." }
                        // The note first (the old name kept as an alias, so books imported later under it still find
                        // this person, and the folder sync does not make a new note for the old name meanwhile).
                        val aliases = (e.list("aliases") + e.name).filter { Knowledge.key(it) != Knowledge.key(to) }.distinctBy { Knowledge.key(it) }
                        val r = Knowledge.update(root, kind, e.name, to, mapOf("aliases" to aliases), null, links)
                        docHits.forEach { (d, newAuthor, bibChanges) ->
                            if (bibChanges.isNotEmpty()) { var rec = BibStore.get(d.id); bibChanges.forEach { (f, v) -> rec = rec.with(f, v) }; BibStore.put(d.id, rec) }
                            if (newAuthor != null) {
                                if (FolderBooks.isFolder(d)) FolderBooks.updateInfo(context, d.id, d.title, newAuthor, d.tags, d.summary)
                                else ops.updateDocumentInfo(d, d.title, newAuthor, d.tags)
                            }
                        }
                        noteHits.forEach { (h, text) -> db.highlightDao().updateHighlight(h.copy(userNotes = text, updatedAt = System.currentTimeMillis())) }
                        Knowledge.relinkAll(root, olds, to, dryRun = false)
                        return HttpResponse.json(out.put("entry", Knowledge.json(root, r)).toString())
                    }
                    rest.isEmpty() && m == "DELETE" -> { Knowledge.delete(root, kind, name, links); return HttpResponse.json("{\"ok\":true}") }
                    rest == listOf("convert") && m == "POST" -> {
                        val b = JSONObject(req.bodyText())
                        return entryJson(Knowledge.convert(root, kind, name, Knowledge.Kind.of(b.optString("to")), links))
                    }
                    rest == listOf("photo") && m == "GET" -> {
                        val e = Knowledge.read(root, kind, name) ?: throw NoSuchElementException("No such person.")
                        val f = Knowledge.photoFile(root, e) ?: throw NoSuchElementException("No photo.")
                        val type = when (f.extension.lowercase()) { "png" -> "image/png"; "webp" -> "image/webp"; "gif" -> "image/gif"; else -> "image/jpeg" }
                        return HttpResponse.FileBody(f, type).header("Cache-Control", "max-age=86400")
                    }
                    rest == listOf("photo") && (m == "PUT" || m == "POST") -> {
                        val bytes = req.body.readBytes(); require(bytes.size in 1..15 * 1024 * 1024) { "The picture is empty or too large (15 MB at most)." }
                        val ext = req.query["ext"].orEmpty().lowercase().takeIf { it in setOf("jpg", "jpeg", "png", "webp", "gif") } ?: "jpg"
                        return entryJson(Knowledge.setPhoto(root, name, bytes, ext))
                    }
                }
            }
        }
        throw NoSuchElementException("No such route.")
    }

    private suspend fun allHighlights(): JSONObject {
        val docs = db.documentDao().getAllDocumentsSnapshot().associateBy { it.id }
        val list = db.highlightDao().getAllHighlights().first()
        return JSONObject().put("highlights", JSONArray().apply {
            list.forEach { h ->
                val d = docs[h.documentId] ?: return@forEach
                put(hlJson(h).put("documentTitle", d.title).put("documentAuthor", EditedVolumes.displayAuthor(d)).put("fileType", d.fileType))
            }
        })
    }

    private fun bibJson(d: DocumentEntity): JSONObject {
        val rec: BibRecord = BibStore.get(d.id)
        val fields = JSONObject()
        BibField.entries.forEach { f -> fields.put(f.name, rec[f]) }
        val styles = JSONArray()
        CitationStyle.entries.forEach { st ->
            styles.put(JSONObject()
                .put("id", st.name)
                .put("label", st.label)
                .put("reference", runCatching { Citations.reference(st, d, rec) }.getOrDefault(""))
                .put("inText", runCatching { Citations.inText(st, d, rec, "") }.getOrDefault("")))
        }
        return JSONObject()
            .put("fields", fields)
            .put("labels", JSONObject().apply { BibField.entries.forEach { put(it.name, it.label) } })
            .put("entryType", rec.entryType)
            .put("styles", styles)
            .put("defaultStyle", runCatching { Citations.defaultStyle(context).name }.getOrDefault(CitationStyle.CHICAGO_AUTHOR_DATE.name))
            .put("bibtex", runCatching { Citations.bibtex(d, rec) }.getOrDefault(""))
            .put("ris", runCatching { com.example.reader.Ris.export(d, rec) }.getOrDefault(""))
    }

    // ------------------------------------------------------------------------------- reading settings (shared with the app)

    private suspend fun readerSettingsJson(): JSONObject {
        val st = ops.repository.getSettings()
        return JSONObject()
            .put("theme", st.readerTheme.uppercase(Locale.ROOT).let { if (it == "CREAM" || it == "DARK") it else "WHITE" })
            .put("fontSizeSp", st.readerFontSizeSp.toDouble())
            .put("fontFamily", st.readerFontFamily.ifBlank { "SERIF" })
            .put("textAlign", st.readerTextAlign.ifBlank { "JUSTIFY" })
            .put("lineSpacing", st.readerLineSpacing.toDouble())
            .put("marginDp", st.readerMarginDp)
            .put("topMarginDp", st.readerTopMarginDp)
            .put("bottomMarginDp", st.readerBottomMarginDp)
            .put("paragraphStyle", st.readerParagraphStyle.ifBlank { "BOTH" })
            .put("viewMode", st.readerViewMode.ifBlank { "PAGINATED" })
            .put("columns", st.readerColumnCount.coerceIn(1, 2))
            .put("publisherStyles", st.publisherStylesEnabled)
            // EPUB page numbers: off, in the text, or (with pageNumbersBook) like the printed book
            .put("pageNumbers", st.showEpubPageEquivalents)
            .put("pageNumbersBook", st.showEpubPageEquivalents && st.paginateByEpubPageEquivalents)
    }

    private suspend fun saveReaderSettings(b: JSONObject) {
        val st = ops.repository.getSettings()
        fun pick(key: String, allowed: Set<String>, cur: String) = b.optString(key, cur).uppercase(Locale.ROOT).takeIf { it in allowed } ?: cur
        val next = st.copy(
            readerTheme = if (b.has("theme")) pick("theme", setOf("WHITE", "CREAM", "DARK"), st.readerTheme) else st.readerTheme,
            readerFontSizeSp = if (b.has("fontSizeSp")) b.optDouble("fontSizeSp", st.readerFontSizeSp.toDouble()).toFloat().coerceIn(10f, 40f) else st.readerFontSizeSp,
            readerFontFamily = pick("fontFamily", setOf("SERIF", "SANS", "MONO"), st.readerFontFamily),
            readerTextAlign = pick("textAlign", setOf("JUSTIFY", "LEFT"), st.readerTextAlign),
            readerLineSpacing = if (b.has("lineSpacing")) b.optDouble("lineSpacing", st.readerLineSpacing.toDouble()).toFloat().coerceIn(1.0f, 2.6f) else st.readerLineSpacing,
            readerMarginDp = if (b.has("marginDp")) b.optInt("marginDp", st.readerMarginDp).coerceIn(0, 96) else st.readerMarginDp,
            readerTopMarginDp = if (b.has("topMarginDp")) b.optInt("topMarginDp", st.readerTopMarginDp).coerceIn(0, 160) else st.readerTopMarginDp,
            readerBottomMarginDp = if (b.has("bottomMarginDp")) b.optInt("bottomMarginDp", st.readerBottomMarginDp).coerceIn(0, 160) else st.readerBottomMarginDp,
            readerParagraphStyle = pick("paragraphStyle", setOf("INDENT", "SPACED", "BOTH", "NONE"), st.readerParagraphStyle),
            readerViewMode = pick("viewMode", setOf("PAGINATED", "VERTICAL_SCROLL"), st.readerViewMode),
            readerColumnCount = if (b.has("columns")) b.optInt("columns", st.readerColumnCount).coerceIn(1, 2) else st.readerColumnCount,
            publisherStylesEnabled = if (b.has("publisherStyles")) b.optBoolean("publisherStyles", st.publisherStylesEnabled) else st.publisherStylesEnabled,
            showEpubPageEquivalents = if (b.has("pageNumbers")) b.optBoolean("pageNumbers", st.showEpubPageEquivalents) else st.showEpubPageEquivalents,
            paginateByEpubPageEquivalents = if (b.has("pageNumbersBook")) b.optBoolean("pageNumbersBook", st.paginateByEpubPageEquivalents) else st.paginateByEpubPageEquivalents
        )
        if (next != st) db.settingsDao().saveSettings(next)
    }

    // ------------------------------------------------------------------------------- PDF text & OCR (shared with the app)

    /** The shared renderer, set to this book's text mode, per-page fixes and OCR language. */
    private fun configuredRenderer(doc: DocumentEntity): PdfDocumentRenderer {
        val r = renderer(doc)
        r.updateExtractionConfiguration(
            com.example.reader.PdfTextExtractionMode.fromId(doc.pdfTextExtractionMode),
            com.example.reader.PdfPageDiagnosticsAndOcrEngine.parsePageOverridesJson(doc.pdfPageExtractionOverridesJson),
            doc.pdfOcrLanguage.ifBlank { "AUTO" }
        )
        return r
    }

    private fun textConfigJson(doc: DocumentEntity): JSONObject {
        val overrides = com.example.reader.PdfPageDiagnosticsAndOcrEngine.parsePageOverridesJson(doc.pdfPageExtractionOverridesJson)
        return JSONObject()
            .put("mode", com.example.reader.PdfTextExtractionMode.fromId(doc.pdfTextExtractionMode).id)
            .put("ocrLanguage", doc.pdfOcrLanguage.ifBlank { "AUTO" })
            .put("overrides", JSONObject().apply { overrides.forEach { (p, o) -> if (o != com.example.reader.PdfPageExtractionOverride.FOLLOW_DOCUMENT) put(p.toString(), o.id) } })
            .put("modes", JSONArray().apply { com.example.reader.PdfTextExtractionMode.entries.forEach { put(JSONObject().put("id", it.id).put("label", it.shortBadge).put("title", it.title).put("description", it.description)) } })
            .put("pageOptions", JSONArray().apply { com.example.reader.PdfPageExtractionOverride.entries.forEach { put(JSONObject().put("id", it.id).put("label", it.shortLabel).put("title", it.displayTitle).put("description", it.description)) } })
            .put("languages", JSONArray().apply { com.example.reader.PdfOcrLanguageOption.entries.forEach { put(JSONObject().put("code", it.code).put("label", it.displayName)) } })
    }

    private suspend fun saveTextConfig(doc: DocumentEntity, b: JSONObject): JSONObject {
        require(isPdf(doc)) { "Text modes are for PDFs." }
        var mode = com.example.reader.PdfTextExtractionMode.fromId(doc.pdfTextExtractionMode)
        var lang = doc.pdfOcrLanguage.ifBlank { "AUTO" }
        val overrides = com.example.reader.PdfPageDiagnosticsAndOcrEngine.parsePageOverridesJson(doc.pdfPageExtractionOverridesJson).toMutableMap()
        if (b.has("mode")) mode = com.example.reader.PdfTextExtractionMode.fromId(b.optString("mode"))
        if (b.has("ocrLanguage")) lang = com.example.reader.PdfOcrLanguageOption.fromCode(b.optString("ocrLanguage")).code
        if (b.has("page")) {
            val p = b.optInt("page", 0)
            require(p >= 1) { "Which page?" }
            val o = com.example.reader.PdfPageExtractionOverride.fromId(b.optString("override"))
            if (o == com.example.reader.PdfPageExtractionOverride.FOLLOW_DOCUMENT) overrides.remove(p) else overrides[p] = o
        }
        val json = com.example.reader.PdfPageDiagnosticsAndOcrEngine.serializePageOverridesJson(overrides)
        db.documentDao().updateDocumentTextExtractionConfig(doc.id, mode.id, json, lang)
        if (lang != doc.pdfOcrLanguage) runCatching { renderer(doc).invalidateAllExtractionCaches() }
        val fresh = db.documentDao().getDocumentById(doc.id) ?: doc
        configuredRenderer(fresh)
        return textConfigJson(fresh)
    }

    /**
     * The text of one PDF page as the tablet reads it (after OCR or repair), with each word's box
     * as fractions of the page. `same` = nothing changed from the PDF's own text layer.
     */
    private fun pageText(doc: DocumentEntity, page: Int): JSONObject {
        require(isPdf(doc)) { "Only PDFs have pages." }
        val r = configuredRenderer(doc)
        val idx = (page - 1).coerceIn(0, (r.pageCount - 1).coerceAtLeast(0))
        val raw = r.extractRawOriginalPageTextData(idx)
        val data = r.extractPageTextData(idx)
        val override = r.pageExtractionOverrides[idx + 1] ?: com.example.reader.PdfPageExtractionOverride.FOLLOW_DOCUMENT
        val same = data.fullText == raw.fullText && data.words.size == raw.words.size
        val source = when {
            same -> "Original PDF text"
            override != com.example.reader.PdfPageExtractionOverride.FOLLOW_DOCUMENT -> override.shortLabel
            raw.words.isEmpty() -> "OCR"
            else -> com.example.reader.PdfTextExtractionMode.fromId(doc.pdfTextExtractionMode).shortBadge + " · repaired"
        }
        return JSONObject()
            .put("page", idx + 1)
            .put("same", same)
            .put("source", source)
            .put("printedLabel", data.printedPageLabel)
            .put("words", if (same) JSONArray() else JSONArray().apply {
                data.words.forEach { w -> put(JSONArray().put(w.text).put(w.leftRatio.toDouble()).put(w.topRatio.toDouble()).put(w.rightRatio.toDouble()).put(w.bottomRatio.toDouble()).put(w.lineIndex)) }
            })
    }

    private fun pageCheck(doc: DocumentEntity, page: Int): JSONObject {
        require(isPdf(doc)) { "Only PDFs can be checked." }
        val r = configuredRenderer(doc)
        val idx = (page - 1).coerceIn(0, (r.pageCount - 1).coerceAtLeast(0))
        val rep = r.getPageDiagnostics(idx, includeBitmapInspection = true)
        return JSONObject()
            .put("page", idx + 1)
            .put("classification", JSONObject().put("id", rep.classification.id).put("title", rep.classification.displayTitle).put("advice", rep.classification.summaryAdvice))
            .put("summary", rep.plainLanguageSummary)
            .put("issues", JSONArray().apply { rep.issues.forEach { put(JSONObject().put("title", it.title).put("explanation", it.plainLanguageExplanation).put("action", it.suggestedActionTitle)) } })
            .put("words", rep.nativeWordCount)
            .put("sampleOriginal", rep.sampleOriginalText.take(600))
            .put("sampleRepaired", rep.sampleRepairedText.take(600))
            .put("activeSource", rep.activeSourceLabel)
            .put("recommended", JSONObject().put("id", rep.recommendedOverride.id).put("label", rep.recommendedOverride.shortLabel).put("title", rep.recommendedOverride.displayTitle))
    }

    // ------------------------------------------------------------------------------- Set as …

    /** The app's position for a web selection: PDF page, or the EPUB position from href + progression. */
    private suspend fun setAsPage(doc: DocumentEntity, b: JSONObject): Int =
        if (isPdf(doc)) b.optInt("page", 1).coerceAtLeast(1)
        else {
            val href = b.optString("href")
            val index = if (href.isNotBlank()) runCatching { EpubIndex.of(context, File(doc.filePath)) }.getOrNull() else null
            if (index != null) EpubIndex.positionFor(index, href, b.optDouble("progression", 0.0)) else b.optInt("page", 1).coerceAtLeast(1)
        }

    // ------------------------------------------------------------------------------- presentations

    private suspend fun presentationsRoute(req: HttpRequest, rest: List<String>): HttpResponse {
        val m = req.method
        val P = Presentations
        if (rest.isEmpty()) {
            return when (m) {
                "POST" -> {
                    val name = File(req.query["name"].orEmpty()).name.ifBlank { "presentation.pptx" }
                    require(req.contentLength > 0) { "The file is empty." }
                    HttpResponse.json(P.json(P.add(context, name, req.body)).toString(), 201)
                }
                else -> HttpResponse.json(JSONObject().put("presentations", JSONArray().apply { P.list(context).forEach { put(P.json(it)) } }).toString())
                    .header("Cache-Control", "no-store")
            }
        }
        val d = P.get(context, rest[0]) ?: throw NoSuchElementException("No such presentation.")
        return when (rest.getOrNull(1).orEmpty()) {
            "" -> when (m) {
                "DELETE" -> { P.delete(d); HttpResponse.json("{}") }
                "PATCH" -> { P.rename(d, JSONObject(req.bodyText()).optString("title")); HttpResponse.json(P.json(P.get(context, d.id) ?: d).toString()) }
                else -> HttpResponse.json(P.json(d).put("info", P.info(d)).put("myNotes", P.myNotes(d)).put("ink", P.ink(d)).toString()).header("Cache-Control", "no-store")
            }
            "file" -> HttpResponse.FileBody(d.file, MiniHttpServer.mimeFor(d.file.name), if (req.query["download"] == "1") d.file.name else null)
            "notes" -> { val b = JSONObject(req.bodyText()); P.setMyNote(d, b.optInt("slide"), b.optString("text")); HttpResponse.json(P.myNotes(d).toString()) }
            "ink" -> { val b = JSONObject(req.bodyText(8 * 1024 * 1024)); P.setInk(d, b.optInt("slide"), b.optJSONArray("strokes") ?: JSONArray()); HttpResponse.json("{}") }
            else -> throw NoSuchElementException("Unknown address.")
        }
    }

    private fun liveRoute(req: HttpRequest, rest: List<String>): HttpResponse {
        val P = Presentations
        return when {
            rest.isEmpty() && req.method == "POST" -> {
                val b = JSONObject(req.bodyText(8 * 1024 * 1024))
                P.presenterSeen = System.currentTimeMillis()
                P.setLive(b.optString("id"), b.optInt("slide"), b.optBoolean("black"), b.optJSONArray("ink"), b.optJSONObject("laser"), b.optInt("build"))
                HttpResponse.json(P.liveJson().toString())
            }
            rest == listOf("frame") && req.method == "POST" -> {
                val b = JSONObject(req.bodyText(16 * 1024 * 1024))
                P.setCastFrame(b.optString("key"), b.optString("data"), b.optDouble("aspect", 9.0 / 16))
                HttpResponse.json(P.liveJson().toString())
            }
            rest.isEmpty() -> {
                if (req.query["role"] == "audience") P.audienceSeen(req.remote)
                val since = req.query["since"]?.toLongOrNull() ?: -1
                val l = if (since >= 0) P.waitLive(since, 25_000) else P.live
                HttpResponse.json(P.liveJson(l).put("presenterSeen", P.presenterSeen)
                    .put("addresses", JSONArray().apply { WebServer.addresses.value.forEach { a -> put(JSONObject().put("label", a.label).put("url", a.url)) } }).toString())
                    .header("Cache-Control", "no-store")
            }
            else -> throw NoSuchElementException("Unknown address.")
        }
    }

    // ------------------------------------------------------------------------------- recordings

    /**
     * The writing program's AI style check: the text goes to the AI chosen in Settings → AI, which lists
     * what does not suit strict, traditional British academic prose. Only ever run from its button.
     */
    private fun styleCheck(req: HttpRequest): HttpResponse {
        val b = runCatching { JSONObject(req.bodyText()) }.getOrDefault(JSONObject())
        val text = b.optString("text").trim()
        require(text.isNotBlank()) { "There is no text to check." }
        require(text.length <= 14000) { "Too much text at once. Select a part, or check one section at a time." }
        val spelling = if (b.optString("spelling") == "ise") "British -ise spelling (organise, realise; analyse)" else
            "Oxford spelling: -ize where Oxford uses it (organize, realize, recognize) but analyse, colour, centre, travelled, defence"
        val extra = b.optString("instructions").trim().take(600)
        val o = try {
            com.example.reader.NoteAiAssistant.askJson(context,
                "You are a strict, traditional British copy-editor in the manner of Fowler and the Oxford Guide to Style, editing academic prose. " +
                    "Use $spelling. Find what does not suit formal British academic writing: American spellings and usages, grammar mistakes, " +
                    "contractions, informal or colloquial words, imprecise or wordy phrasing, punctuation against British convention " +
                    "(single quotation marks; 'per cent'; full stops outside closing quotation marks unless part of the quotation), " +
                    "and dangling or ambiguous constructions. Do not touch quoted material, citations, names, or technical terms. " +
                    "Do not rewrite for taste: report only clear improvements. " +
                    (if (extra.isNotBlank()) "The writer also asks: $extra. " else "") +
                    "For each finding give the exact original wording as it stands in the text (a short stretch, at most a sentence, copied character for character), " +
                    "the replacement for exactly that stretch, and a short reason in English. " +
                    "Return only JSON: {\"issues\": [{\"original\": string, \"suggestion\": string, \"reason\": string}]}. Return {\"issues\": []} if there is nothing to change.",
                text, maxTokens = 4000, maxChars = 14000)
        } catch (e: IllegalStateException) { throw IllegalArgumentException(e.message ?: "The AI check failed.") }
        return HttpResponse.json(JSONObject().put("issues", o.optJSONArray("issues") ?: JSONArray()).toString()).header("Cache-Control", "no-store")
    }

    /**
     * Other words for a word, or other ways to put a passage, in formal British academic English (only when asked).
     * Tokens like ⟦1⟧ stand for citations, footnotes and formulas and are kept as they are.
     */
    private fun rephrase(req: HttpRequest): HttpResponse {
        val b = runCatching { JSONObject(req.bodyText()) }.getOrDefault(JSONObject())
        val text = b.optString("text").trim()
        require(text.isNotBlank()) { "Select a word or a passage first." }
        require(text.length <= 3000) { "Select less text (a sentence or a short paragraph)." }
        val before = b.optString("before").takeLast(400); val after = b.optString("after").take(400)
        val words = b.optJSONArray("lexicon")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }.take(150) }.orEmpty()
        val latex = b.optBoolean("latex")
        val avoid = b.optJSONArray("avoid")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty().take(40)
        val style = "formal British academic English with Oxford spelling (-ize where Oxford uses it: organize, recognize; but analyse, colour, centre, travelled), no contractions, no colloquialisms"
        val lex = if (words.isNotEmpty()) " The writer keeps a list of favourite words; where one of them fits naturally, prefer it: ${words.joinToString(", ")}." else ""
        val keep = (if (text.contains('⟦')) " Tokens such as ⟦1⟧ stand for citations, footnotes or formulas: keep each of them exactly once, unchanged, in a sensible place." else "") +
            (if (latex) " The text is LaTeX source: keep every LaTeX command, its arguments and the citation commands exactly as they are." else "")
        val again = if (avoid.isNotEmpty()) " Do not repeat any of these earlier suggestions: ${avoid.joinToString(" | ")}." else ""
        val passage = "Text before: «$before»\nSELECTED: «$text»\nText after: «$after»"
        val o = try {
            if (b.optString("kind") == "synonyms") com.example.reader.NoteAiAssistant.askJson(context,
                "You are a careful editor of academic prose. Suggest up to 14 words or short phrases that could replace the SELECTED word or phrase in this sentence, " +
                    "keeping its meaning in this context, in $style. Give each in the grammatical form that fits the sentence as it stands " +
                    "(same number, tense and part of speech), ordered from the best fit. For each add a short note (a few words) on its nuance or register.$lex$again " +
                    "Return only JSON: {\"synonyms\": [{\"text\": string, \"note\": string}]}.",
                passage, maxTokens = 1200, maxChars = 6000)
            else com.example.reader.NoteAiAssistant.askJson(context,
                "You are a careful editor of academic prose. Rewrite the SELECTED passage in five to seven different ways, in $style, each fitting the text around it " +
                    "and keeping its meaning, claims and hedging. Label each with what it does, for example: Shorter, More formal, Clearer, More precise, " +
                    "Different emphasis, Active voice, Smoother flow. Give only the replacement for the selected passage, not the text around it.$keep$lex$again " +
                    "Return only JSON: {\"variants\": [{\"label\": string, \"text\": string}]}.",
                passage, maxTokens = 2400, maxChars = 6000)
        } catch (e: IllegalStateException) { throw IllegalArgumentException(e.message ?: "The AI could not be asked.") }
        return HttpResponse.json(JSONObject().put("synonyms", o.optJSONArray("synonyms") ?: JSONArray()).put("variants", o.optJSONArray("variants") ?: JSONArray()).toString()).header("Cache-Control", "no-store")
    }

    /** The tablet's screen in the browser: status, start/stop, the newest picture, and input. */
    private fun screenRoute(req: HttpRequest, rest: List<String>): HttpResponse {
        val ok = { o: JSONObject -> HttpResponse.json(o.toString()).header("Cache-Control", "no-store") }
        return when {
            rest.isEmpty() && req.method == "GET" -> ok(ScreenShare.json())
            rest == listOf("start") && req.method == "POST" -> { ScreenShare.request(context); ok(ScreenShare.json()) }
            rest == listOf("stop") && req.method == "POST" -> { ScreenShare.stop(context); ok(ScreenShare.json()) }
            rest == listOf("accessibility") && req.method == "POST" -> { openAccessibilitySettings(context); ok(ScreenShare.json()) }
            rest == listOf("frame") && req.method == "GET" -> {
                val after = req.query["after"]?.toLongOrNull() ?: -1L
                val f = ScreenShare.frameAfter(after) ?: return HttpResponse.json(ScreenShare.json().toString(), 409).header("Cache-Control", "no-store")
                HttpResponse.Bytes(200, "image/jpeg", f.second).header("Cache-Control", "no-store")
                    .header("X-Seq", f.first.toString()).header("X-Width", ScreenShare.frameW.toString()).header("X-Height", ScreenShare.frameH.toString())
            }
            rest == listOf("input") && req.method == "POST" -> {
                try { ScreenShare.input(context, runCatching { JSONObject(req.bodyText()) }.getOrDefault(JSONObject())) }
                catch (e: IllegalStateException) { throw IllegalArgumentException(e.message ?: "The tablet did not take it.") }
                ok(JSONObject().put("ok", true))
            }
            else -> throw NoSuchElementException("No such screen route.")
        }
    }

    /** The lexicon: GET the words; POST one; PATCH or DELETE /<id>; POST define → the AI's suggestion. */
    private fun lexiconRoute(req: HttpRequest, rest: List<String>): HttpResponse {
        val lx = com.example.reader.Lexicon
        val body = { runCatching { JSONObject(req.bodyText()) }.getOrDefault(JSONObject()) }
        val ok = { o: JSONObject -> HttpResponse.json(o.toString()).header("Cache-Control", "no-store") }
        return when {
            rest.isEmpty() && req.method == "GET" -> ok(JSONObject().put("words", JSONArray().apply { lx.all(context).forEach { put(lx.toJson(it)) } }))
            rest.isEmpty() && req.method == "POST" -> {
                val b = body()
                val (w, made) = lx.add(context, com.example.reader.Lexicon.Word(
                    id = "", word = b.optString("word"), definition = b.optString("definition").trim(), partOfSpeech = b.optString("partOfSpeech").trim(),
                    example = b.optString("example").trim(), docId = b.optLong("docId", 0L), source = b.optString("source").trim(),
                    page = b.optString("page").trim(), note = b.optString("note").trim(), tags = b.optString("tags").trim(), insteadOf = b.optString("insteadOf").trim(), forms = b.optString("forms").trim()))
                ok(lx.toJson(w).put("existed", !made))
            }
            rest == listOf("define") && req.method == "POST" -> {
                val b = body()
                val r = try { lx.define(context, b.optString("word"), b.optString("example")) }
                    catch (e: IllegalStateException) { throw IllegalArgumentException(e.message ?: "The AI could not define the word.") }
                ok(JSONObject().put("definition", r.definition).put("partOfSpeech", r.partOfSpeech).put("insteadOf", r.insteadOf).put("forms", r.forms))
            }
            rest == listOf("family") && req.method == "POST" -> {
                val b = body()
                val f = try { lx.family(context, b.optString("word"), b.optString("partOfSpeech"), b.optString("definition")) }
                    catch (e: IllegalStateException) { throw IllegalArgumentException(e.message ?: "The AI could not find the word family.") }
                ok(JSONObject().put("forms", f))
            }
            rest == listOf("suggest") && req.method == "POST" -> {
                val b = body()
                val text = b.optString("text").trim()
                require(text.isNotBlank()) { "There is no text to look through." }
                require(text.length <= 14000) { "Too much text at once. Select a part, or one section at a time." }
                val arr = try { lx.suggest(context, text, b.optString("only")) }
                    catch (e: IllegalStateException) { throw IllegalArgumentException(e.message ?: "The AI could not make suggestions.") }
                ok(JSONObject().put("suggestions", arr))
            }
            rest.size == 1 && req.method == "PATCH" -> ok(lx.toJson(lx.update(context, rest[0], body())))
            rest.size == 1 && req.method == "DELETE" -> { lx.delete(context, rest[0]); ok(JSONObject().put("ok", true)) }
            else -> throw NoSuchElementException("No such lexicon route.")
        }
    }

    /** Dictation with the tablet's microphone: the browser starts and stops it and fetches the text. */
    private fun dictationRoute(req: HttpRequest, rest: List<String>): HttpResponse {
        val d = com.example.reader.Dictation
        if (req.method == "POST") {
            val b = runCatching { JSONObject(req.bodyText()) }.getOrDefault(JSONObject())
            try {
                when (rest.firstOrNull().orEmpty()) {
                    "start" -> d.start(context, b.optString("language", "no"))
                    "stop" -> d.stop()
                    "cancel", "clear" -> d.cancel()
                    "model" -> d.downloadModel(context, b.optString("language", "no"))
                    "key" -> d.saveElevenLabsKey(context, b.optString("key"))
                    "settings" -> d.saveSettings(context,
                        b.optString("mode").takeIf { it == "auto" || it == "online" || it == "offline" },
                        b.optString("service").takeIf { it == "ai" || it == "GEMINI" || it == "OPENAI" || it == "CUSTOM" || it == "ELEVENLABS" },
                        if (b.has("fast")) b.optBoolean("fast") else null,
                        if (b.has("speechModel")) b.optString("speechModel") else null,
                        if (b.has("stream")) b.optBoolean("stream") else null,
                        if (b.has("polish")) b.optBoolean("polish") else null)
                    else -> throw NoSuchElementException("No such action.")
                }
            } catch (e: IllegalStateException) { throw IllegalArgumentException(e.message ?: "Dictation failed.") }
        }
        return HttpResponse.json(d.json(context).toString()).header("Cache-Control", "no-store")
    }

    /** Settings → Voice: speech models and read-aloud voices — list, download, cancel, remove, choose, and a preview to play here. */
    private suspend fun voiceRoute(req: HttpRequest, rest: List<String>): HttpResponse {
        val sm = com.example.reader.SpeechModels
        val pv = com.example.reader.PiperVoices
        if (req.method == "POST") {
            val b = runCatching { JSONObject(req.bodyText()) }.getOrDefault(JSONObject())
            val id = b.optString("id")
            try {
                when (rest.joinToString("/")) {
                    "download" -> sm.startDownload(context, id)
                    "cancel" -> sm.catalog.firstOrNull { it.id == id }?.let { sm.cancel(it) }
                    "remove" -> withContext(Dispatchers.IO) {
                        val m = sm.catalog.firstOrNull { it.id == id }
                        when {
                            m != null -> sm.remove(context, m)
                            pv.catalog.any { it.id == id } -> pv.remove(context, id)
                            else -> throw NoSuchElementException("No such model or voice.")
                        }
                    }
                    "choose" -> {
                        val v = pv.catalog.firstOrNull { it.id == id } ?: throw NoSuchElementException("No such voice.")
                        com.example.reader.ReadAloud.setVoice(context, v.lang, v.id); pv.changes.value++
                    }
                    "preview" -> {
                        val f = withContext(Dispatchers.IO) { com.example.reader.VoicePreview.render(context, id, b.optString("text")) }
                        return HttpResponse.FileBody(f, "audio/wav", null).header("Cache-Control", "no-store")
                    }
                    else -> throw NoSuchElementException("No such action.")
                }
            } catch (e: IllegalStateException) { throw IllegalArgumentException(e.message ?: "Voice settings failed.") }
        }
        return HttpResponse.json(sm.json(context).toString()).header("Cache-Control", "no-store")
    }

    private fun recJson(r: com.example.reader.Recordings.Info): JSONObject = JSONObject()
        .put("id", r.id).put("started", r.startedAt).put("durationMs", r.durationMs).put("events", r.events)
        .put("size", r.audio.length()).put("language", r.language).put("transcribed", r.transcribed)
        .put("status", com.example.reader.Transcripts.progress.value[r.id]
            ?: com.example.reader.LocalWhisper.state.value.takeIf { it.busy && it.id == r.id }?.status ?: JSONObject.NULL)
        .put("error", com.example.reader.Transcripts.lastError.value[r.id] ?: JSONObject.NULL)

    /** The book's audiobook: list, add a file (raw body, ?name=), stream a file (Range), save the place, delete. */
    private suspend fun audiobookRoute(doc: DocumentEntity, req: HttpRequest, rest: List<String>): HttpResponse {
        val ab = com.example.reader.Audiobooks
        val m = req.method
        return when {
            rest.isEmpty() && m == "GET" -> HttpResponse.json(withContext(Dispatchers.IO) { ab.migrate(context, doc); ab.json(context, doc.id) }.toString())
            rest.isEmpty() && m == "DELETE" -> HttpResponse.json(withContext(Dispatchers.IO) { ab.remove(context, doc, null) }.toString())
            rest == listOf("file") && m == "POST" -> {
                val name = File(req.query["name"].orEmpty()).name.ifBlank { "audio.mp3" }
                require(req.contentLength > 0) { "The file is empty." }
                val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                require(ext in ab.EXTENSIONS || ext == "zip") { "“$name” is not an audio file (MP3, M4B/M4A, AAC, OGG/Opus, FLAC or WAV), nor a DAISY book (.zip)." }
                val tmp = ab.incoming(context)
                try {
                    withContext(Dispatchers.IO) { tmp.outputStream().use { out -> req.body.copyTo(out, 256 * 1024) } }
                    require(tmp.length() == req.contentLength) { "The upload was interrupted." }
                    HttpResponse.json(withContext(Dispatchers.IO) { ab.add(context, doc, tmp, name) }.toString())
                } finally { tmp.delete() }
            }
            rest.size == 2 && rest[0] == "file" && m == "GET" -> {
                val part = ab.files(context, doc.id).getOrNull(rest[1].toIntOrNull() ?: -1) ?: throw NoSuchElementException("No such file")
                val type = when (part.file.extension.lowercase(Locale.ROOT)) { "mp3" -> "audio/mpeg"; "m4a", "m4b", "aac" -> "audio/mp4"; "ogg", "oga", "opus" -> "audio/ogg"; "flac" -> "audio/flac"; "wav" -> "audio/wav"; else -> "application/octet-stream" }
                HttpResponse.FileBody(part.file, type, if (req.query["download"] == "1") part.file.name else null)
            }
            rest.size == 2 && rest[0] == "file" && m == "DELETE" -> HttpResponse.json(withContext(Dispatchers.IO) { ab.remove(context, doc, rest[1].toIntOrNull()) }.toString())
            // Syncing with the text: the book's text, the audio as 16 kHz PCM for Whisper, the transcript while it grows, the map.
            rest == listOf("text") && m == "GET" -> HttpResponse.json(withContext(Dispatchers.IO) {
                if (isPdf(doc)) {
                    val r = configuredRenderer(doc)
                    val units = JSONArray()
                    for (i in 0 until r.pageCount) {
                        val words = r.extractPageTextData(i).words
                        if (words.isNotEmpty()) units.put(JSONObject().put("page", i + 1).put("words", JSONArray(words.map { it.text })))
                    }
                    require(units.length() > 0) { "This PDF has no text to sync with. Run text recognition first (Text tools in the reader)." }
                    JSONObject().put("kind", "pdf").put("units", units)
                } else if (doc.fileType.equals("EPUB", true) || doc.filePath.endsWith(".epub", true)) com.example.reader.AudiobookSync.epubText(doc)
                else throw IllegalArgumentException("Syncing works with PDF and EPUB books.")
            }.toString())
            rest == listOf("pcm") && m == "GET" -> {
                val part = ab.files(context, doc.id).getOrNull(req.query["file"]?.toIntOrNull() ?: -1) ?: throw NoSuchElementException("No such file")
                val from = req.query["from"]?.toLongOrNull() ?: 0L; val len = (req.query["len"]?.toLongOrNull() ?: 300_000L).coerceIn(1000L, 600_000L)
                val bytes = withContext(Dispatchers.IO) { com.example.reader.AudiobookSync.pcmWindow(part.file, from, len) }
                HttpResponse.Bytes(200, "application/octet-stream", bytes).header("Cache-Control", "no-store")
            }
            // Syncing by printed page at once, from a DAISY book's page times and the EPUB's printed pages
            rest == listOf("page-sync") && m == "POST" -> HttpResponse.json(withContext(Dispatchers.IO) { com.example.reader.AudiobookSync.pageSync(context, doc, replace = true) }.toString())
            rest == listOf("transcript") && m == "GET" -> HttpResponse.json(com.example.reader.AudiobookSync.transcript(context, doc.id).toString())
            rest == listOf("transcript") && m == "PUT" -> { com.example.reader.AudiobookSync.saveTranscript(context, doc.id, JSONObject(req.bodyText(64 * 1024 * 1024))); HttpResponse.json("{\"ok\":true}") }
            rest == listOf("transcript") && m == "DELETE" -> { com.example.reader.AudiobookSync.saveTranscript(context, doc.id, JSONObject()); HttpResponse.json("{\"ok\":true}") }
            rest == listOf("sync") && m == "GET" -> {
                val f = com.example.reader.AudiobookSync.map(context, doc) ?: throw NoSuchElementException("No sync map yet.")
                HttpResponse.FileBody(f, "application/json")
            }
            rest == listOf("sync") && m == "POST" -> HttpResponse.json(withContext(Dispatchers.IO) { com.example.reader.AudiobookSync.saveMap(context, doc, JSONObject(req.bodyText(64 * 1024 * 1024))) }.toString())
            // A read-along EPUB (EPUB 3 Media Overlays): what applies, build it here, or ask the computer to build it.
            rest == listOf("export-epub") && m == "GET" -> HttpResponse.json(withContext(Dispatchers.IO) { com.example.reader.AudiobookEpub.info(context, doc) }.toString())
            rest == listOf("export-epub") && m == "POST" -> {
                val b = req.bodyText().takeIf { it.isNotBlank() }?.let { JSONObject(it) } ?: JSONObject()
                val opts = com.example.reader.AudiobookEpub.Options(upgradeToEpub3 = b.optBoolean("upgrade", true), convertAudio = b.optBoolean("convertAudio", true),
                    fixedLayout = b.optBoolean("fixedLayout", false))
                val key = "doc-${doc.id}"
                com.example.reader.ReadAlongNotify.start(context, key, doc.title)
                val r = try {
                    withContext(Dispatchers.IO) {
                        com.example.reader.AudiobookEpub.export(context, doc, opts,
                            progress = { msg -> com.example.reader.ReadAlongNotify.update(context, key, msg) },
                            frac = { f -> com.example.reader.ReadAlongNotify.update(context, key, frac = f) })
                    }.also { com.example.reader.ReadAlongNotify.finish(context, key, it.file) }
                } catch (e: Exception) { com.example.reader.ReadAlongNotify.finish(context, key, null, e.message?.takeIf { it.isNotBlank() } ?: com.example.reader.AudioToM4a.describe(e)); throw e }
                HttpResponse.json(JSONObject().put("name", r.file.name).put("size", r.file.length()).put("sentences", r.sentences).put("placed", r.placed)
                    .put("wholeParagraphs", r.wholeParagraphs).put("upgraded", r.upgraded).put("converted", r.converted).put("pages", r.pages).toString())
            }
            rest == listOf("export-epub", "computer") && m == "POST" -> {
                require(com.example.reader.CompanionStatus.canExport()) { "Marginalia Companion is not on this Wi-Fi, or is too old to build EPUBs. Update it, or build the EPUB here." }
                val b = req.bodyText().takeIf { it.isNotBlank() }?.let { JSONObject(it) } ?: JSONObject()
                val fixed = b.optBoolean("fixedLayout", false)
                require(!fixed || com.example.reader.CompanionStatus.canExportFixed()) { "Marginalia Companion is too old to make fixed pages. Update it, or build the EPUB here." }
                com.example.reader.CompanionRequests.exportEpub(doc, b.optBoolean("upgrade", true), b.optBoolean("convertAudio", true), fixed)
                HttpResponse.json(JSONObject().put("ok", true).put("computer", com.example.reader.CompanionStatus.current()?.computer ?: "the computer").toString())
            }
            // The book's EPUB as it is, for the computer to build the read-along copy from.
            rest == listOf("export-source") && m == "GET" -> {
                val f = File(doc.filePath)
                if (!f.isFile || !f.extension.equals("epub", true)) throw NoSuchElementException("The book has no EPUB.")
                HttpResponse.FileBody(f, "application/epub+zip", f.name)
            }
            rest == listOf("sync-info") && m == "GET" -> HttpResponse.json(com.example.reader.AudiobookSync.info(context, doc).toString())
            rest == listOf("position") && (m == "PUT" || m == "POST") -> {
                val b = JSONObject(req.bodyText())
                val pos = b.optLong("positionMs")
                val playing = com.example.reader.AudiobookPlayer.state.value.let { it.docId == doc.id && it.playing }
                // While the tablet itself is playing, its own place wins.
                if (!playing) {
                    ab.savePosition(context, doc.id, pos, b.optDouble("speed").takeIf { !it.isNaN() })
                    com.example.reader.AudiobookPlayer.positionFromElsewhere(doc.id, pos)
                }
                HttpResponse.json(JSONObject().put("ok", true).put("tabletPlaying", playing).toString())
            }
            else -> throw NoSuchElementException("No such action")
        }
    }

    private suspend fun recordingsRoute(doc: DocumentEntity, req: HttpRequest, rest: List<String>): HttpResponse {
        val settings = ops.repository.getSettings()
        val recs = com.example.reader.Recordings
        if (rest.isEmpty()) {
            val active = recs.active.value?.takeIf { it.docId == doc.id }
            return HttpResponse.json(JSONObject()
                .put("recordings", JSONArray().apply { recs.list(context, doc, settings).forEach { put(recJson(it)) } })
                .put("recording", if (active == null) JSONObject.NULL else JSONObject().put("elapsedMs", active.elapsedMs).put("paused", active.paused))
                .put("online", JSONArray().apply { com.example.reader.Transcripts.onlineProviders(context).forEach { put(JSONObject().put("id", it.name).put("label", it.label)) } })
                .put("offline", com.example.reader.WhisperNative.available)
                .toString()).header("Cache-Control", "no-store")
        }
        val info = recs.find(context, doc, settings, rest[0]) ?: throw NoSuchElementException("No such recording.")
        return recordingActions(doc, info, req, rest.getOrNull(1).orEmpty())
    }

    /** One recording (a book's, or a course session's when [doc] is null): audio, timeline, transcript, transcribe, delete. */
    private suspend fun recordingActions(doc: DocumentEntity?, info: com.example.reader.Recordings.Info, req: HttpRequest, action: String): HttpResponse {
        val recs = com.example.reader.Recordings
        val m = req.method
        return when (action) {
            "audio" -> HttpResponse.FileBody(info.audio, "audio/mp4", if (req.query["download"] == "1") info.audio.name else null)
            "timeline" -> HttpResponse.json(recs.timeline(info).toString())
            "transcript" -> when (m) {
                "POST" -> {
                    val b = JSONObject(req.bodyText(32 * 1024 * 1024))
                    val segs = com.example.reader.Transcripts.parseSegments(b.optJSONArray("segments") ?: JSONArray())
                    com.example.reader.Transcripts.save(context, doc, info, segs, b.optString("language", "auto"), b.optString("engine", "Whisper in the browser"))
                    HttpResponse.json(recJson(recs.info(info.audio) ?: info).toString())
                }
                else -> if (req.query["format"] == "md") {
                    if (!info.transcript.isFile) throw NoSuchElementException("Not transcribed yet.")
                    if (req.query["download"] == "1") HttpResponse.FileBody(info.transcript, "text/markdown; charset=utf-8", info.transcript.name)
                    else HttpResponse.text(200, info.transcript.readText(), "text/markdown; charset=utf-8")
                } else {
                    val f = File(info.audio.parentFile, info.id + ".transcript.json")
                    if (!f.isFile) throw NoSuchElementException("Not transcribed yet.")
                    HttpResponse.json(f.readText())
                }
            }
            "transcribe" -> {
                val b = JSONObject(req.bodyText())
                val lang = b.optString("language", "auto").let { if (it == "no" || it == "en") it else "auto" }
                com.example.reader.Transcripts.clearError(info.id)
                when (b.optString("engine")) {
                    "tablet" -> com.example.reader.LocalWhisper.start(context, doc, info, lang)
                    else -> {
                        val p = runCatching { com.example.reader.AiProvider.valueOf(b.optString("provider")) }.getOrElse { throw IllegalArgumentException("Choose a service.") }
                        com.example.reader.Transcripts.startOnline(context, doc, info, p, lang)
                    }
                }
                HttpResponse.json(recJson(info).toString())
            }
            "" -> if (m == "DELETE") {
                val tl = recs.timeline(info)
                recs.delete(info)
                if (tl.optString("kind") == "session") com.example.reader.CourseSessions.refreshFromTimeline(context, tl)
                HttpResponse.json("{}")
            } else HttpResponse.json(recJson(info).toString())
            else -> throw NoSuchElementException("Unknown address.")
        }
    }

    /**
     * A course session's page: notes per slide, pen marks, recording (on the tablet's microphone) and its recordings.
     *   GET                      everything the page shows
     *   PUT  notes {slide, text} · PUT ink {slide, strokes} · POST slide {slide}
     *   POST record {action: start | stop | pause | resume, slide}
     *   …/recordings/<id>[/audio|timeline|transcript|transcribe]
     */
    private suspend fun sessionRoute(req: HttpRequest, courseId: String, sessionId: String, rest: List<String>): HttpResponse {
        val cs = com.example.reader.CourseSessions
        val recs = com.example.reader.Recordings
        val ref = withContext(Dispatchers.IO) { cs.find(context, courseId, sessionId) } ?: throw NoSuchElementException("No such session.")
        val key = "$courseId/$sessionId"
        val m = req.method
        if (rest.isEmpty() && m == "GET") {
            // Looking does not make the folder; it is made with the first note, pen mark or recording.
            val dir = withContext(Dispatchers.IO) { cs.existing(context, ref) }
            val active = recs.active.value
            val mine = active?.takeIf { it.sessionKey == key }
            return HttpResponse.json(JSONObject()
                    .put("folder", dir?.absolutePath ?: JSONObject.NULL)
                    .put("notes", if (dir == null) JSONObject() else withContext(Dispatchers.IO) { cs.notes(dir) })
                    .put("ink", if (dir == null) JSONObject() else cs.ink(dir))
                    .put("recordings", JSONArray().apply { if (dir != null) recs.listIn(File(dir, "Recordings")).forEach { put(recJson(it)) } })
                    .put("recording", if (mine == null) JSONObject.NULL else JSONObject().put("elapsedMs", mine.elapsedMs).put("paused", mine.paused).put("slide", mine.slide))
                    .put("busyElsewhere", active != null && mine == null)
                    .put("error", recs.error.value.ifBlank { null } ?: JSONObject.NULL)
                    .put("mic", androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                    .put("online", JSONArray().apply { com.example.reader.Transcripts.onlineProviders(context).forEach { put(JSONObject().put("id", it.name).put("label", it.label)) } })
                    .put("offline", com.example.reader.WhisperNative.available)
                    .toString()).header("Cache-Control", "no-store")
        }
        if (rest == listOf("slide") && m == "POST") {
            val slide = JSONObject(req.bodyText()).optInt("slide")
            if (slide > 0) cs.lastSlide[key] = slide
            recs.slide(courseId, sessionId, slide)
            return HttpResponse.json("{\"ok\":true}")
        }
        val dir = cs.folder(context, ref)
        return when {
            rest == listOf("notes") && (m == "PUT" || m == "POST") -> {
                val b = JSONObject(req.bodyText(4 * 1024 * 1024))
                withContext(Dispatchers.IO) {
                    cs.setNote(ref, dir, b.optInt("slide"), b.optString("text"))
                    cs.writeMoc(ref, dir, cs.docTitles(context, ref))
                }
                HttpResponse.json("{\"ok\":true}")
            }
            rest == listOf("ink") && (m == "PUT" || m == "POST") -> {
                val b = JSONObject(req.bodyText(8 * 1024 * 1024))
                val slide = b.optInt("slide"); require(slide in 1..2000) { "Bad slide number." }
                withContext(Dispatchers.IO) { cs.setInk(dir, slide, b.optJSONArray("strokes") ?: JSONArray()) }
                HttpResponse.json("{\"ok\":true}")
            }
            rest == listOf("moc") && m == "POST" -> {
                withContext(Dispatchers.IO) { cs.writeMoc(ref, dir, cs.docTitles(context, ref)) }
                HttpResponse.json("{\"ok\":true}")
            }
            rest == listOf("record") && m == "POST" -> {
                val b = JSONObject(req.bodyText())
                val active = recs.active.value
                when (b.optString("action")) {
                    "start" -> {
                        require(active == null) { if (active?.sessionKey == key) "Already recording." else "The tablet is already recording something else (${active?.title}). Stop that first." }
                        require(androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                            "The app may not use the tablet's microphone yet. Open the session on the tablet and press Record there once to allow it."
                        }
                        recs.error.value = ""
                        try { recs.startSession(context, courseId, sessionId, b.optInt("slide", 1)) }
                        catch (e: Exception) { throw IllegalStateException("The tablet could not start recording (${e.javaClass.simpleName}). Bring Marginalia to the front on the tablet and try again.") }
                    }
                    "stop" -> if (active?.sessionKey == key) recs.stop(context)
                    "pause" -> if (active?.sessionKey == key) recs.pause(context)
                    "resume" -> if (active?.sessionKey == key) recs.resume(context)
                    else -> throw IllegalArgumentException("Unknown action.")
                }
                HttpResponse.json("{\"ok\":true}")
            }
            rest.firstOrNull() == "recordings" && rest.size >= 2 -> {
                val info = recs.listIn(cs.recordingsDir(dir)).firstOrNull { it.id == rest[1] } ?: throw NoSuchElementException("No such recording.")
                recordingActions(null, info, req, rest.getOrNull(2).orEmpty())
            }
            else -> throw NoSuchElementException("No such action")
        }
    }

    private suspend fun setAsPreview(doc: DocumentEntity, b: JSONObject): JSONObject {
        BibStore.init(context)
        val text = b.optString("text")
        val page = setAsPage(doc, b)
        val chapterTitle = b.optString("chapter")
        val isBook = !doc.category.equals("ARTICLE", true)
        val rec = BibStore.get(doc.id)
        val vol = EditedVolumes.get(context, doc.id)?.takeIf { it.enabled }
        val idx = vol?.let { EditedVolumes.chapterIndexFor(it, page, chapterTitle) } ?: -1
        val c = vol?.chapters?.getOrNull(idx)
        val fields = JSONArray()
        BibField.entries.filter { it != BibField.CITEKEY }.forEach { f ->
            val v = if (f == BibField.EDITOR) com.example.reader.ChapterAuthorGuesser.nameLine(text) ?: com.example.reader.BibFieldCleaner.clean(f, text)
            else com.example.reader.BibFieldCleaner.clean(f, text)
            fields.put(JSONObject().put("key", f.name).put("label", if (f == BibField.EDITOR && isBook) "Book editor(s)" else f.label).put("value", v).put("current", rec[f]))
        }
        return JSONObject()
            .put("isBook", isBook)
            .put("page", page)
            .put("fields", fields)
            .put("tags", JSONArray(com.example.reader.TagSplitter.split(text)))
            .put("bookTags", doc.tags)
            .put("bookAuthor", doc.author)
            .put("bookAbstract", doc.summary)
            .put("chapter", if (c == null) JSONObject.NULL else JSONObject()
                .put("title", c.title).put("label", c.label).put("authors", c.authors).put("abstract", c.abstract).put("tags", c.tags)
                .put("authorsAdd", c.authorSource == "user" && c.authors.isNotBlank()))
            .put("chapterHint", chapterTitle)
            .put("guess", JSONObject()
                .put("title", text.replace(Regex("\\s+"), " ").trim().trimEnd('.'))
                .put("author", com.example.reader.ChapterAuthorGuesser.nameLine(text) ?: text.trim().removePrefix("by ").trim())
                .put("abstract", text.replace(Regex("\\s+"), " ").trim()))
    }

    private suspend fun setAs(doc: DocumentEntity, b: JSONObject): JSONObject {
        BibStore.init(context)
        val target = b.optString("target")
        val value = b.optString("value").trim()
        require(value.isNotBlank()) { "Nothing to save." }
        val page = setAsPage(doc, b)
        val chapterTitle = b.optString("chapter")
        val msg = when {
            target == "chapter:new" -> EditedVolumes.startChapterAt(context, doc, page, value)
            target == "author" -> {
                val clean = value.replace(Regex("[ \\t]+"), " ")
                val fresh = db.documentDao().getDocumentById(doc.id) ?: doc
                val add = b.optString("mode") == "add" && fresh.author.isNotBlank()
                db.documentDao().updateAuthor(doc.id, if (add) com.example.reader.People.add(fresh.author, clean) else com.example.reader.People.join(com.example.reader.People.split(clean)).ifBlank { clean.trim() })
                if (add) "Author added" else if (doc.category.equals("ARTICLE", true)) "Author saved" else "Author of the book saved"
            }
            target == "abstract" -> {
                db.documentDao().updateSummary(doc.id, value.replace(Regex("\\s+"), " ").removePrefix("Abstract").trimStart(':', '.', ' ', '—', '–'))
                "Abstract saved"
            }
            target.startsWith("chapter:") -> EditedVolumes.setChapterField(context, doc, page, chapterTitle, target.removePrefix("chapter:"), value)
            target == "tags" -> {
                val chosen = com.example.reader.TagSplitter.split(value)
                val fresh = db.documentDao().getDocumentById(doc.id) ?: doc
                val merged = (com.example.reader.NoteSuggestionEngine.parseTagsList(fresh.tags) + chosen).distinctBy { it.lowercase(Locale.ROOT) }
                db.documentDao().updateTags(doc.id, merged.joinToString(", "))
                "${chosen.size} tag${if (chosen.size == 1) "" else "s"} added to the book"
            }
            target == "EDITOR" -> {
                val existing = BibStore.get(doc.id)[BibField.EDITOR]
                val names = value.split(';').map { it.trim() }.filter { it.isNotBlank() }
                val merged = (existing.split(';').map { it.trim() }.filter { it.isNotBlank() } + names).distinctBy { it.lowercase(Locale.ROOT) }
                BibStore.set(doc.id, BibField.EDITOR, merged.joinToString("; "))
                if (existing.isBlank()) "Book editor saved" else "Editor added"
            }
            else -> {
                val f = runCatching { BibField.valueOf(target) }.getOrElse { throw IllegalArgumentException("Unknown field.") }
                val v = if (f == BibField.DOI) com.example.reader.BibFieldCleaner.clean(BibField.DOI, value).ifBlank { value } else value
                BibStore.set(doc.id, f, v)
                "${f.label} saved"
            }
        }
        return JSONObject().put("message", msg)
    }

    /** One chapter of an edited volume as a citable book section (GET doc/{id}/chapter?index=i). */
    private fun chapterRoute(doc: DocumentEntity, req: HttpRequest): HttpResponse {
        val vol = EditedVolumes.get(context, doc.id) ?: throw NoSuchElementException("This book has no chapter list.")
        val i = req.query["index"]?.toIntOrNull() ?: throw IllegalArgumentException("Which chapter?")
        require(i in vol.chapters.indices) { "No such chapter." }
        BibStore.init(context)
        val (cdoc, _) = EditedVolumes.chapterAsDocument(doc, vol, i)
        val c = vol.chapters[i]
        return HttpResponse.json(JSONObject()
            .put("index", i)
            .put("title", c.title)
            .put("authors", c.authors)
            .put("printedPages", c.printedPages)
            .put("doi", c.doi)
            .put("bookTitle", doc.title)
            .put("editors", EditedVolumes.editors(doc))
            .put("bib", bibJson(cdoc)).toString())
    }

    // ------------------------------------------------------------------------------- covers & PDF helpers

    private suspend fun cover(doc: DocumentEntity): HttpResponse {
        val direct = doc.coverUri?.let { File(it) }?.takeIf { it.isFile && it.length() > 0 }
        val f = direct ?: runCatching { MarkdownExporter.resolveOrGenerateCoverFile(context, doc, ops.repository.getSettings()) }.getOrNull()
        if (f == null || !f.isFile) throw NoSuchElementException("No cover.")
        return HttpResponse.FileBody(f, MiniHttpServer.mimeFor(f.name).let { if (it == "application/octet-stream") "image/jpeg" else it })
            .header("Cache-Control", "private, max-age=86400")
    }

    private val rendererTimes = HashMap<Long, Long>()

    private fun renderer(doc: DocumentEntity): PdfDocumentRenderer = synchronized(renderers) {
        val mtime = File(doc.filePath).lastModified()
        renderers[doc.id]?.let { r -> if (rendererTimes[doc.id] == mtime) return r; runCatching { renderers.remove(doc.id)?.close() } }
        rendererTimes[doc.id] = mtime
        while (renderers.size >= 2) { val k = renderers.keys.first(); runCatching { renderers.remove(k)?.close() } }
        PdfDocumentRenderer(File(doc.filePath), context).also { renderers[doc.id] = it }
    }

    /**
     * The page number printed on a PDF page. When it cannot be read off the page itself, it is
     * worked out from a nearby page whose number can be read, and failing that from the item's
     * Pages field (an article of pages 182–220 in a file with two cover sheets in front).
     */
    private fun printedLabel(doc: DocumentEntity, page: Int): String = runCatching {
        // Numbers laid down by the reader for this document come first.
        com.example.reader.PageNumbering.label(context, doc.id, page)?.let { return@runCatching it }
        val r = renderer(doc)
        fun read(p: Int) = runCatching { r.extractPageTextData((p - 1).coerceAtLeast(0)).printedPageLabel.trim() }.getOrDefault("")
        val own = read(page)
        if (own.isNotBlank()) return@runCatching own
        val count = r.pageCount
        for (d in 1..4) for (q in listOf(page - d, page + d)) {
            if (q !in 1..count) continue
            val near = read(q).toIntOrNull() ?: continue
            val v = near + (page - q)
            if (v > 0) return@runCatching v.toString()
        }
        val m = Regex("^(\\d+)\\s*[-–—]+\\s*(\\d+)$").find(com.example.reader.BibStore.get(doc.id)[com.example.reader.BibField.PAGES].trim())
        if (m != null) {
            val first = m.groupValues[1].toInt(); val last = m.groupValues[2].toInt()
            val lead = count - (last - first + 1)          // sheets in front of the article itself
            if (last >= first && lead in 0..3 && page > lead) return@runCatching (first + page - 1 - lead).toString()
        }
        ""
    }.getOrDefault("")

    /** Books whose page numbers could not be worked out (not tried again until the app restarts). */
    private val noPageLabels = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /** Notes on a PDF saved without a printed page number get one now, where it can be worked out. */
    private suspend fun fillMissingPageLabels(doc: DocumentEntity, notes: List<HighlightEntity>): List<HighlightEntity> {
        if (!doc.fileType.equals("PDF", true) || doc.id in noPageLabels) return notes
        val missing = notes.filter { it.printedPageLabel.isBlank() && it.pageNumber > 0 }.take(40)
        if (missing.isEmpty()) return notes
        val fixed = HashMap<Long, HighlightEntity>()
        for (h in missing) {
            val label = printedLabel(doc, h.pageNumber)
            if (label.isBlank()) { noPageLabels.add(doc.id); break }
            val next = h.copy(printedPageLabel = label)
            runCatching { ops.updateHighlight(next) }.onSuccess { fixed[h.id] = next }
        }
        return if (fixed.isEmpty()) notes else notes.map { fixed[it.id] ?: it }
    }

    /** "Pages 1–20" and the like are stand-ins for a missing table of contents, not chapters. */
    private val madeUpChapter = Regex("^(Pages \\d+\\s*[–-]\\s*\\d+|Page \\d+|Full Document)$")

    private fun pdfChapter(doc: DocumentEntity, page: Int): String = runCatching {
        val count = renderer(doc).pageCount
        PdfChapterHelper.extractOrGenerateChapters(File(doc.filePath), count, doc.chaptersJson)
            .filter { it.pageNumber <= page }.maxByOrNull { it.pageNumber }?.title.orEmpty().let { if (madeUpChapter.matches(it.trim())) "" else it }
    }.getOrDefault("")

    // ------------------------------------------------------------------------------- notes

    private suspend fun addHighlight(doc: DocumentEntity, b: JSONObject): HighlightEntity {
        val text = b.optString("text").trim()
        val color = b.optString("colorHex").ifBlank { "#FFEB3B" }
        if (com.example.reader.ZoteroPlaceholders.isPlaceholder(doc)) {
            // No file to select from: a note of the reader's own, with a quote and page typed in if wanted.
            require(text.isNotBlank() || b.optString("userNotes").isNotBlank() || b.optString("title").isNotBlank()) { "Write the note first." }
            val page = b.optInt("page", 1).coerceAtLeast(1)
            val label = b.optString("pageLabel").trim()
            return ops.addHighlight(
                documentId = doc.id, title = b.optString("title"), highlightedText = text,
                userNotes = b.optString("userNotes"), pageNumber = page, printedPageLabel = label,
                chapterTitle = b.optString("chapter").trim(), colorHex = color, tags = b.optString("tags"),
                paragraphCitation = if (label.isNotBlank()) (if (label.contains('–') || label.contains('-')) "pp. " else "p. ") + label else "",
                pageEquivalent = label
            )
        }
        require(text.isNotBlank()) { "Select some text first." }
        return if (isPdf(doc)) {
            val page = b.optInt("page", 1).coerceAtLeast(1)
            val endPage = b.optInt("endPage", page).coerceAtLeast(page)
            val chapter = b.optString("chapter").ifBlank { pdfChapter(doc, page) }.ifBlank { "Page $page" }
            val laidDown = com.example.reader.PageNumbering.sections(context, doc.id).isNotEmpty()
            val first = if (laidDown) printedLabel(doc, page) else b.optString("printedLabel").ifBlank { printedLabel(doc, page) }
            val last = if (endPage > page) printedLabel(doc, endPage) else ""
            // A quotation over several pages keeps both ends: the printed pages and the pages in the file.
            val printed = if (endPage > page) com.example.reader.PdfQuotePageSpan(page, endPage, first, last).toStoredPrintedPageLabel() else first
            ops.addHighlight(
                documentId = doc.id, title = b.optString("title"), highlightedText = text,
                userNotes = b.optString("userNotes"), pageNumber = page, printedPageLabel = printed,
                chapterTitle = chapter, colorHex = color, tags = b.optString("tags")
            )
        } else {
            val href = b.optString("href")
            val index = runCatching { EpubIndex.of(context, File(doc.filePath)) }.getOrNull()
            // (A note made from a search result knows its position already.)
            val position = if (b.has("position")) b.getInt("position") else if (index != null && href.isNotBlank()) EpubIndex.positionFor(index, href, b.optDouble("progression", 0.0)) else b.optInt("page", 1)
            val chapter = b.optString("chapter").ifBlank { index?.let { EpubIndex.resourceFor(it, href)?.title }.orEmpty() }.ifBlank { "Chapter" }
            val label = b.optString("pageLabel").trim()
            val pPrefix = if (label.contains('–') || label.contains('-')) "pp." else "p."
            val citation = if (label.isNotBlank()) "$chapter, $pPrefix $label" else "$chapter, pos. $position"
            ops.addHighlight(
                documentId = doc.id, title = b.optString("title"), highlightedText = text,
                userNotes = b.optString("userNotes"), pageNumber = position, printedPageLabel = label,
                chapterTitle = chapter, colorHex = color, tags = b.optString("tags"),
                paragraphCitation = citation, pageEquivalent = label, epubCfi = b.optString("cfi")
            )
        }
    }

    // ------------------------------------------------------------------------------- exports

    private suspend fun export(doc: DocumentEntity, kind: String, req: HttpRequest): HttpResponse {
        val settings = ops.repository.getSettings()
        val hls = ops.repository.getHighlightsListForDocument(doc.id)
        val dir = File(context.cacheDir, "exports/web").apply { mkdirs() }
        fun md(name: String, content: String): HttpResponse {
            val f = File(dir, MarkdownExporter.sanitizeFilename(name) + ".md")
            f.writeText(content, Charsets.UTF_8)
            return HttpResponse.FileBody(f, "text/markdown; charset=utf-8", f.name)
        }
        return when (kind) {
            "bundle" -> {
                val r = MarkdownExporter.createCompleteDocumentBundleZip(context, doc, hls, settings)
                HttpResponse.FileBody(r.outputFileOrFolder, "application/zip", r.outputFileOrFolder.name)
            }
            "vault" -> {
                val z = MarkdownExporter.createVaultZip(context, doc, hls, settings)
                HttpResponse.FileBody(z, "application/zip", z.name)
            }
            "moc" -> md(MarkdownExporter.getMocTitle(doc.title, settings), MarkdownExporter.generateMocMarkdown(doc, hls, settings))
            "notes" -> md("${doc.title} – notes", MarkdownExporter.generateUnifiedObsidianBookMarkdown(doc, hls, settings))
            "folder" -> {
                val z = com.example.reader.FolderBookExporter.export(context, doc.id)
                HttpResponse.FileBody(z, "application/zip", z.name)
            }
            "clean-text" -> {
                require(isPdf(doc)) { "Only PDFs have a text layer to export." }
                val r = configuredRenderer(doc)
                val pagesText = (0 until r.pageCount.coerceAtLeast(1)).map { (it + 1) to r.extractPageTextData(it).fullText }
                val f = com.example.reader.PdfPageDiagnosticsAndOcrEngine.exportCleanExtractedTextFile(context, doc.title, pagesText)
                HttpResponse.FileBody(f, "text/plain; charset=utf-8", MarkdownExporter.sanitizeFilename(doc.title).ifBlank { "document" } + " – text.txt")
            }
            "searchable-pdf" -> {
                require(isPdf(doc)) { "Only PDFs can be exported as a searchable PDF." }
                val r = configuredRenderer(doc)
                val f = com.example.reader.PdfPageDiagnosticsAndOcrEngine.exportSearchablePdfWithCorrectedTextLayer(
                    context, r, doc.title, r.documentExtractionMode, r.pageExtractionOverrides, r.getManualPageTextEdits())
                HttpResponse.FileBody(f, "application/pdf", MarkdownExporter.sanitizeFilename(doc.title).ifBlank { "document" } + " – searchable.pdf")
            }
            "ris" -> {
                val f = File(dir, "${MarkdownExporter.sanitizeFilename(doc.title).ifBlank { "reference" }}.ris")
                f.writeText(com.example.reader.Ris.export(doc, BibStore.get(doc.id)), Charsets.UTF_8)
                HttpResponse.FileBody(f, "application/x-research-info-systems; charset=utf-8", f.name)
            }
            "bib" -> {
                val rec = BibStore.get(doc.id)
                val f = File(dir, "${Citations.citeKey(doc, rec).ifBlank { "reference" }}.bib")
                f.writeText(Citations.bibtex(doc, rec), Charsets.UTF_8)
                HttpResponse.FileBody(f, "application/x-bibtex; charset=utf-8", f.name)
            }
            "note" -> {
                val h = hls.firstOrNull { it.id == req.query["id"]?.toLongOrNull() } ?: throw NoSuchElementException("No such note.")
                md(h.title, MarkdownExporter.generateHighlightMarkdown(h, doc, settings))
            }
            "chapter" -> {
                val vol = EditedVolumes.get(context, doc.id) ?: throw NoSuchElementException("This book has no chapter list.")
                val i = req.query["index"]?.toIntOrNull() ?: throw IllegalArgumentException("Which chapter?")
                require(i in vol.chapters.indices) { "No such chapter." }
                BibStore.init(context)
                val (cdoc, crec) = EditedVolumes.chapterAsDocument(doc, vol, i)
                val base = MarkdownExporter.sanitizeFilename(EditedVolumes.exportFileName(doc, vol, i).substringBeforeLast('.')).ifBlank { "chapter" }
                when (req.query["format"].orEmpty()) {
                    "pdf" -> {
                        val f = File(dir, "$base.pdf")
                        if (isPdf(doc)) ChapterExporter.extractPdfPages(context, File(doc.filePath), vol.chapters[i].startPage, EditedVolumes.endPageOf(vol.chapters, i, vol.totalPages), f)
                        else ChapterExporter.renderEpubChapterPdf(context, doc, vol, i, f)
                        HttpResponse.FileBody(f, "application/pdf", f.name)
                    }
                    "ris" -> {
                        val f = File(dir, "$base.ris")
                        f.writeText(com.example.reader.Ris.export(cdoc, crec), Charsets.UTF_8)
                        HttpResponse.FileBody(f, "application/x-research-info-systems; charset=utf-8", f.name)
                    }
                    "bib" -> {
                        val f = File(dir, "${Citations.citeKey(cdoc, crec).ifBlank { "chapter" }}.bib")
                        f.writeText(Citations.bibtex(cdoc, crec), Charsets.UTF_8)
                        HttpResponse.FileBody(f, "application/x-bibtex; charset=utf-8", f.name)
                    }
                    "notes" -> {
                        val notes = EditedVolumes.highlightsIn(vol, i, hls)
                        md("${vol.chapters[i].title} – notes", MarkdownExporter.generateUnifiedObsidianBookMarkdown(cdoc, notes, settings))
                    }
                    else -> {
                        val r = ChapterExporter.export(context, doc, vol, i, hls, settings)
                        HttpResponse.FileBody(r.file, "application/zip", r.file.name)
                    }
                }
            }
            else -> throw NoSuchElementException("Unknown export.")
        }
    }

    // ------------------------------------------------------------------------------- full-text search

    private fun hitJson(h: com.example.reader.SearchIndex.Hit) = JSONObject().put("loc", h.loc).put("href", h.href).put("label", h.label)
        .put("snippet", h.snippet).put("start", h.start).put("end", h.end).put("occurrence", h.occurrence)

    private fun noteHitJson(n: com.example.reader.SearchIndex.NoteHit) = JSONObject().put("id", n.note.id).put("docId", n.note.documentId).put("docTitle", n.docTitle)
        .put("title", n.note.title).put("page", n.note.pageNumber).put("label", n.note.printedPageLabel)
        .put("snippet", n.snippet).put("start", n.start).put("end", n.end)

    private fun searchStatusJson(d: DocumentEntity): JSONObject {
        val st = com.example.reader.SearchIndex.status(context, d)
        return JSONObject().put("state", st.state).put("pagesDone", st.pagesDone).put("pagesTotal", st.pagesTotal).put("ocrLeft", st.ocrLeft).put("ocrDone", st.ocrDone)
    }

    private fun progressJson(): JSONObject {
        val p = com.example.reader.SearchIndex.progress.value
        return JSONObject().put("running", p.running).put("done", p.done).put("total", p.total).put("current", p.current).put("currentId", p.currentId)
            .put("phase", p.phase).put("page", p.page).put("pages", p.pages).put("ocrLeft", p.ocrLeft)
    }

    /** /api/search?q=&whole=1 — the text of every book, and the notes. */
    /** The misspellings a fuzzy search also matched, per word (the reader marks them too). */
    private fun variantsJson(q: com.example.reader.SearchIndex.Query) = JSONObject().apply { q.variants.forEach { (k, v) -> put(k, JSONArray(v)) } }

    /** AI search (guided, or by meaning with Gemini or the offline model); runs only when asked. */
    private suspend fun aiSearch(req: HttpRequest): HttpResponse {
        val q = req.query["q"].orEmpty().trim()
        val method = req.query["method"] ?: "guided"
        val docId = req.query["doc"]?.toLongOrNull()
        val filters = searchFilters(req)
        val ans = try {
            withContext(Dispatchers.IO) {
                when (method) {
                    "gemini" -> com.example.reader.AiSearch.semantic(context, q, com.example.reader.AiSearch.GEMINI, docId, filters)
                    "local" -> com.example.reader.AiSearch.semantic(context, q, com.example.reader.AiSearch.LOCAL, docId, filters)
                    else -> com.example.reader.AiSearch.guided(context, q, docId, filters)
                }
            }
        } catch (e: IllegalStateException) { return HttpResponse.error(400, e.message ?: "AI search failed") }
          catch (e: IllegalArgumentException) { return HttpResponse.error(400, e.message ?: "AI search failed") }
        val docs = HashMap<Long, JSONObject?>()
        val arr = JSONArray()
        for (r in ans.results) {
            val dj = docs.getOrPut(r.docId) { db.documentDao().getDocumentById(r.docId)?.let { docJson(it, 0) } } ?: continue
            arr.put(JSONObject().put("doc", dj).put("loc", r.loc).put("href", r.href).put("label", r.label).put("snippet", r.snippet)
                .put("start", r.start).put("end", r.end).put("score", r.score.toDouble()).put("why", r.why))
        }
        return HttpResponse.json(JSONObject().put("q", q).put("method", method).put("results", arr).put("terms", JSONArray(ans.terms)).put("note", ans.note).toString())
    }

    /** The filter buttons of the search page. */
    private fun searchFilters(req: HttpRequest) = com.example.reader.SearchIndex.Filters(
        author = req.query["fauthor"].orEmpty(), tag = req.query["ftag"].orEmpty(), type = req.query["ftype"].orEmpty().uppercase(),
        yearFrom = req.query["yfrom"]?.toIntOrNull(), yearTo = req.query["yto"]?.toIntOrNull(), hasNotes = req.query["fnotes"] == "1")

    private suspend fun searchAll(req: HttpRequest): HttpResponse {
        val q = req.query["q"].orEmpty()
        val whole = req.query["whole"] == "1"
        val exact = req.query["mode"] == "exact"
        val pq = withContext(Dispatchers.IO) { com.example.reader.SearchIndex.prepare(context, q, whole, exact, req.query["typos"] == "1", searchFilters(req)) }
        val per = (req.query["per"]?.toIntOrNull() ?: 5).coerceIn(1, 100)
        val books = withContext(Dispatchers.IO) { com.example.reader.SearchIndex.search(context, q, whole, perBook = per, exact = exact, prepared = pq) }
        val notes = com.example.reader.SearchIndex.searchNotes(context, q, whole, limit = 100, exact = exact, prepared = pq)
        com.example.reader.SearchIndex.kick(context)
        return HttpResponse.json(JSONObject().put("q", q).put("variants", variantsJson(pq)).put("query", pq.toJson())
            .put("indexing", progressJson())
            .put("books", JSONArray().apply {
                books.take(200).forEach { (id, r) ->
                    val d = db.documentDao().getDocumentById(id) ?: return@forEach
                    put(JSONObject().put("doc", docJson(d, 0)).put("count", r.first).put("hits", JSONArray().apply { r.second.forEach { put(hitJson(it)) } }))
                }
            })
            .put("notes", JSONArray().apply { notes.forEach { put(noteHitJson(it)) } }).toString())
    }

    // ------------------------------------------------------------------------------- several items at once

    private suspend fun bulk(req: HttpRequest, what: String): HttpResponse {
        val B = com.example.reader.BulkActions
        val body = if (req.method == "POST") JSONObject(req.bodyText()) else JSONObject()
        val ids: List<Long> = body.optJSONArray("ids")?.let { a -> (0 until a.length()).map { a.getLong(it) } }
            ?: req.query["ids"].orEmpty().split(',').mapNotNull { it.trim().toLongOrNull() }
        require(ids.isNotEmpty()) { "Select some items first." }
        val docs = B.docs(context, ids)
        fun msg(r: com.example.reader.BulkActions.Result) = HttpResponse.json(JSONObject().put("message", r.message).put("done", r.done).put("skipped", r.skipped).put("details", JSONArray(r.details)).toString())
        return when (what) {
            "files" -> { val (f, _) = B.filesZip(context, docs); HttpResponse.FileBody(f, "application/zip", f.name) }
            "notes" -> { val (f, _) = B.notesZip(context, docs); HttpResponse.FileBody(f, "application/zip", f.name) }
            "bib" -> {
                val ris = req.query["format"] == "ris"
                val f = B.bibFile(context, docs, if (ris) "ris" else "bib")
                HttpResponse.FileBody(f, if (ris) "application/x-research-info-systems; charset=utf-8" else "application/x-bibtex; charset=utf-8", f.name)
            }
            "refs" -> {
                val style = runCatching { CitationStyle.valueOf(body.optString("style")) }.getOrNull() ?: Citations.defaultStyle(context)
                val text = if (body.optString("kind") == "keys") B.citeKeys(docs) else B.references(docs, style)
                HttpResponse.json(JSONObject().put("text", text).put("style", style.label).toString())
            }
            "tags" -> {
                fun list(n: String) = body.optJSONArray(n)?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
                msg(B.tags(context, docs, list("add"), list("remove")))
            }
            "category" -> msg(B.category(context, docs, if (body.optString("category").equals("ARTICLE", true)) "ARTICLE" else "BOOK"))
            "folder" -> msg(B.addToFolder(context, body.getLong("folder"), docs))
            "delete" -> msg(B.delete(context, docs))
            "zotero-add" -> msg(B.zoteroAdd(context, docs))
            "lookup" -> msg(B.lookup(context, docs))
            "zotero-check" -> HttpResponse.json(JSONObject().put("items", JSONArray().apply {
                B.zoteroCheck(context, docs).forEach { c ->
                    put(JSONObject().put("id", c.doc.id).put("title", c.doc.title).put("linked", c.key != null).put("key", c.key ?: "").put("differences", JSONArray(c.differences)))
                }
            }).toString())
            else -> throw NoSuchElementException("Unknown address.")
        }
    }

    // ------------------------------------------------------------------------------- physical books

    /**
     * A physical book's pages: GET the place and pages; PUT the place; POST pages (a photo from the phone);
     * pages/<id>/photo (?w= for a small copy) and /words; POST pending/<id> (the decision on a page taken
     * before); PATCH or DELETE pages/<id> (its printed number, or taking it out).
     */
    private suspend fun physicalRoute(req: HttpRequest, doc: DocumentEntity, rest: List<String>): HttpResponse {
        val P = com.example.reader.PhysicalBooks
        val m = req.method
        val r0 = rest.getOrNull(0).orEmpty()
        return when {
            r0 == "" && m == "GET" -> HttpResponse.json(P.json(doc).toString()).header("Cache-Control", "no-store")
            r0 == "" && (m == "PUT" || m == "PATCH") -> {
                val b = JSONObject(req.bodyText())
                P.setLocation(context, doc, com.example.reader.PhysicalBooks.Location.of(b.optJSONObject("location") ?: b))
                HttpResponse.json(P.json(doc).toString())
            }
            r0 == "pages" && rest.size == 1 && m == "POST" -> {
                val b = JSONObject(req.bodyText(48 * 1024 * 1024))
                val jpeg = android.util.Base64.decode(b.getString("photo"), android.util.Base64.DEFAULT)
                val r = P.addPage(context, doc, jpeg, b.optString("printed"), b.optJSONArray("words") ?: JSONArray(),
                    b.optInt("w"), b.optInt("h"), b.optLong("capturedAt"), b.optString("captureId"), b.optString("mode", "ask"))
                val out = when (r) {
                    is com.example.reader.PhysicalBooks.AddResult.Added -> JSONObject().put("result", if (r.replaced != null) "replaced" else "added").put("page", r.page.toJson())
                    is com.example.reader.PhysicalBooks.AddResult.NeedsDecision -> JSONObject().put("result", "pending").put("page", r.pending.toJson()).put("existing", r.existing.toJson())
                    is com.example.reader.PhysicalBooks.AddResult.AlreadyHad -> JSONObject().put("result", "had").put("pageId", r.pageId)
                }
                HttpResponse.json(out.put("book", P.json(doc)).toString(), 201)
            }
            r0 == "pages" && rest.size >= 3 && rest[2] == "photo" && m == "GET" -> {
                val w = req.query["w"]?.toIntOrNull()
                val f = (if (w != null) P.thumbnail(doc, rest[1], w.coerceIn(120, 1200)) else P.photo(doc, rest[1])) ?: throw NoSuchElementException("No such page.")
                HttpResponse.FileBody(f, "image/jpeg").header("Cache-Control", "private, max-age=86400")
            }
            r0 == "pages" && rest.size >= 3 && rest[2] == "words" && m == "GET" -> HttpResponse.json(P.words(doc, rest[1]).toString())
            r0 == "pages" && rest.size == 2 && m == "PATCH" -> {
                P.renumber(context, doc, rest[1], JSONObject(req.bodyText()).optString("printed"))
                HttpResponse.json(P.json(doc).toString())
            }
            r0 == "pages" && rest.size == 2 && m == "DELETE" -> { P.removePage(context, doc, rest[1]); HttpResponse.json(P.json(doc).toString()) }
            r0 == "pending" && rest.size == 2 && m == "POST" -> {
                val b = JSONObject(req.bodyText())
                P.resolve(context, doc, rest[1], b.optString("action"), b.optString("printed"))
                HttpResponse.json(P.json(doc).toString())
            }
            else -> throw NoSuchElementException("Unknown address.")
        }
    }

    // ------------------------------------------------------------------------------- uploads

    private suspend fun upload(req: HttpRequest): HttpResponse {
        val name = File(req.query["name"].orEmpty()).name.ifBlank { "document" }
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        require(ext in LibraryImporter.supportedExtensions) { "“$name” is not a PDF, EPUB, DAISY (.zip), HTML, Markdown or text file." }
        require(req.contentLength > 0) { "The file is empty." }
        val free = context.cacheDir.usableSpace
        require(free <= 0 || req.contentLength < free - 50L * 1024 * 1024) { "Not enough free space on the tablet." }
        val tmpDir = File(context.cacheDir, "web-uploads").apply { mkdirs() }
        val tmp = File(tmpDir, "${System.nanoTime()}.$ext")
        try {
            tmp.outputStream().use { out -> req.body.copyTo(out, 256 * 1024) }
            require(tmp.length() == req.contentLength) { "The upload was interrupted." }
            // From a paired phone: an item it made itself (a dispatch) keeps its ID and the day it was added,
            // so its notes sync and its seven days count from when it was saved there. Sent twice: the first one.
            val phoneUuid = req.query["uuid"].orEmpty().trim()
            if (phoneUuid.isNotBlank()) db.documentDao().getDocumentByUuid(phoneUuid)?.let { return HttpResponse.json(docJson(it, 0).toString(), 200) }
            var doc = LibraryImporter.import(context, ops, tmp, name, req.query["category"].orEmpty())
            if (phoneUuid.isNotBlank()) {
                db.documentDao().setUuid(doc.id, phoneUuid)
                val added = req.query["added"]?.toLongOrNull()?.takeIf { it in 1..System.currentTimeMillis() + 60_000 }
                db.documentDao().getDocumentById(doc.id)?.let { cur -> doc = if (added != null) cur.copy(dateAdded = added).also { db.documentDao().updateDocument(it) } else cur }
            }
            BibStore.seedFromFile(doc)
            req.query["folder"]?.toLongOrNull()?.let { fid -> FolderBooks.addParts(context, fid, listOf(doc.id)) }
            // Looks like an item already in the library (another edition or format)? Offer to attach it there.
            val like = runCatching { com.example.reader.ItemFiles.lookalike(context, doc) }.getOrNull()
            return HttpResponse.json(docJson(doc, 0).apply { if (like != null && req.query["folder"] == null && !com.example.reader.Dispatches.isDispatch(doc)) put("lookalike", JSONObject().put("id", like.id).put("title", like.title).put("fileType", like.fileType)) }.toString(), 201)
        } finally {
            tmp.delete()
        }
    }

    companion object {
        const val COOKIE = "ml_session"
    }
}
