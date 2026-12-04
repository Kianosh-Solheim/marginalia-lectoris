package com.example.reader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Handwriting kept with a note: the strokes as written, line by line, each with the text it was turned into.
 * The text itself lives in the note (that is what is shown, searched and exported); this is the original,
 * to look at again. One file per note, under files/ink, named by its key:
 *   "h<id>" for a note on a passage, "p-<name>", "k-<name>", "f-<name>" for a person, concept or freehand note.
 *
 * { "key": "h12", "lines": [ { "text": "…", "lang": "nb", "w": 900, "h": 220, "at": 1733300000000,
 *                               "strokes": [[x, y, t, x, y, t, …], …] } ] }
 */
object NoteInk {
    private val lock = Any()
    private val KEY = Regex("^(h\\d+|[pkf]-.{1,200})$")

    fun validKey(key: String) = KEY.matches(key)

    private fun dir(context: Context) = File(context.filesDir, "ink").apply { mkdirs() }
    private fun file(context: Context, key: String): File {
        val hash = MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir(context), "$hash.json")
    }

    fun read(context: Context, key: String): JSONObject? = synchronized(lock) {
        val f = file(context, key)
        if (!f.isFile) null else runCatching { JSONObject(f.readText()) }.getOrNull()
    }

    /** Replaces a note's handwriting ([lines] empty: forgets it). */
    fun write(context: Context, key: String, lines: JSONArray) = synchronized(lock) {
        require(validKey(key)) { "Bad key" }
        val f = file(context, key)
        if (lines.length() == 0) { f.delete(); return@synchronized }
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(JSONObject().put("key", key).put("lines", lines).toString())
        tmp.renameTo(f)
    }

    /** Adds lines written now to what the note already has. */
    fun append(context: Context, key: String, more: JSONArray) = synchronized(lock) {
        val have = read(context, key)?.optJSONArray("lines") ?: JSONArray()
        for (i in 0 until more.length()) have.put(more.get(i))
        write(context, key, have)
    }

    /** Every note with handwriting: key → the text of its lines (for "found in handwriting" in search). */
    fun index(context: Context): JSONObject = synchronized(lock) {
        val out = JSONObject()
        dir(context).listFiles { f -> f.name.endsWith(".json") }.orEmpty().forEach { f ->
            runCatching {
                val o = JSONObject(f.readText()); val lines = o.optJSONArray("lines") ?: JSONArray()
                out.put(o.getString("key"), (0 until lines.length()).joinToString(" ") { lines.getJSONObject(it).optString("text") })
            }
        }
        out
    }
}
