package com.example.reader

import android.content.Context
import com.example.data.StorageManager
import com.example.data.local.AppDatabase
import com.example.data.local.SettingsEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * A course session's own page: the lecture slides, a note for each slide, pen marks, recordings and their
 * transcripts. The files are what counts, so they reach the Obsidian vault and other devices by Syncthing:
 *
 *   <library>/Courses/<course code>/Lectures/<n>. <topic>/    (Seminars/, Workshops/… by kind; see CourseVault)
 *     .session.json                           which session this folder belongs to (found again after renaming)
 *     "<n>. <topic>.md"                       the lecture's overview: details, reading bases, links to every slide note and recording
 *     "<code> <date> – Slide 03.md"           one note per slide (front matter + your text; edit it in Obsidian too)
 *     .ink.json                               pen strokes per slide
 *     Recordings/                             audio, timeline (with slide changes) and transcript, as for books
 *
 * The slides themselves are not copied: the session refers to a presentation or a library PDF (in courses.json).
 */
object CourseSessions {
    private val lock = Any()

    /** The slide each open session page shows ("<course>/<session>" → 1-based), so a recording started on the tablet begins there. */
    val lastSlide = java.util.concurrent.ConcurrentHashMap<String, Int>()

    class Ref(val course: JSONObject, val session: JSONObject) {
        val courseId: String get() = course.optString("id")
        val sessionId: String get() = session.optString("id")
        val code: String get() = course.optString("code").ifBlank { course.optString("title") }.ifBlank { "Course" }.trim()
        val day: String get() = session.optString("date").ifBlank { session.optString("week").takeIf { it.isNotBlank() }?.let { "week $it" } ?: "" }
        val topic: String get() = session.optString("topic").ifBlank { session.optString("kind").ifBlank { "Lecture" } }.trim()
        /** "SAMPOL390 2026-11-25": the start of every file name, so names stay unique in the vault. */
        val base: String get() = MarkdownExporter.sanitizeFilename(listOf(code, day).filter { it.isNotBlank() }.joinToString(" ")).take(80)
    }

    fun find(context: Context, courseId: String, sessionId: String): Ref? {
        var out: Ref? = null
        Courses.forEachCourse(Courses.data(context)) { c ->
            if (out != null || c.optString("id") != courseId) return@forEachCourse
            val ss = c.optJSONArray("sessions") ?: return@forEachCourse
            for (i in 0 until ss.length()) ss.optJSONObject(i)?.takeIf { it.optString("id") == sessionId }?.let { out = Ref(c, it) }
        }
        return out
    }

    internal suspend fun coursesRoot(context: Context): File {
        val s = AppDatabase.getInstance(context).settingsDao().getSettingsSnapshot() ?: SettingsEntity()
        return File(StorageManager.getRootDirectory(context, s.customStoragePath, s.storageLocationType), "Courses").apply { mkdirs() }
    }

    /** The session's folder: found by its marker file (so renaming the course or topic keeps it), else made. */
    suspend fun folder(context: Context, ref: Ref): File {
        val root = coursesRoot(context)
        synchronized(lock) {
            val want = CourseVault.lectureDir(root, ref)
            existingIn(root, ref)?.let { have ->
                // An older folder (the layout before lectures had folders of their own, or the topic or number changed): moved into place.
                if (want != null && have.canonicalPath != want.canonicalPath && !want.exists()) {
                    want.parentFile?.mkdirs()
                    if (have.renameTo(want)) return want
                }
                return have
            }
            if (want != null) {
                want.mkdirs()
                File(want, ".session.json").writeText(JSONObject().put("course", ref.courseId).put("session", ref.sessionId).put("made", System.currentTimeMillis()).toString())
                return want
            }
            val courseDir = File(root, MarkdownExporter.sanitizeFilename(ref.code).take(60))
            val name = MarkdownExporter.sanitizeFilename(listOf(ref.day, ref.session.optString("kind").ifBlank { "Lecture" }).filter { it.isNotBlank() }.joinToString(" ") + " – " + ref.topic).take(100)
            var dir = File(courseDir, name)
            var n = 2
            while (dir.exists()) { dir = File(courseDir, "$name ($n)"); n++ }
            dir.mkdirs()
            File(dir, ".session.json").writeText(JSONObject().put("course", ref.courseId).put("session", ref.sessionId).put("made", System.currentTimeMillis()).toString())
            return dir
        }
    }

