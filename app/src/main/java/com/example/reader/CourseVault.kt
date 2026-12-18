package com.example.reader

import android.content.Context
import android.util.Log
import com.example.data.StorageManager
import com.example.data.local.AppDatabase
import com.example.data.local.SettingsEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.io.File

/**
 * Courses in the vault, as notes Obsidian can query (bases) and the app shows its own way:
 *
 *   Courses/<code>/
 *     "<code> <title>.md"                     the course note: code, semester, programme, lecturers, and a base of its lectures
 *     Lectures/                               (Seminars/, Workshops/, Supervision/ for the other kinds)
 *       "<n>. <topic>/"
 *         "<n>. <topic>.md"                   the lecture's overview: number, date and time, lecturers, course, and two bases:
 *                                             Essential reading and Further reading
 *         slide notes, Recordings/ (audio and the transcript, its own file, linked both ways)
 *
 * The course data itself stays in courses.json (kept as it is); these notes are written from it. A book
 * or article read for a lecture gets, in its overview note, "Relevant Lecture(s)" (every lecture it is
 * read for), "Essential for" (the lectures where it is required reading) and the course's tag. A reading
 * listed in Relevant Lecture(s) but not in Essential for is further reading for that lecture.
 */
object CourseVault {
    private const val TAG = "CourseVault"

    /** Changes when courses.json is saved, so the course notes and the book overviews are written again. */
    val version = MutableStateFlow(0)

    @Volatile private var app: Context? = null
    fun init(context: Context) { app = context.applicationContext }

    /** Readings for a book's overview note, without a context at hand (null before [init]). */
    fun readingFor(docId: Long): Reading? = app?.let { readingFor(it, docId) }
    fun allTags(): Set<String> = app?.let { allTags(it) }.orEmpty()

    /** The folder a kind of session goes in; null: no note of its own (exams, deadlines…). */
    fun kindFolder(kind: String): String? = when (kind.trim().lowercase().ifBlank { "lecture" }) {
        "lecture", "guest lecture", "forelesning" -> "Lectures"
        "seminar" -> "Seminars"
        "workshop" -> "Workshops"
        "supervision" -> "Supervision"
        else -> null
    }

    /** The course's tag in the vault: letters and number apart, joined with an underscore (SAMPOL307 → SAMPOL_307). */
    fun vaultTag(c: JSONObject): String {
        val raw = c.optString("code").trim().ifBlank { c.optString("title").trim() }.ifBlank { "course" }
        val m = Regex("^([A-Za-zÆØÅæøåÄÖÜäöü]+)[\\s_-]*(\\d.*)$").find(raw)
        val t = if (m != null) m.groupValues[1] + "_" + m.groupValues[2] else raw
        return t.trim().replace(Regex("\\s+"), "_").replace(Regex("[#,]"), "")
    }

    fun courseDirName(c: JSONObject): String =
        MarkdownExporter.sanitizeFilename(c.optString("code").ifBlank { c.optString("title") }.ifBlank { "Course" }.trim()).take(60)

