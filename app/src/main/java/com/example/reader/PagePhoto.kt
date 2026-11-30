package com.example.reader

import android.content.Context
import android.net.Uri
import com.example.data.local.DocumentEntity
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * "Start from a photo of the page": the photo is read on this device with ML Kit (no network), and the
 * page is found in the audiobook's sentence map with [PagePhotoLocator]. Needs a sync map.
 */
object PagePhoto {

    sealed class Outcome {
        /** Found: play from [ms]; [sentence] is the map's sentence, [text] its words. */
        data class Found(val sentence: Int, val ms: Long, val text: String, val beganBefore: Boolean, val confidence: Double) : Outcome()
        data class Failed(val message: String) : Outcome()
    }

    private var cached: Triple<Long, Long, PagePhotoLocator.BookIndex>? = null   // doc id, map file time, index

    /** True when the book's audiobook has a sync map, which this needs. */
    suspend fun canUse(ctx: Context, doc: DocumentEntity): Boolean = withContext(Dispatchers.IO) { AudiobookSync.map(ctx, doc) != null }

    suspend fun locate(ctx: Context, doc: DocumentEntity, photo: Uri, nearMs: Long): Outcome = withContext(Dispatchers.Default) {
        val file = withContext(Dispatchers.IO) { AudiobookSync.map(ctx, doc) }
            ?: return@withContext Outcome.Failed("This audiobook has no sync map yet, so the page cannot be found in the recording. Make one with Marginalia Companion first.")
        val map = AudiobookSyncMap.load(ctx, doc) ?: return@withContext Outcome.Failed("The sync map could not be read.")

        val image = runCatching { InputImage.fromFilePath(ctx, photo) }.getOrElse { return@withContext Outcome.Failed("The photo could not be opened.") }
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val text = try { recognizer.process(image).await() } catch (e: Exception) {
            return@withContext Outcome.Failed("The text in the photo could not be read: ${e.message ?: "unknown error"}.")
        } finally { recognizer.close() }

        val lines = text.textBlocks.flatMap { b -> b.lines.mapNotNull { l ->
            val r = l.boundingBox ?: return@mapNotNull null
            PagePhotoLocator.Line(l.text, r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())
        } }
        if (lines.size < 3) return@withContext Outcome.Failed("No text was found in the photo. Hold the phone over the page in good light, with the whole page in view.")

        val stamp = file.lastModified()
        val index = cached?.takeIf { it.first == doc.id && it.second == stamp }?.third
            ?: PagePhotoLocator.BookIndex(map.text).also { cached = Triple(doc.id, stamp, it) }
        val width = (if (image.rotationDegrees % 180 == 0) image.width else image.height).toFloat()
        val r = PagePhotoLocator.locate(index, lines, width, near = map.indexAt(nearMs))
            ?: return@withContext Outcome.Failed("This page could not be found in the book. Is it the same edition as the audiobook’s text?")
        Outcome.Found(r.sentence, map.t[r.sentence], map.text[r.sentence], r.wordInSentence > 0, r.confidence)
    }
}