    /** The session's folder if it has one yet (nothing is made just by looking). */
    suspend fun existing(context: Context, ref: Ref): File? = existingIn(coursesRoot(context), ref)

    private fun existingIn(root: File, ref: Ref): File? {
        fun mine(dir: File): Boolean { val m = File(dir, ".session.json"); return m.isFile && runCatching { JSONObject(m.readText()).optString("session") }.getOrNull() == ref.sessionId }
        val dirs = { f: File -> (f.listFiles() ?: emptyArray()).filter { it.isDirectory } }
        dirs(root).forEach { course ->
            dirs(course).forEach { dir ->
                if (mine(dir)) return dir
                // Courses/<code>/Lectures/<n>. <topic>
                if (!File(dir, ".session.json").isFile) dirs(dir).forEach { inner -> if (mine(inner)) return inner }
            }
        }
        return null
    }

    /** The library folder (the one that holds Courses/, Authors/…) a session folder is in. */
    private fun libraryRootOf(dir: File): File? {
        var f: File? = dir
        while (f != null && f.name != "Courses") f = f.parentFile
        return f?.parentFile
    }

    fun recordingsDir(dir: File) = File(dir, "Recordings").apply { mkdirs() }

    // ------------------------------------------------------------------------ notes per slide

    /** Front matter keys and the body of a Markdown file. */
    private fun split(text: String): Pair<Map<String, String>, String> {
        if (!text.startsWith("---")) return emptyMap<String, String>() to text
        val end = text.indexOf("\n---", 3)
        if (end < 0) return emptyMap<String, String>() to text
        val fm = text.substring(3, end).lines().mapNotNull { l ->
            val k = l.substringBefore(':', "").trim(); if (k.isBlank() || l.startsWith(" ")) null else k to l.substringAfter(':').trim().trim('"')
        }.toMap()
        return fm to text.substring(end + 4).trimStart('\n').removePrefix("\n")
    }

    private fun markdownFiles(dir: File) = (dir.listFiles() ?: emptyArray()).filter { it.isFile && it.extension.equals("md", true) }

    /** Slide number → (file, note text). A slide note is any note in the folder whose front matter has "slide:". */
    private fun slideFiles(dir: File): Map<Int, Pair<File, String>> {
        val out = HashMap<Int, Pair<File, String>>()
        markdownFiles(dir).forEach { f ->
            val (fm, body) = runCatching { split(f.readText()) }.getOrNull() ?: return@forEach
            val n = fm["slide"]?.toIntOrNull() ?: return@forEach
            out[n] = f to body.trim()
        }
        return out
    }

    fun notes(dir: File): JSONObject = JSONObject().apply { slideFiles(dir).forEach { (n, p) -> put(n.toString(), p.second) } }