    fun courseNoteName(c: JSONObject): String =
        MarkdownExporter.sanitizeFilename(listOf(c.optString("code").trim(), c.optString("title").trim()).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Course" }).take(120)

    /** "[[SAMPOL307/SAMPOL307 Research Design|SAMPOL307 Research Design]]": a path link, so it cannot be mistaken for another note. */
    fun courseLink(c: JSONObject): String = "[[" + courseDirName(c) + "/" + courseNoteName(c) + "|" + courseNoteName(c) + "]]"

    private fun sortKey(s: JSONObject): String =
        s.optString("date").ifBlank { s.optString("week").takeIf { it.isNotBlank() }?.let { "week " + it.padStart(3, '0') } ?: "~" } + " " + s.optString("time")

    /** 1-based number of [session] among the course's sessions of the same kind, in date order. */
    fun number(c: JSONObject, session: JSONObject): Int {
        val kind = kindFolder(session.optString("kind")) ?: return 0
        val ss = c.optJSONArray("sessions") ?: return 0
        val same = (0 until ss.length()).mapNotNull { ss.optJSONObject(it) }.filter { kindFolder(it.optString("kind")) == kind }
        val sorted = same.withIndex().sortedWith(compareBy({ sortKey(it.value) }, { it.index })).map { it.value }
        return sorted.indexOfFirst { it.optString("id") == session.optString("id") } + 1
    }

    /** "1. Methodology and Elements of Research Design": the lecture's folder and its overview note. */
    fun lectureName(ref: CourseSessions.Ref): String? {
        kindFolder(ref.session.optString("kind")) ?: return null
        val n = number(ref.course, ref.session).takeIf { it > 0 } ?: return null
        return MarkdownExporter.sanitizeFilename("$n. ${ref.topic}").take(100)
    }

    /** The lecture's folder in the vault (null for sessions without one, such as exams). */
    fun lectureDir(root: File, ref: CourseSessions.Ref): File? {
        val kind = kindFolder(ref.session.optString("kind")) ?: return null
        val name = lectureName(ref) ?: return null
        return File(File(File(root, courseDirName(ref.course)), kind), name)
    }

    fun lectureLink(ref: CourseSessions.Ref): String? {
        val kind = kindFolder(ref.session.optString("kind")) ?: return null
        val name = lectureName(ref) ?: return null
        return "[[" + courseDirName(ref.course) + "/" + kind + "/" + name + "/" + name + "|" + name + "]]"
    }

    /** "2026-01-05T14:15:00" from the session's date and the start of its time ("14:15–16:00"). */
    fun dateTime(s: JSONObject): String {
        val d = s.optString("date").trim(); if (!Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(d)) return ""
        val t = Regex("(\\d{1,2})[:.](\\d{2})").find(s.optString("time"))
        return if (t == null) d else "${d}T${t.groupValues[1].padStart(2, '0')}:${t.groupValues[2]}:00"
    }

    /** The names in a lecturer field ("A, B og C") or a course's teachers. */
    fun splitNames(raw: String): List<String> =
        raw.split(Regex("\\s*(?:,|;|/|&|\\bog\\b|\\band\\b)\\s*")).map { it.trim() }.filter { it.length > 1 }

    /** Lecturer names → links to their person notes (made when missing, in Authors). */
    fun lecturerLinks(root: File, raw: List<String>): List<String> {
        // Only what looks like a person's full name ("TBA", "Staff" or a single word make no person note).
        val names = raw.filter { Regex("^\\p{L}[\\p{L}.'’-]*(\\s+\\p{L}[\\p{L}.'’-]*)+$").matches(it) }
        if (names.isEmpty()) return emptyList()
        runCatching { Knowledge.ensureAuthors(root, names) }
        val people = runCatching { Knowledge.list(root) }.getOrDefault(emptyList())
        return names.distinctBy { Knowledge.key(it) }.map { n -> "[[" + (Knowledge.findPerson(people, n)?.name ?: Knowledge.fileName(n)) + "]]" }
    }

    private fun optional(r: JSONObject): Boolean {
        val v = r.opt("required")
        return v == false || (v?.toString()?.lowercase() ?: "") in setOf("optional", "false", "further", "recommended")
    }

    // ------------------------------------------------------------------------ books and articles

    class Reading(val relevant: List<String>, val essential: List<String>, val tags: List<String>)

    @Volatile private var cache: Pair<Long, Map<Long, Reading>>? = null

    /** What a book's overview note gets from the courses it is read in (empty when none). */
    fun readingFor(context: Context, docId: Long): Reading? = readings(context)[docId]

    fun signature(context: Context, docId: Long): String =
        readingFor(context, docId)?.let { it.relevant.joinToString() + "|" + it.essential.joinToString() + "|" + it.tags.joinToString() }.orEmpty()

    /** Every course tag (so the overview's tags are not read back as the book's own). */
    fun allTags(context: Context): Set<String> = readings(context).values.flatMap { it.tags }.map { it.lowercase() }.toSet()

    private fun readings(context: Context): Map<Long, Reading> {
        val f = Courses.file(context)
        val stamp = if (f.isFile) f.lastModified() else 0L
        cache?.takeIf { it.first == stamp }?.let { return it.second }
        val rel = LinkedHashMap<Long, LinkedHashSet<String>>(); val ess = LinkedHashMap<Long, LinkedHashSet<String>>(); val tags = LinkedHashMap<Long, LinkedHashSet<String>>()
        runCatching {
            Courses.forEachCourse(Courses.data(context)) { c ->
                val ss = c.optJSONArray("sessions") ?: return@forEachCourse
                for (i in 0 until ss.length()) {
                    val s = ss.optJSONObject(i) ?: continue
                    val link = lectureLink(CourseSessions.Ref(c, s))
                    val rs = s.optJSONArray("readings") ?: continue
                    for (j in 0 until rs.length()) {
                        val r = rs.optJSONObject(j) ?: continue
                        val id = r.optLong("docId", 0L).takeIf { it > 0 } ?: continue
                        tags.getOrPut(id) { LinkedHashSet() } += vaultTag(c)
                        if (link == null) continue
                        rel.getOrPut(id) { LinkedHashSet() } += link
                        if (!optional(r)) ess.getOrPut(id) { LinkedHashSet() } += link
                    }
                }
            }
        }.onFailure { Log.w(TAG, "Could not read the courses", it) }
        val out = tags.keys.associateWith { id -> Reading(rel[id]?.toList().orEmpty(), ess[id]?.toList().orEmpty(), tags[id]?.toList().orEmpty()) }
        cache = stamp to out
        return out
    }

    // ------------------------------------------------------------------------ the course notes

    /** Writes every course note and every lecture's folder and overview (moving older session folders into place). */
    suspend fun syncAll(context: Context) {
        val s = AppDatabase.getInstance(context).settingsDao().getSettingsSnapshot() ?: SettingsEntity()
        val root = StorageManager.getRootDirectory(context, s.customStoragePath, s.storageLocationType)
        val coursesRoot = File(root, "Courses")
        val data = runCatching { Courses.data(context) }.getOrNull() ?: return
        val ps = data.optJSONArray("programmes") ?: return
        val db = AppDatabase.getInstance(context)
        val docs = runCatching { db.documentDao().getAllDocumentsSnapshot() }.getOrDefault(emptyList()).associateBy { it.id }
        val hls = runCatching { db.highlightDao().getAllHighlights().first() }.getOrDefault(emptyList()).groupBy { it.documentId }
        val links = KnowledgeLinks.get(context.filesDir)
        for (a in 0 until ps.length()) {
            val p = ps.optJSONObject(a) ?: continue
            val sems = p.optJSONArray("semesters") ?: continue
            for (b in 0 until sems.length()) {
                val sem = sems.optJSONObject(b) ?: continue
                val cs = sem.optJSONArray("courses") ?: continue
                for (k in 0 until cs.length()) {
                    val c = cs.optJSONObject(k) ?: continue
                    runCatching { writeCourse(root, coursesRoot, p, sem, c) }.onFailure { Log.w(TAG, "Could not write the course note", it) }
                    val ss = c.optJSONArray("sessions") ?: continue
                    for (i in 0 until ss.length()) {
                        val x = ss.optJSONObject(i) ?: continue
                        val ref = CourseSessions.Ref(c, x)
                        if (kindFolder(x.optString("kind")) == null) continue
                        runCatching {
                            val dir = CourseSessions.folder(context, ref)
                            CourseSessions.writeMoc(ref, dir, CourseSessions.docTitles(context, ref))
                        }.onFailure { Log.w(TAG, "Could not write the lecture note", it) }
                    }
                    runCatching { writeCourseMap(root, coursesRoot, c, docs, hls, links) }.onFailure { Log.w(TAG, "Could not write the course map", it) }
                }
            }
        }
    }

    /** The book's or article's overview note, as a path from the library folder ("Books/…/Notes on ….md"), or null. */
    private fun overviewPath(root: File, d: com.example.data.local.DocumentEntity): String? {
        val dir = File(d.filePath).parentFile?.takeIf { it.isDirectory } ?: return null
        val mark = FolderSync.DOC_KEY + ": " + d.id
        val f = (dir.listFiles() ?: emptyArray()).firstOrNull { it.isFile && it.extension.equals("md", true) &&
            runCatching { it.bufferedReader().useLines { ls -> ls.take(80).any { l -> l.trim() == mark } } }.getOrDefault(false) } ?: return null
        return runCatching { f.canonicalFile.relativeTo(root.canonicalFile).path.replace(File.separatorChar, '/') }.getOrNull()
    }

    /**
     * "<code> Map.canvas" beside the course note: each lecture, the books and articles read for it, and the
     * concepts their passages are added to. Where you moved the cards is kept; cards of your own stay.
     */
    private fun writeCourseMap(root: File, coursesRoot: File, c: JSONObject, docs: Map<Long, com.example.data.local.DocumentEntity>,
                               hls: Map<Long, List<com.example.data.local.HighlightEntity>>, links: KnowledgeLinks) {
        val ss = c.optJSONArray("sessions") ?: return
        val sessions = (0 until ss.length()).mapNotNull { ss.optJSONObject(it) }.filter { kindFolder(it.optString("kind")) != null }
            .sortedWith(compareBy({ kindFolder(it.optString("kind")) }, { number(c, it) }))
        if (sessions.isEmpty()) return
        val cards = ArrayList<Canvases.Card>(); val lines = ArrayList<Canvases.Line>()
        val placed = HashSet<String>()
        var docRow = 0; var conceptRow = 0
        sessions.forEachIndexed { i, x ->
            val ref = CourseSessions.Ref(c, x)
            val kind = kindFolder(x.optString("kind")) ?: return@forEachIndexed
            val name = lectureName(ref) ?: return@forEachIndexed
            val lid = "ml-l-" + x.optString("id")
            cards += Canvases.Card(lid, "Courses/${courseDirName(c)}/$kind/$name/$name.md", 0, i * 180, 320, 140)
            val rs = x.optJSONArray("readings") ?: return@forEachIndexed
            for (j in 0 until rs.length()) {
                val r = rs.optJSONObject(j) ?: continue
                val d = docs[r.optLong("docId", 0L)] ?: continue
                val did = "ml-d-" + d.id
                if (placed.add(did)) {
                    val path = overviewPath(root, d) ?: continue
                    cards += Canvases.Card(did, path, 480, docRow++ * 160, 320, 130)
                    // The concepts the passages of this reading are added to.
                    hls[d.id].orEmpty().flatMap { h -> links.of(KnowledgeLinks.keyOf(h.uuid, h.id)).second }.distinctBy { Knowledge.key(it) }.forEach { k ->
                        val cid = "ml-c-" + Knowledge.key(k).replace(' ', '-')
                        if (placed.add(cid)) cards += Canvases.Card(cid, "Concepts/${Knowledge.fileName(k)}.md", 960, conceptRow++ * 140, 280, 100)
                        lines += Canvases.Line("ml-e-$did-$cid", did, cid)
                    }
                }
                if (cards.none { it.id == did }) continue
                lines += Canvases.Line("ml-e-$lid-$did", lid, did, if (optional(r)) "further" else "essential")
            }
        }
        Canvases.merge(File(File(coursesRoot, courseDirName(c)), courseDirName(c) + " Map.canvas"), cards, lines.distinctBy { it.id })
    }

    private fun writeCourse(root: File, coursesRoot: File, p: JSONObject, sem: JSONObject, c: JSONObject) {
        val dir = File(coursesRoot, courseDirName(c)).apply { mkdirs() }
        val name = courseNoteName(c)
        val target = File(dir, "$name.md")
        // The course note under an older name (the title changed): moved, so your own section comes along.
        (dir.listFiles() ?: emptyArray()).filter { it.isFile && it.extension == "md" && it != target }.forEach { f ->
            if (runCatching { f.readText().lineSequence().take(40).any { it.trim() == "marginalia-course: " + c.optString("id") } }.getOrDefault(false) && !target.exists()) f.renameTo(target)
        }
        // A note of yours with the same name (not written by the app): left alone.
        if (target.isFile && runCatching { target.readText().lineSequence().take(40).none { it.trim() == "marginalia-course: " + c.optString("id") } }.getOrDefault(true)) return
        val teachers = c.optJSONArray("teachers")?.let { t -> (0 until t.length()).mapNotNull { t.optJSONObject(it)?.optString("name")?.trim()?.takeIf { n -> n.isNotBlank() } } }.orEmpty()
        val tag = vaultTag(c)
        val sb = StringBuilder("---\n")
        sb.append("tags:\n  - ").append(Knowledge.yaml(tag)).append("\n  - Course\n")
        sb.append("type: course\n")
        sb.append("Code: ").append(Knowledge.yaml(c.optString("code").trim())).append('\n')
        if (c.optString("title").isNotBlank()) sb.append("Title: ").append(Knowledge.yaml(c.optString("title").trim())).append('\n')
        if (sem.optString("name").isNotBlank()) sb.append("Semester: ").append(Knowledge.yaml(sem.optString("name").trim())).append('\n')
        if (p.optString("name").isNotBlank()) sb.append("Programme: ").append(Knowledge.yaml(p.optString("name").trim())).append('\n')
        c.opt("credits")?.toString()?.takeIf { it.isNotBlank() && it != "null" && it != "0" }?.let { sb.append("Credits: ").append(Knowledge.yaml(it)).append('\n') }
        val links = lecturerLinks(root, teachers)
        if (links.isEmpty()) sb.append("Lecturer(s): []\n") else { sb.append("Lecturer(s):\n"); links.forEach { sb.append("  - \"").append(it).append("\"\n") } }
        if (c.optString("url").isNotBlank()) sb.append("Website: ").append(Knowledge.yaml(c.optString("url").trim())).append('\n')
        sb.append("marginalia-course: ").append(c.optString("id")).append('\n')
        sb.append("---\n\n# ").append(name).append("\n\n")
        if (c.optString("description").isNotBlank()) sb.append(c.optString("description").trim()).append("\n\n")
        sb.append("## Lectures\n\n```base\nfilters:\n  and:\n    - 'list(note[\"Course\"]).contains(this)'\nviews:\n  - type: table\n    name: Sessions\n    order:\n")
        sb.append("      - Number\n      - file.name\n      - Date & Time\n      - Lecturer(s)\n    sort:\n      - property: Date & Time\n        direction: ASC\n```\n\n")
        sb.append("## Readings\n\n```base\nfilters:\n  and:\n    - file.hasTag(\"").append(tag).append("\")\n    - 'category == \"book\" || category == \"article\"'\n")
        sb.append("views:\n  - type: table\n    name: Readings\n    order:\n      - file.name\n      - PDF\n      - Author(s)\n      - year\n      - Relevant Lecture(s)\n```\n")
        FolderSync.writeKeepingUserSection(target, sb.toString())
    }
}
