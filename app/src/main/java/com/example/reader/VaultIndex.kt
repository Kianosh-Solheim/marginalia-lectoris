package com.example.reader

import com.example.data.local.DocumentEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The app's own notes in the vault, as rows for Obsidian bases: each Markdown file's name, folder, tags
 * and properties (its front matter). Only the app's folders are read: Authors, Concepts, Notes,
 * Courses, and each book's or article's own folder. The web view runs the bases over these rows
 * (bases.js), so a base gives the same result in the app as in Obsidian.
 *
 * A row: { name, path (from the library folder, without .md), folder, tags: [...], props: {...},
 *          doc (a book's or article's id, on its overview note), note (a passage note's id) }
 */
object VaultIndex {
    private const val MAX_ROWS = 30000

    /** Front-matter keys the app keeps for itself, left out of the properties. */
    private val HIDDEN = setOf(FolderSync.DOC_KEY, FolderSync.NOTE_KEY, Knowledge.ID_KEY)

    /** Every row, and the page files in Pages/ (made with their defaults when missing). */
    fun json(root: File, docs: List<DocumentEntity>): JSONObject {
        val rows = JSONArray()
        val seen = HashSet<String>()
        fun add(f: File) {
            if (rows.length() >= MAX_ROWS || !f.isFile || !f.name.endsWith(".md", true)) return
            val path = runCatching { f.canonicalFile.relativeTo(root.canonicalFile).path }.getOrNull()?.removeSuffix(".md") ?: return
            if (!seen.add(path)) return
            val fm = runCatching { FolderSync.FrontMatter.parse(f.readText()).first }.getOrNull() ?: return
            val props = JSONObject()
            fm.forEach { (k, v) -> if (k !in HIDDEN) props.put(k, if (v is List<*>) JSONArray(v.map { it.toString() }) else v.toString()) }
            val tags = JSONArray(FolderSync.FrontMatter.list(fm, "tags").map { it.removePrefix("#") })
            val row = JSONObject().put("name", f.nameWithoutExtension).put("path", path.replace(File.separatorChar, '/'))
                .put("folder", (f.parentFile?.canonicalFile?.relativeTo(root.canonicalFile)?.path ?: "").replace(File.separatorChar, '/'))
                .put("tags", tags).put("props", props).put("mtime", f.lastModified())
            (fm[FolderSync.DOC_KEY] as? String)?.toLongOrNull()?.let { row.put("doc", it) }
            (fm[FolderSync.NOTE_KEY] as? String)?.toLongOrNull()?.let { row.put("note", it) }
            rows.put(row)
        }
        fun walk(dir: File, depth: Int) {
            (dir.listFiles() ?: return).sortedBy { it.name }.forEach { f ->
                if (f.isDirectory) { if (depth > 0 && !f.name.startsWith(".")) walk(f, depth - 1) } else add(f)
            }
        }
        Knowledge.Kind.entries.forEach { k -> walk(Knowledge.dir(root, k), 0) }
        walk(File(root, "Courses"), 4)
        docs.forEach { d -> File(d.filePath).parentFile?.takeIf { it.isDirectory && !com.example.data.StorageManager.isShelfFolderName(it.name) }?.let { walk(it, 0) } }
        return JSONObject().put("rows", rows).put("pages", pages(root))
    }

    // ------------------------------------------------------------------------ Pages/*.base

    /** The page files (Pages/<name>.base): what each app page shows, editable in Obsidian (the app only reads them). */
    val PAGES = linkedMapOf(
        "People" to """
filters:
  and:
    - file.inFolder("Authors")
views:
  - type: cards
    name: People
    order:
      - file.name
      - born
      - died
      - nationality
      - field
    sort:
      - property: last-name
        direction: ASC
  - type: table
    name: Table
    order:
      - file.name
      - born
      - died
      - nationality
      - field
    sort:
      - property: last-name
        direction: ASC
""",
        "Concepts" to """
filters:
  and:
    - file.inFolder("Concepts")
views:
  - type: list
    name: Concepts
    order:
      - file.name
      - aliases
    sort:
      - property: file.name
        direction: ASC
  - type: table
    name: Table
    order:
      - file.name
      - aliases
      - tags
    sort:
      - property: file.name
        direction: ASC
""",
        "Notes" to """
filters:
  and:
    - file.inFolder("Notes")
views:
  - type: list
    name: Freehand notes
    order:
      - file.name
      - tags
    sort:
      - property: file.mtime
        direction: DESC
  - type: table
    name: Table
    order:
      - file.name
      - tags
      - file.mtime
""",
        "Library" to """
filters:
  and:
    - 'category == "book" || category == "article"'
views:
  - type: cards
    name: Library
    image: note.Photo
    order:
      - book-title
      - Author(s)
      - year
    sort:
      - property: year
        direction: DESC
  - type: table
    name: Table
    order:
      - book-title
      - Author(s)
      - year
      - category
      - tags
""",
        "Courses" to """
filters:
  and:
    - file.hasTag("Course")
views:
  - type: table
    name: Courses
    order:
      - file.name
      - Semester
      - Programme
      - Lecturer(s)
    sort:
      - property: Semester
        direction: DESC
""")

    fun pagesDir(root: File) = File(root, "Pages")

    fun pages(root: File): JSONObject {
        val dir = pagesDir(root)
        val out = JSONObject()
        PAGES.forEach { (name, default) ->
            val f = File(dir, "$name.base")
            if (!f.exists()) runCatching { dir.mkdirs(); f.writeText(default.trimStart('\n'), Charsets.UTF_8) }
            out.put(name, runCatching { f.readText() }.getOrDefault(default))
        }
        return out
    }
}