    /** Saves the note on [slide] (1-based) as its own file; an empty note removes the file. */
    fun setNote(ref: Ref, dir: File, slide: Int, text: String) {
        require(slide in 1..2000) { "Bad slide number." }
        synchronized(lock) {
            val existing = slideFiles(dir)[slide]?.first
            if (text.isBlank()) { existing?.delete(); return }
            val f = existing ?: File(dir, MarkdownExporter.sanitizeFilename("${ref.base} – Slide ${slide.toString().padStart(2, '0')}") + ".md")
            val sb = StringBuilder("---\n")
            sb.append("title: \"").append(esc("${ref.topic} – slide $slide")).append("\"\n")
            sb.append("slide: ").append(slide).append('\n')
            sb.append("marginalia-session: ").append(ref.sessionId).append('\n')
            sb.append("course: \"").append(esc(ref.code)).append("\"\n")
            if (ref.session.optString("date").isNotBlank()) sb.append("date: ").append(ref.session.optString("date")).append('\n')
            sb.append("Lecture: \"").append(CourseVault.lectureLink(ref) ?: "[[${mocName(ref)}]]").append("\"\n")
            sb.append("tags:\n  - Lecture-note\n  - ").append(CourseVault.vaultTag(ref.course)).append('\n')
            sb.append("---\n\n").append(text.trim()).append('\n')
            f.writeText(sb.toString())
        }
    }

    private fun esc(s: String) = s.replace("\"", "'")

    // ------------------------------------------------------------------------ pen marks

    private fun inkFile(dir: File) = File(dir, ".ink.json")
    fun ink(dir: File): JSONObject = runCatching { JSONObject(inkFile(dir).readText()) }.getOrDefault(JSONObject())
    fun setInk(dir: File, slide: Int, strokes: JSONArray) {
        synchronized(lock) {
            val all = ink(dir)
            if (strokes.length() == 0) all.remove(slide.toString()) else all.put(slide.toString(), strokes)
            val tmp = File(dir, ".ink.json.tmp"); tmp.writeText(all.toString()); if (!tmp.renameTo(inkFile(dir))) { inkFile(dir).writeText(all.toString()); tmp.delete() }
        }
    }

    // ------------------------------------------------------------------------ the session note (MOC)

    private fun mocName(ref: Ref) = CourseVault.lectureName(ref) ?: MarkdownExporter.sanitizeFilename("${ref.base} – ${ref.topic}").take(120)

