package com.example.reader

import android.content.Context
import com.example.data.local.DocumentEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * A copy of the book's EPUB with the audiobook built in (EPUB 3 Media Overlays), for Apple Books and other
 * read-aloud apps: see [ReadAlongEpub]. The original EPUB is not touched; the copy lies in the book's folder:
 * “<Title> – with audio.epub”.
 *
 * Two choices, offered only when they apply: an EPUB 2 book is upgraded to EPUB 3 (apps only read aloud EPUB 3),
 * and audio Apple Books cannot play (OGG, Opus, FLAC, WAV) is converted to M4A (AAC) on the tablet.
 * The same export can run on the computer instead, in Marginalia Companion ([CompanionRequests]).
 */
object AudiobookEpub {
    data class Options(val upgradeToEpub3: Boolean = true, val convertAudio: Boolean = true)
    data class Result(val file: File, val sentences: Int, val placed: Int, val wholeParagraphs: Int, val upgraded: Boolean, val converted: Int)

    /** What the export dialog needs: whether the choices apply, and whether the computer can do it. */
    suspend fun info(ctx: Context, doc: DocumentEntity): JSONObject {
        val src = File(doc.filePath)
        val isEpub = src.extension.equals("epub", true)
        val version = if (isEpub && src.isFile) ReadAlongEpub.epubVersion(src) else ""
        val parts = Audiobooks.files(ctx, doc.id)
        val unplayable = parts.map { it.file.extension.lowercase(Locale.ROOT) }.filter { it !in ReadAlongEpub.PLAYABLE_AUDIO }.distinct()
        val computer = CompanionStatus.current()
        return JSONObject()
            .put("epub", isEpub).put("synced", AudiobookSync.map(ctx, doc) != null).put("audio", parts.isNotEmpty())
            .put("epubVersion", version).put("needsUpgrade", isEpub && !ReadAlongEpub.isEpub3(version))
            .put("unplayable", JSONArray(unplayable.map { it.uppercase(Locale.ROOT) }))
            .put("computer", if (computer == null) JSONObject.NULL else JSONObject().put("name", computer.computer).put("canExport", CompanionStatus.canExport()))
    }

    suspend fun outFile(ctx: Context, doc: DocumentEntity): File =
        File(ItemFiles.folderOf(ctx, doc), MarkdownExporter.sanitizeFilename(doc.title).ifBlank { "Book" }.take(120) + " – with audio.epub")

    suspend fun export(ctx: Context, doc: DocumentEntity, opts: Options = Options(), progress: (String) -> Unit = {}): Result {
        val src = File(doc.filePath)
        require(src.extension.equals("epub", true)) { "Only an EPUB book can get the audio built in (this one is ${src.extension.uppercase(Locale.ROOT)})." }
        val mapFile = AudiobookSync.map(ctx, doc) ?: throw IllegalArgumentException("Sync the audiobook with the text first.")
        val map = JSONObject(mapFile.readText())
        val parts = Audiobooks.files(ctx, doc.id)
        require(parts.isNotEmpty()) { "The audiobook has no files." }

        // Audio Apple Books cannot play, converted first (the timeline stays the original files').
        val work = File(ctx.cacheDir, "read-along-${doc.id}").apply { deleteRecursively(); mkdirs() }
        try {
            var converted = 0
            val audio = parts.mapIndexed { i, p ->
                val ext = p.file.extension.lowercase(Locale.ROOT)
                if (opts.convertAudio && ext !in ReadAlongEpub.PLAYABLE_AUDIO) {
                    val out = File(work, "%02d.m4a".format(i + 1))
                    AudioToM4a.convert(p.file, out) { frac -> progress("Converting the audio ${i + 1} of ${parts.size} to M4A: ${(frac * 100).toInt()}%") }
                    converted++
                    ReadAlongEpub.Audio(out, p.startMs, p.durationMs)
                } else ReadAlongEpub.Audio(p.file, p.startMs, p.durationMs)
            }
            val r = ReadAlongEpub.build(src, map, audio, ReadAlongEpub.Options(upgradeToEpub3 = opts.upgradeToEpub3), outFile(ctx, doc), progress)
            return Result(r.file, r.sentences, r.placed, r.wholeParagraphs, r.upgraded, converted)
        } finally { work.deleteRecursively() }
    }
}
