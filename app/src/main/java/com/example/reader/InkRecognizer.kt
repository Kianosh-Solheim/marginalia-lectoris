package com.example.reader

import android.content.Context
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.DigitalInkRecognizer
import com.google.mlkit.vision.digitalink.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.Ink
import com.google.mlkit.vision.digitalink.RecognitionContext
import com.google.mlkit.vision.digitalink.WritingArea
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Handwriting → text on the tablet (ML Kit Digital Ink, offline once the models are downloaded), for
 * Norwegian and English mixed in one note. Each line is read with both models; the line goes to the
 * language that fits it (æ, ø and å mean Norwegian), else to the one used last. The other reading is
 * returned too, so a wrong guess is one tap to swap, and that swap becomes the default.
 */
object InkRecognizer {
    /** One stroke: x, y, time in ms, repeated. */
    class Result(val text: String, val lang: String, val altText: String, val altLang: String)

    private val mutex = Mutex()
    private val clients = HashMap<String, DigitalInkRecognizer>()
    private const val PREFS = "ink_recognition"

    fun preferred(context: Context): String = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("lang", "nb") ?: "nb"
    fun setPreferred(context: Context, lang: String) {
        if (lang == "nb" || lang == "en") context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("lang", lang).apply()
    }

    private fun model(lang: String): DigitalInkRecognitionModel? {
        val tags = if (lang == "nb") listOf("nb-NO", "nb", "no", "nn-NO") else listOf("en-GB", "en-US", "en")
        for (tag in tags) {
            val id = runCatching { DigitalInkRecognitionModelIdentifier.fromLanguageTag(tag) }.getOrNull() ?: continue
            return DigitalInkRecognitionModel.builder(id).build()
        }
        return null
    }

    private suspend fun <T> com.google.android.gms.tasks.Task<T>.await(): T = suspendCancellableCoroutine { c ->
        addOnSuccessListener { c.resume(it) }
        addOnFailureListener { c.resumeWithException(it) }
        addOnCanceledListener { c.cancel() }
    }

    /** True when both handwriting models are on the tablet (else the first recognition downloads them). */
    suspend fun ready(): Boolean = listOf("nb", "en").all { l -> model(l)?.let { RemoteModelManager.getInstance().isModelDownloaded(it).await() } ?: false }

    private suspend fun client(lang: String): DigitalInkRecognizer? {
        clients[lang]?.let { return it }
        val m = model(lang) ?: return null
        val manager = RemoteModelManager.getInstance()
        if (!manager.isModelDownloaded(m).await()) {
            val ok = withTimeoutOrNull(90_000) { manager.download(m, DownloadConditions.Builder().build()).await(); true }
            if (ok == null) error("The handwriting models could not be downloaded. Connect to the internet and try again.")
        }
        return DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(m).build()).also { clients[lang] = it }
    }

    /** Downloads both models ahead of the first line written (at app start; quietly does nothing offline). */
    suspend fun prefetch() {
        runCatching { mutex.withLock { client("nb"); client("en") } }
    }

    /** Reads [strokes] (each x, y, t, x, y, t, …) written in an area [w]×[h]; [before] is the text just before, for context. */
    suspend fun recognize(context: Context, strokes: List<FloatArray>, w: Float, h: Float, before: String): Result = mutex.withLock {
        val ink = Ink.builder().apply {
            strokes.filter { it.size >= 3 }.forEach { s ->
                val b = Ink.Stroke.builder()
                var i = 0
                while (i + 2 < s.size) { b.addPoint(Ink.Point.create(s[i], s[i + 1], s[i + 2].toLong())); i += 3 }
                addStroke(b.build())
            }
        }.build()
        val ctx = RecognitionContext.builder().setPreContext(before.takeLast(20)).setWritingArea(WritingArea(w.coerceAtLeast(1f), h.coerceAtLeast(1f))).build()
        val read = HashMap<String, String>()
        for (lang in listOf("nb", "en")) {
            val c = client(lang) ?: continue
            read[lang] = runCatching { c.recognize(ink, ctx).await().candidates.firstOrNull()?.text.orEmpty() }.getOrDefault("")
        }
        if (read.isEmpty()) error("No handwriting model could be loaded.")
        val nb = read["nb"].orEmpty(); val en = read["en"].orEmpty()
        val norwegianLetters = Regex("[æøåÆØÅ]")
        val lang = when {
            nb.isBlank() -> "en"
            en.isBlank() -> "nb"
            norwegianLetters.containsMatchIn(nb) && !norwegianLetters.containsMatchIn(en) -> "nb"
            else -> preferred(context)
        }
        val other = if (lang == "nb") "en" else "nb"
        Result(read[lang].orEmpty(), lang, read[other].orEmpty(), other)
    }
}
