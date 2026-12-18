package com.example.reader

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Canvases: Obsidian's .canvas files (the open JSON Canvas format), shown and arranged in the app too.
 *
 *  - Canvases/<name>.canvas          boards for an essay or a project: notes, passages, books and people, arranged by hand
 *  - Courses/<code>/<code> Map.canvas  a course map, made by the app: lectures → readings → the concepts linked from them
 *  - Pages/Graph.canvas               the graph, saved as a canvas you can rearrange
 *
 * Cards the app makes have ids starting "ml-"; when it makes a canvas again it keeps where you put
 * them, and leaves every card and line of your own alone.
 */
object Canvases {
    private val FOLDERS = listOf("Canvases", "Courses", "Pages")
    const val EMPTY = "{\"nodes\":[],\"edges\":[]}"

    /** A canvas file from its path in the library folder, only in the app's own folders. */
    fun file(root: File, path: String): File {
        val p = path.trim().replace('\\', '/').trimStart('/')
        require(p.endsWith(".canvas", true) && !p.split('/').any { it == ".." || it.isBlank() } && FOLDERS.any { p.startsWith("$it/") }) { "Not a canvas the app keeps." }
        return File(root, p)
    }

    fun list(root: File): JSONArray {
        val out = JSONArray()
        fun add(f: File, kind: String) {
            if (!f.isFile || !f.name.endsWith(".canvas", true)) return
            out.put(JSONObject().put("path", f.relativeTo(root).path.replace(File.separatorChar, '/')).put("name", f.nameWithoutExtension).put("kind", kind).put("mtime", f.lastModified()))
        }
        (File(root, "Canvases").listFiles() ?: emptyArray()).sortedBy { it.name.lowercase() }.forEach { add(it, "board") }
        (File(root, "Courses").listFiles() ?: emptyArray()).filter { it.isDirectory }.sortedBy { it.name }.forEach { d -> (d.listFiles() ?: emptyArray()).forEach { add(it, "course") } }
        (File(root, "Pages").listFiles() ?: emptyArray()).forEach { add(it, "page") }
        return out
    }

    fun read(root: File, path: String): String = file(root, path).takeIf { it.isFile }?.readText() ?: EMPTY

    fun write(root: File, path: String, text: String) {
        val o = JSONObject(text)   // must be a canvas (JSON with nodes and edges)
        if (!o.has("nodes")) o.put("nodes", JSONArray()); if (!o.has("edges")) o.put("edges", JSONArray())
        val f = file(root, path)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, ".${f.name}.tmp"); tmp.writeText(o.toString(1), Charsets.UTF_8)
        if (!tmp.renameTo(f)) { f.writeText(o.toString(1), Charsets.UTF_8); tmp.delete() }
    }

    // ------------------------------------------------------------------------ made by the app

    class Card(val id: String, val file: String, val x: Int, val y: Int, val w: Int = 300, val h: Int = 120)
    class Line(val id: String, val from: String, val to: String, val label: String = "")

    /**
     * Writes [f] with the app's [cards] and [lines]: cards already there keep their place and size,
     * cards and lines of your own (ids not starting "ml-") stay as they are. Written only when it changed.
     */
    fun merge(f: File, cards: List<Card>, lines: List<Line>) {
        val old = runCatching { JSONObject(f.readText()) }.getOrNull()
        val oldNodes = old?.optJSONArray("nodes")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()
        val oldEdges = old?.optJSONArray("edges")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()
        val byId = oldNodes.associateBy { it.optString("id") }
        val nodes = JSONArray()
        cards.forEach { c ->
            val was = byId[c.id]
            nodes.put(JSONObject().put("id", c.id).put("type", "file").put("file", c.file)
                .put("x", was?.optInt("x", c.x) ?: c.x).put("y", was?.optInt("y", c.y) ?: c.y)
                .put("width", was?.optInt("width", c.w) ?: c.w).put("height", was?.optInt("height", c.h) ?: c.h)
                .apply { was?.optString("color")?.takeIf { it.isNotBlank() }?.let { put("color", it) } })
        }
        oldNodes.filter { !it.optString("id").startsWith("ml-") }.forEach { nodes.put(it) }
        val ids = (0 until nodes.length()).map { nodes.getJSONObject(it).optString("id") }.toSet()
        val edges = JSONArray()
        lines.filter { it.from in ids && it.to in ids }.forEach { l ->
            edges.put(JSONObject().put("id", l.id).put("fromNode", l.from).put("fromSide", "right").put("toNode", l.to).put("toSide", "left")
                .apply { if (l.label.isNotBlank()) put("label", l.label) })
        }
        oldEdges.filter { !it.optString("id").startsWith("ml-") && it.optString("fromNode") in ids && it.optString("toNode") in ids }.forEach { edges.put(it) }
        val text = JSONObject().put("nodes", nodes).put("edges", edges).toString(1)
        if (f.isFile && runCatching { f.readText() }.getOrNull() == text) return
        f.parentFile?.mkdirs()
        f.writeText(text, Charsets.UTF_8)
    }
}
