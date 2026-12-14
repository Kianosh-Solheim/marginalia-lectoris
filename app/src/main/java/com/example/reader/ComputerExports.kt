package com.example.reader

import android.content.Context
import com.example.data.local.DocumentEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * “EPUB with audio for Apple Books”, with the audio converted on a computer by Marginalia Companion instead of
 * on the tablet. The tablet keeps a list of such requests (GET /api/companion/requests); the companion picks
 * them up, converts the audio files Apple Books cannot play to AAC, sends each back here (PUT …/audiobook/aac),
 * then asks the tablet to build the EPUB, which uses those files instead of converting them itself.
 */
object ComputerExports {
    private val lock = Any()
    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "companion-requests.json")

    fun list(ctx: Context): JSONArray = synchronized(lock) { runCatching { JSONArray(file(ctx).readText()) }.getOrDefault(JSONArray()) }

    private fun save(ctx: Context, a: JSONArray) = synchronized(lock) {
        val f = file(ctx); val tmp = File(f.parentFile, f.name + ".tmp"); tmp.writeText(a.toString()); tmp.renameTo(f)
    }

    /** Asks the computer for the book's Apple Books EPUB (once: a request already waiting for the book is kept). */
    fun request(ctx: Context, doc: DocumentEntity, narrator: String = ""): JSONObject = synchronized(lock) {
        val a = list(ctx)
        for (i in 0 until a.length()) a.getJSONObject(i).let { if (it.optLong("docId") == doc.id && it.optString("kind") == "apple-epub") return it }
        val o = JSONObject().put("id", UUID.randomUUID().toString().take(12)).put("kind", "apple-epub").put("docId", doc.id)
            .put("uuid", doc.uuid).put("title", doc.title).put("narrator", narrator).put("at", System.currentTimeMillis())
        a.put(o); save(ctx, a); o
    }

    fun remove(ctx: Context, id: String) = synchronized(lock) {
        val a = list(ctx); val out = JSONArray()
        for (i in 0 until a.length()) a.getJSONObject(i).let { if (it.optString("id") != id) out.put(it) }
        save(ctx, out)
    }

    private fun aacDir(ctx: Context, docId: Long) = File(Audiobooks.dir(ctx, docId), "aac")

    /** Saves a file the computer converted for audio part [index] (made from [src], which it must still match). */
    fun saveConverted(ctx: Context, docId: Long, index: Int, src: File, incoming: File) {
        val dir = aacDir(ctx, docId).apply { mkdirs() }
        val dst = File(dir, "%02d.m4a".format(index + 1))
        if (!incoming.renameTo(dst)) { incoming.copyTo(dst, true); incoming.delete() }
        File(dir, "%02d.json".format(index + 1)).writeText(JSONObject().put("name", src.name).put("size", src.length()).toString())
    }

    /** The computer's AAC for audio part [index], if there is one made from this very [src]. */
    fun converted(ctx: Context, docId: Long, index: Int, src: File): File? {
        val dir = aacDir(ctx, docId)
        val f = File(dir, "%02d.m4a".format(index + 1)).takeIf { it.isFile && it.length() > 0 } ?: return null
        val o = runCatching { JSONObject(File(dir, "%02d.json".format(index + 1)).readText()) }.getOrNull() ?: return null
        return f.takeIf { o.optString("name") == src.name && o.optLong("size") == src.length() }
    }

    fun clearConverted(ctx: Context, docId: Long) { aacDir(ctx, docId).deleteRecursively() }
}