    /** Writes the session note again: details, readings, slide notes and recordings. Renames it if the topic changed. */
    fun writeMoc(ref: Ref, dir: File, docTitles: Map<Long, String> = emptyMap()) {
        synchronized(lock) {
            val target = File(dir, mocName(ref) + ".md")
            // An older session note of this session under another name (the topic or date changed): replaced.
            // Renamed (not deleted) when there is none yet, so a "# My Notes" section you added comes along.
            markdownFiles(dir).forEach { f -> if (f != target && runCatching { split(f.readText()).first["marginalia-moc"] }.getOrNull() == ref.sessionId) { if (!target.exists()) f.renameTo(target) else f.delete() } }
            // A note of yours with the same name (not written by the app): left alone.
            if (target.isFile && runCatching { split(target.readText()).first["marginalia-moc"] }.getOrNull() == null) return
            val x = ref.session
            val root = libraryRootOf(dir)
            val kindWord = x.optString("kind").trim().ifBlank { "Lecture" }.replaceFirstChar { it.uppercase() }
            val sb = StringBuilder("---\n")
            sb.append("tags:\n  - ").append(Knowledge.yaml(CourseVault.vaultTag(ref.course))).append("\n  - ").append(Knowledge.yaml(kindWord)).append('\n')
            sb.append("type: lecture\n")
            CourseVault.number(ref.course, x).takeIf { it > 0 }?.let { sb.append("Number: ").append(it).append('\n') }
            CourseVault.dateTime(x).takeIf { it.isNotBlank() }?.let { sb.append("Date & Time: ").append(it).append('\n') }
            val lecturers = if (root != null) CourseVault.lecturerLinks(root, CourseVault.splitNames(x.optString("lecturer"))) else emptyList()
            if (lecturers.isEmpty()) sb.append("Lecturer(s): []\n") else { sb.append("Lecturer(s):\n"); lecturers.forEach { sb.append("  - \"").append(it).append("\"\n") } }
            sb.append("Course: \"").append(CourseVault.courseLink(ref.course)).append("\"\n")
            listOf("time" to "Time", "room" to "Room").forEach { (k, label) -> if (x.optString(k).isNotBlank()) sb.append(label).append(": ").append(Knowledge.yaml(x.optString(k).trim())).append('\n') }
            val recs = File(dir, "Recordings").takeIf { it.isDirectory }?.let { Recordings.listIn(it) }.orEmpty().sortedBy { it.startedAt }
            val transcripts = recs.filter { it.transcribed }
            if (transcripts.isNotEmpty()) { sb.append("Transcript:\n"); transcripts.forEach { sb.append("  - \"[[").append(it.transcript.nameWithoutExtension).append("|Transcript]]\"\n") } }
            sb.append("marginalia-moc: ").append(ref.sessionId).append('\n')
            sb.append("---\n\n# ").append(ref.topic).append("\n\n")
            if (x.optString("note").isNotBlank()) sb.append(x.optString("note").trim()).append("\n\n")
            // The readings, as Obsidian bases over the books' and articles' overview notes (see CourseVault).
            sb.append("## Essential reading\n\n```base\nfilters:\n  and:\n    - 'list(note[\"Essential for\"]).contains(this)'\n")
            sb.append("views:\n  - type: table\n    name: Essential reading\n    order:\n      - file.name\n      - PDF\n      - Author(s)\n      - year\n```\n\n")
            sb.append("## Further reading\n\n```base\nfilters:\n  and:\n    - 'list(note[\"Relevant Lecture(s)\"]).contains(this)'\n    - '!list(note[\"Essential for\"]).contains(this)'\n")
            sb.append("views:\n  - type: table\n    name: Further reading\n    order:\n      - file.name\n      - PDF\n      - Author(s)\n      - year\n```\n\n")
            val reads = x.optJSONArray("readings")
            val outside = (0 until (reads?.length() ?: 0)).mapNotNull { reads?.optJSONObject(it) }.filter { r -> r.optLong("docId", 0L).let { it <= 0 || docTitles[it] == null } }
            if (outside.isNotEmpty()) {
                sb.append("## Readings not in the library\n\n")
                outside.forEach { r ->
                    val title = r.optString("text").ifBlank { r.optString("title") }.ifBlank { "(a reading)" }
                    val where = listOf(r.optString("chapter"), r.optString("pages").takeIf { it.isNotBlank() }?.let { "pp. $it" }.orEmpty()).filter { it.isNotBlank() }.joinToString(", ")
                    val opt = r.opt("required").let { it == false || it?.toString() == "optional" }
                    sb.append("- ").append(title).append(if (where.isNotBlank()) " — $where" else "").append(if (opt) " (further reading)" else " (essential)").append('\n')
                }
                sb.append('\n')
            }
            val slides = slideFiles(dir).toSortedMap()
            if (slides.isNotEmpty()) {
                sb.append("## Slide notes\n\n")
                slides.forEach { (n, p) ->
                    val first = p.second.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty().take(100)
                    sb.append("- [[").append(p.first.nameWithoutExtension).append("|Slide ").append(n).append("]]").append(if (first.isNotBlank()) " — $first" else "").append('\n')
                }
                sb.append('\n')
            }
            if (recs.isNotEmpty()) {
                sb.append("## Recordings\n\n")
                recs.forEach { r ->
                    sb.append("- ![[").append(r.audio.name).append("]]").append(" (").append(SpokenComments.clock(r.durationMs)).append(")")
                    if (r.transcribed) sb.append(" · [[").append(r.transcript.nameWithoutExtension).append("|Transcript]]")
                    sb.append('\n')
                }
                sb.append('\n')
            }
            FolderSync.writeKeepingUserSection(target, sb.toString())
            // Slide notes point at the overview under its current name.
            val link = CourseVault.lectureLink(ref)
            if (link != null) slides.values.forEach { (f, _) ->
                runCatching {
                    val t = f.readText()
                    val fixed = t.replace(Regex("(?m)^(?:From Session|Lecture): .*$"), Regex.escapeReplacement("Lecture: \"$link\""))
                    if (fixed != t) f.writeText(fixed)
                }
            }
        }
    }

