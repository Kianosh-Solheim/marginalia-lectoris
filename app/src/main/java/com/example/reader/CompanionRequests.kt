package com.example.reader

import com.example.data.local.DocumentEntity
import org.json.JSONArray
import org.json.JSONObject

/**
 * Work asked of Marginalia Companion from the tablet or the web view: for now, building a read-along EPUB on the
 * computer (faster there, and the file can be saved where AirDrop or iCloud Drive reach Apple devices). The
 * companion fetches the requests every few seconds (GET /api/companion/requests), builds the EPUB itself, and asks
 * on the computer whether to send it back to the tablet or save it in a folder.
 */
object CompanionRequests {
    private val pending = ArrayList<JSONObject>()
    private const val MAX_AGE_MS = 24 * 60 * 60_000L

    fun exportEpub(doc: DocumentEntity, upgradeToEpub3: Boolean, convertAudio: Boolean, fixedLayout: Boolean = false) = synchronized(pending) {
        pending.removeAll { it.optString("kind") == "export-epub" && it.optLong("docId") == doc.id }
        pending += JSONObject().put("id", java.util.UUID.randomUUID().toString()).put("kind", "export-epub")
            .put("docId", doc.id).put("uuid", doc.uuid).put("title", doc.title)
            .put("upgrade", upgradeToEpub3 || fixedLayout).put("convertAudio", convertAudio).put("fixedLayout", fixedLayout).put("at", System.currentTimeMillis())
    }

    /** The requests not yet fetched; each is handed out once. */
    fun take(): JSONArray = synchronized(pending) {
        val now = System.currentTimeMillis()
        val out = JSONArray(pending.filter { now - it.optLong("at") < MAX_AGE_MS })
        pending.clear()
        out
    }
}
