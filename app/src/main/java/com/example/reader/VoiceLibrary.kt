package com.example.reader

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * The offline speech-to-text models (whisper.cpp) as Settings → Voice lists them: what each one is for,
 * whether it is on the tablet, and downloading or removing it by hand. Dictation and transcription
 * still fetch a missing model by themselves; this only lets you do it ahead of time and clear space.
 */
object SpeechModels {
    data class Entry(val model: LocalWhisper.Model, val label: String, val lang: String, val fast: Boolean, val usedFor: String) {
        val id get() = model.file
        val sizeMb get() = (model.bytes / 1_000_000).toInt()
    }

    val catalog: List<Entry> by lazy {
        listOf(
            Entry(LocalWhisper.NORWEGIAN, "Norwegian — Accurate (NB-Whisper Small)", "no", false, "Dictation set to Accurate, and transcribing Norwegian recordings"),
            Entry(Dictation.FAST_NORWEGIAN, "Norwegian — Fast (NB-Whisper Base)", "no", true, "Dictation set to Fast"),
            Entry(LocalWhisper.MULTILINGUAL, "English and other languages — Accurate (Whisper Small)", "en", false, "Dictation set to Accurate, and transcribing English recordings"),
            Entry(Dictation.FAST_MULTILINGUAL, "English and other languages — Fast (Whisper Base)", "en", true, "Dictation set to Fast"),
        )
    }

    /** id → share downloaded (0–1) while a model is being fetched from here. */
    val downloading = MutableStateFlow<Map<String, Float>>(emptyMap())
    /** Bumped when a model is added or removed. */
    val changes = MutableStateFlow(0)
    private val cancelled = HashSet<String>()

    private fun file(ctx: Context, e: Entry) = File(LocalWhisper.modelDir(ctx), e.model.file)
    fun installed(ctx: Context, e: Entry): Boolean = file(ctx, e).let { it.isFile && it.length() > e.model.bytes * 9 / 10 }
    fun bytesOnDevice(ctx: Context, e: Entry): Long = file(ctx, e).takeIf { it.isFile }?.length() ?: 0L

    /** Something is using or fetching speech models right now, so they are left alone. */
    private fun inUse(): String? = when {
        Dictation.isBusy() -> "Wait until the dictation has finished."
        LocalWhisper.state.value.busy -> "Wait until the recording has been transcribed."
        else -> null
    }

    /** Downloads one model (blocking; call off the main thread). */
    fun download(ctx: Context, e: Entry) {
        if (installed(ctx, e)) return
        inUse()?.let { throw IllegalStateException(it) }
        val f = file(ctx, e)
        val part = File(f.parentFile, f.name + ".settings.part")
        synchronized(cancelled) { cancelled.remove(e.id) }
        downloading.value = downloading.value + (e.id to 0f)
        try {
            val client = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(5, TimeUnit.MINUTES).build()
            client.newCall(Request.Builder().url(e.model.url).build()).execute().use { r ->
                check(r.isSuccessful) { "Could not download the speech model (HTTP ${r.code})." }
                val body = r.body ?: error("Empty download.")
                val len = body.contentLength().takeIf { it > 0 } ?: e.model.bytes
                body.byteStream().use { input ->
                    part.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        var got = 0L; var shown = 0L
                        while (true) {
                            check(synchronized(cancelled) { e.id !in cancelled }) { "Cancelled." }
                            val k = input.read(buf); if (k < 0) break
                            out.write(buf, 0, k); got += k
                            if (got - shown > 1_000_000) { shown = got; downloading.value = downloading.value + (e.id to (got.toFloat() / len).coerceAtMost(0.99f)) }
                        }
                    }
                }
            }
            check(part.length() > e.model.bytes * 9 / 10) { "The download was incomplete." }
            if (!installed(ctx, e)) check(part.renameTo(f)) { "Could not save the speech model." }
            changes.value++
        } finally {
            part.delete()
            downloading.value = downloading.value - e.id
        }
    }

    fun cancel(e: Entry) { synchronized(cancelled) { cancelled.add(e.id) } }

    // ---- for the web view's Settings → Voice: downloads run here in the background, errors are kept to show.

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** id (model file or voice id) → the last failed download's message. */
    val errors = MutableStateFlow<Map<String, String>>(emptyMap())

    fun startDownload(ctx: Context, id: String) {
        val app = ctx.applicationContext
        val model = catalog.firstOrNull { it.id == id }
        val voice = PiperVoices.catalog.firstOrNull { it.id == id }
        require(model != null || voice != null) { "No such model or voice." }
        if (model != null) inUse()?.let { throw IllegalArgumentException(it) }
        if (id in downloading.value || (voice != null && voice.pkg in PiperVoices.downloading.value)) return
        errors.value = errors.value - id
        scope.launch {
            runCatching { if (model != null) download(app, model) else PiperVoices.install(app, id) }
                .onFailure { t -> if (t.message != "Cancelled.") errors.value = errors.value + (id to (t.message ?: "The download failed.")) }
        }
    }

    /** Everything Settings → Voice shows, for the web view. */
    fun json(ctx: Context): JSONObject {
        val err = errors.value
        val models = JSONArray()
        catalog.forEach { m ->
            models.put(JSONObject().put("id", m.id).put("label", m.label).put("lang", m.lang).put("fast", m.fast).put("usedFor", m.usedFor)
                .put("sizeMb", m.sizeMb).put("installed", installed(ctx, m)).put("bytes", bytesOnDevice(ctx, m))
                .put("downloading", downloading.value[m.id]?.toDouble() ?: JSONObject.NULL).put("error", err[m.id] ?: JSONObject.NULL))
        }
        val voices = JSONArray()
        PiperVoices.catalog.forEach { v ->
            voices.put(JSONObject().put("id", v.id).put("label", v.label).put("lang", v.lang).put("sizeMb", v.sizeMb).put("pkg", v.pkg).put("kokoro", v.kokoro)
                .put("installed", PiperVoices.installed(ctx, v.id)).put("bytes", PiperVoices.bytesOnDevice(ctx, v.id))
                .put("downloading", PiperVoices.downloading.value[v.pkg]?.toDouble() ?: JSONObject.NULL)
                .put("error", (err[v.id] ?: PiperVoices.catalog.filter { it.pkg == v.pkg }.firstNotNullOfOrNull { err[it.id] }) ?: JSONObject.NULL))
        }
        return JSONObject().put("models", models).put("voices", voices).put("voicesBytes", PiperVoices.totalBytes(ctx)).put("fast", Dictation.fast(ctx)).put("busy", inUse() ?: JSONObject.NULL)
            .put("chosen", JSONObject().put("en", ReadAloud.voiceFor(ctx, "en")).put("no", ReadAloud.voiceFor(ctx, "no")))
            .put("speed", ReadAloud.savedSpeed(ctx).toDouble())
            .put("samples", JSONObject().put("en", VoicePreview.sample("en")).put("no", VoicePreview.sample("no")))
    }

    fun remove(ctx: Context, e: Entry) {
        inUse()?.let { throw IllegalStateException(it) }
        file(ctx, e).delete()
        changes.value++
    }
}