    suspend fun docTitles(context: Context, ref: Ref): Map<Long, String> {
        val ids = ref.session.optJSONArray("readings")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optLong("docId", 0L)?.takeIf { id -> id > 0 } } }.orEmpty()
        if (ids.isEmpty()) return emptyMap()
        val dao = AppDatabase.getInstance(context).documentDao()
        return ids.mapNotNull { id -> dao.getDocumentById(id)?.let { id to it.title } }.toMap()
    }

    /** The session note after a recording or transcript changed (found from the recording's timeline). */
    suspend fun refreshFromTimeline(context: Context, tl: JSONObject) {
        val ref = find(context, tl.optString("courseId"), tl.optString("sessionId")) ?: return
        val dir = folder(context, ref)
        writeMoc(ref, dir, docTitles(context, ref))
    }

    // ------------------------------------------------------------------------ the transcript, slide by slide

    /** The transcript as Markdown: speech under the slide that was showing when it was said. */
    fun transcriptMarkdown(info: Recordings.Info, tl: JSONObject, segs: List<Transcripts.Segment>, language: String, engine: String, dir: File?, ref: Ref? = null): String {
        val clock = SpokenComments::clock
        val evs = tl.optJSONArray("events")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()
            .filter { it.optString("type") == "slide" || it.optString("type") == "start" }.sortedBy { it.optLong("t") }
        val notes = dir?.let { slideFiles(it) }.orEmpty()
        val started = tl.optLong("started", info.startedAt)
        val sb = StringBuilder("---\n")
        sb.append("title: \"Recording – ").append(esc(tl.optString("documentTitle"))).append(" – ")
            .append(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT).format(java.util.Date(started))).append("\"\n")
        sb.append("marginalia-recording: ").append(info.id).append('\n')
        sb.append("marginalia-session: ").append(tl.optString("sessionId")).append('\n')
        sb.append("date: ").append(java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date(started))).append('\n')
        sb.append("duration: \"").append(clock(tl.optLong("durationMs", info.durationMs))).append("\"\n")
        sb.append("language: ").append(language).append('\n')
        sb.append("transcribed-with: ").append(engine).append('\n')
        ref?.let { CourseVault.lectureLink(it) }?.let { sb.append("Lecture: \"").append(it).append("\"\n") }
        sb.append("tags:\n  - Recording\n  - Lecture\n  - Transcript\n---\n\n")
        sb.append("![[").append(info.audio.name).append("]]\n")
        // Sections start at each slide change; consecutive changes with no speech between them are skipped.
        val bounds = evs.ifEmpty { listOf(JSONObject().put("t", 0).put("type", "start")) }
        var k = 0
        bounds.forEachIndexed { i, e ->
            val next = bounds.getOrNull(i + 1)?.optLong("t") ?: Long.MAX_VALUE
            val mine = ArrayList<Transcripts.Segment>()
            while (k < segs.size && (segs[k].start < next || i == bounds.lastIndex)) { mine += segs[k]; k++ }
            if (mine.isEmpty()) return@forEachIndexed
            val t = e.optLong("t")
            val slide = e.optInt("slide", 0)
            sb.append("\n### [[").append(info.audio.name).append("#t=").append(t / 1000).append('|').append(clock(t)).append("]] ")
            sb.append(if (slide > 0) "Slide $slide" else "Start")
            notes[slide]?.let { sb.append(" · [[").append(it.first.nameWithoutExtension).append("|note]]") }
            sb.append('\n')
            mine.forEach { s -> sb.append(s.text).append('\n') }
        }
        if (segs.isEmpty()) sb.append("\n*No speech was found in this recording.*\n")
        return sb.toString()
    }
}