/**
 * Settings → Voice: hear a Piper voice say a sentence before choosing it. Uses its own engine
 * (so a book being read aloud is not disturbed beyond a pause) and plays the sentence once.
 */
object VoicePreview {
    data class State(val id: String = "", val preparing: Boolean = false, val playing: Boolean = false, val error: String = "")

    val state = MutableStateFlow(State())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var player: MediaPlayer? = null
    @Volatile private var gen = 0

    fun sample(lang: String): String =
        if (lang == "no") "Slik høres denne stemmen ut når den leser boka høyt for deg. Ett, to, tre: kapittel fire begynner på side 112."
        else "This is how this voice sounds when it reads your books aloud. One, two, three: chapter four begins on page 112."

    fun play(ctx: Context, id: String, text: String) {
        stop()
        if (ReadAloud.state.value.playing) ReadAloud.pause()
        val my = ++gen
        val app = ctx.applicationContext
        state.value = State(id, preparing = true)
        scope.launch {
            var engine: com.k2fsa.sherpa.onnx.OfflineTts? = null
            try {
                check(PiperVoices.installed(app, id)) { "Download the voice first." }
                engine = PiperVoices.newEngine(app, id)
                val audio = engine.generate(text.trim().ifBlank { sample(PiperVoices.catalog.firstOrNull { it.id == id }?.lang ?: "en") }.take(600), PiperVoices.sidOf(id), ReadAloud.savedSpeed(app))
                if (my != gen) return@launch
                val f = File(app.cacheDir, "voice-preview.wav")
                writeWav(f, audio.samples, audio.sampleRate)
                val mp = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    setDataSource(f.absolutePath)
                    setOnCompletionListener { if (my == gen) { state.value = State(); release(); if (player === this) player = null } }
                    prepare()
                }
                if (my != gen) { mp.release(); return@launch }
                player = mp
                mp.start()
                state.value = State(id, playing = true)
            } catch (t: Throwable) {
                if (my == gen) state.value = State(id, error = t.message ?: "The voice could not be played.")
            } finally {
                runCatching { engine?.release() }
            }
        }
    }

    /** Says [text] with voice [id] into a WAV file (blocking), for the web view to play on the computer. */
    fun render(ctx: Context, id: String, text: String): File {
        val app = ctx.applicationContext
        require(PiperVoices.catalog.any { it.id == id }) { "No such voice." }
        require(PiperVoices.installed(app, id)) { "Download the voice first." }
        val engine = PiperVoices.newEngine(app, id)
        try {
            val audio = engine.generate(text.trim().ifBlank { sample(PiperVoices.catalog.first { it.id == id }.lang) }.take(600), PiperVoices.sidOf(id), ReadAloud.savedSpeed(app))
            return File(app.cacheDir, "voice-preview-web.wav").also { writeWav(it, audio.samples, audio.sampleRate) }
        } finally { runCatching { engine.release() } }
    }

    fun stop() {
        gen++
        runCatching { player?.stop() }; runCatching { player?.release() }; player = null
        state.value = State()
    }

    private fun writeWav(f: File, samples: FloatArray, rate: Int) {
        val data = ByteArray(samples.size * 2)
        for (i in samples.indices) { val x = (samples[i].coerceIn(-1f, 1f) * 32767).toInt(); data[2 * i] = (x and 0xff).toByte(); data[2 * i + 1] = (x shr 8 and 0xff).toByte() }
        RandomAccessFile(f, "rw").use { w ->
            fun i32(v: Int) { w.write(v and 0xff); w.write(v shr 8 and 0xff); w.write(v shr 16 and 0xff); w.write(v shr 24 and 0xff) }
            fun i16(v: Int) { w.write(v and 0xff); w.write(v shr 8 and 0xff) }
            w.setLength(0); w.writeBytes("RIFF"); i32(36 + data.size); w.writeBytes("WAVEfmt "); i32(16); i16(1); i16(1); i32(rate); i32(rate * 2); i16(2); i16(16)
            w.writeBytes("data"); i32(data.size); w.write(data)
        }
    }
}
