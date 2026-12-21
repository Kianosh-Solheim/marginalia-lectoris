package com.example.reader

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteOrder

/**
 * Converts an audio file Apple Books cannot play (OGG, Opus, FLAC, WAV) to M4A (AAC-LC, mono, 64 kbit/s, which
 * is plenty for speech), with Android's own decoders and AAC encoder; Opus without a decoder on the tablet is
 * decoded in the app ([OggOpusPcm]). The length stays the same, so the sync map's times still fit.
 */
object AudioToM4a {
    private const val AAC = MediaFormat.MIMETYPE_AUDIO_AAC
    private val AAC_RATES = setOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
    private const val BIT_RATE = 64_000

    /** [note]: said when Android's decoder fails and the slower in-app one takes over (with why). */
    fun convert(src: File, out: File, note: (String) -> Unit = {}, progress: (Double) -> Unit = {}) {
        out.parentFile?.mkdirs()
        val tmp = File(out.parentFile, ".${out.name}.part").apply { delete() }
        try {
            val mime = runCatching {
                val ex = MediaExtractor()
                try {
                    ex.setDataSource(src.absolutePath)
                    (0 until ex.trackCount).firstNotNullOfOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.takeIf { m -> m.startsWith("audio/") } }
                } finally { ex.release() }
            }.getOrNull()
            val opus = src.extension.equals("opus", true) || mime.equals(MediaFormat.MIMETYPE_AUDIO_OPUS, true)
            val hasDecoder = mime != null && runCatching {
                MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.any { !it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, true) } }
            }.getOrDefault(false)
            if (opus && !hasDecoder) {
                decodeOpusInApp(src, tmp, progress)
            } else {
                requireNotNull(mime) { "Android cannot open “${src.name}” as audio." }
                try {
                    decodeWithAndroid(src, tmp, progress)
                } catch (t: Throwable) {
                    // Android's decoder failed (some phones' Opus decoders, or the system taking the codec back in
                    // power saving): Opus is decoded in the app instead, other audio is tried once more.
                    android.util.Log.w("AudioToM4a", "Android's decoder failed for ${src.name}: ${describe(t)}", t)
                    note("Android’s decoder failed (${describe(t)}), so the app converts it itself, which is slower")
                    tmp.delete()
                    if (opus) decodeOpusInApp(src, tmp, progress) else decodeWithAndroid(src, tmp, progress)
                }
            }
            progress(1.0)
            if (out.exists()) out.delete()
            if (!tmp.renameTo(out)) { tmp.copyTo(out, overwrite = true); tmp.delete() }
        } catch (t: Throwable) {
            tmp.delete()
            throw IllegalStateException("Could not convert “${src.name}” to M4A: ${describe(t)}", t)
        }
    }

    /**
     * Opus decoded in the app (pure Java, so slower than Android's own decoder): straight to 24 kHz, which halves
     * both the decoding and the AAC encoding and keeps everything a voice needs (up to 12 kHz).
     */
    private fun decodeOpusInApp(src: File, target: File, progress: (Double) -> Unit) {
        val w = AacWriter(target, 24_000)
        try { OggOpusPcm.decodeAll(src, progress, rate = 24_000) { pcm, n -> w.write(pcm, n) }; w.finish() } finally { w.release() }
    }

    /**
     * What went wrong, in full: the kind of error, its message (often empty from Android's codecs), a codec's
     * error code and diagnostics, and what caused it.
     */
    fun describe(t: Throwable): String {
        val parts = ArrayList<String>()
        var e: Throwable? = t; var depth = 0
        while (e != null && depth++ < 4) {
            val msg = e.message?.trim().orEmpty()
            val extra = (e as? MediaCodec.CodecException)?.let { c ->
                listOfNotNull("code ${c.errorCode}", c.diagnosticInfo?.takeIf { it.isNotBlank() },
                    if (c.isTransient) "temporary" else null, if (android.os.Build.VERSION.SDK_INT >= 23 && c.errorCode == MediaCodec.CodecException.ERROR_RECLAIMED) "the system took the codec back" else null).joinToString(", ")
            }
            parts += e.javaClass.simpleName + (if (msg.isNotEmpty()) ": $msg" else "") + (if (!extra.isNullOrBlank()) " ($extra)" else "")
            e = e.cause?.takeIf { it !== e }
        }
        return parts.joinToString(" ← ")
    }

    private fun decodeWithAndroid(src: File, target: File, progress: (Double) -> Unit) {
        val ex = MediaExtractor()
        ex.setDataSource(src.absolutePath)
        val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            ?: run { ex.release(); error("no audio track") }
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        val durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
        val codec = try { MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!) } catch (t: Throwable) { ex.release(); throw t }
        try { codec.configure(fmt, null, null, 0); codec.start() } catch (t: Throwable) { codec.release(); ex.release(); throw t }
        fun intOf(f: MediaFormat, key: String, def: Int) = if (f.containsKey(key)) runCatching { f.getInteger(key) }.getOrDefault(def) else def
        var rate = intOf(fmt, MediaFormat.KEY_SAMPLE_RATE, 44_100).takeIf { it > 0 } ?: 44_100
        var channels = intOf(fmt, MediaFormat.KEY_CHANNEL_COUNT, 1).coerceAtLeast(1)
        var floats = false
        var writer: AacWriter? = null
        var resampler: Resampler? = null
        var mono = ShortArray(8192)
        var lastReport = 0L
        try {
            val info = MediaCodec.BufferInfo()
            var inputDone = false; var outputDone = false; var idle = 0
            while (!outputDone) {
                if (inputDone && ++idle > 3000) error("the decoder stopped giving sound")
                if (!inputDone) {
                    val ib = codec.dequeueInputBuffer(10_000)
                    if (ib >= 0) {
                        val buf = codec.getInputBuffer(ib)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) { codec.queueInputBuffer(ib, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { codec.queueInputBuffer(ib, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val ob = codec.dequeueOutputBuffer(info, 10_000)
                if (ob == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    rate = intOf(f, MediaFormat.KEY_SAMPLE_RATE, rate).takeIf { it > 0 } ?: rate
                    channels = intOf(f, MediaFormat.KEY_CHANNEL_COUNT, channels).coerceAtLeast(1)
                    floats = intOf(f, "pcm-encoding", 2) == 4
                } else if (ob >= 0) {
                    idle = 0
                    val buf = codec.getOutputBuffer(ob)!!.order(ByteOrder.nativeOrder())
                    buf.position(info.offset); buf.limit(info.offset + info.size)
                    val sb = if (floats) null else buf.asShortBuffer()
                    val fb = if (floats) buf.asFloatBuffer() else null
                    val frames = (sb?.remaining() ?: fb!!.remaining()) / channels
                    if (frames > 0) {
                        if (writer == null) {
                            val outRate = if (rate in AAC_RATES) rate else if (rate > 48_000) 48_000 else 44_100
                            writer = AacWriter(target, outRate)
                            if (outRate != rate) resampler = Resampler(rate, outRate)
                        }
                        if (mono.size < frames) mono = ShortArray(frames)
                        for (fi in 0 until frames) {
                            var acc = 0f
                            for (c in 0 until channels) acc += if (sb != null) sb.get(fi * channels + c).toFloat() else fb!!.get(fi * channels + c) * 32767f
                            mono[fi] = (acc / channels).toInt().coerceIn(-32768, 32767).toShort()
                        }
                        val r = resampler
                        if (r != null) r.process(mono, frames) { s, n -> writer!!.write(s, n) } else writer!!.write(mono, frames)
                    }
                    codec.releaseOutputBuffer(ob, false)
                    if (durationUs > 0 && info.presentationTimeUs - lastReport > 30_000_000) { lastReport = info.presentationTimeUs; progress((info.presentationTimeUs.toDouble() / durationUs).coerceIn(0.0, 0.99)) }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
            checkNotNull(writer) { "no sound in the file" }.finish()
        } finally {
            runCatching { codec.stop() }; codec.release(); ex.release()
            writer?.release()
        }
    }

    /** Linear resampling of mono 16-bit sound, piece by piece. */
    private class Resampler(inRate: Int, outRate: Int) {
        private val step = inRate.toDouble() / outRate
        private var pos = 0.0          // the next output sample's place, in input samples counted from [base]
        private var prev = 0f; private var havePrev = false
        private var out = ShortArray(8192)
        fun process(src: ShortArray, n: Int, emit: (ShortArray, Int) -> Unit) {
            var k = 0
            // Input sample i of this piece is at place i; the previous piece's last sample is at place -1.
            while (true) {
                val i = kotlin.math.floor(pos).toInt()
                if (i + 1 > n - 1) break
                val a = if (i < 0) (if (havePrev) prev else src[0].toFloat()) else src[i].toFloat()
                val b = src[i + 1].toFloat()
                val frac = (pos - i).toFloat()
                if (k == out.size) { emit(out, k); k = 0 }
                out[k++] = (a + (b - a) * frac).toInt().coerceIn(-32768, 32767).toShort()
                pos += step
            }
            if (k > 0) emit(out, k)
            if (n > 0) { prev = src[n - 1].toFloat(); havePrev = true }
            pos -= n
        }
    }

    /** Mono 16-bit sound in, an M4A file (AAC-LC) out. */
    private class AacWriter(target: File, private val rate: Int) {
        private val codec: MediaCodec = MediaCodec.createEncoderByType(AAC)
        private val muxer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private var track = -1
        private var muxing = false
        private var samples = 0L
        private val info = MediaCodec.BufferInfo()

        init {
            val f = MediaFormat.createAudioFormat(AAC, rate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 16)
            }
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        }

        fun write(pcm: ShortArray, n: Int) {
            var off = 0
            while (off < n) {
                val ib = codec.dequeueInputBuffer(10_000)
                if (ib >= 0) {
                    val buf = codec.getInputBuffer(ib)!!.order(ByteOrder.nativeOrder())
                    buf.clear()
                    val k = minOf(n - off, buf.remaining() / 2)
                    buf.asShortBuffer().put(pcm, off, k)
                    codec.queueInputBuffer(ib, 0, k * 2, samples * 1_000_000L / rate, 0)
                    samples += k; off += k
                }
                drain(false)
            }
        }

        fun finish() {
            var queued = false
            var turns = 0
            while (!queued) {
                val ib = codec.dequeueInputBuffer(10_000)
                if (ib >= 0) { codec.queueInputBuffer(ib, 0, 0, samples * 1_000_000L / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM); queued = true }
                else drain(false)
                check(++turns < 3000) { "the encoder does not take more sound" }
            }
            drain(true)
        }

        private fun drain(toEnd: Boolean) {
            var turns = 0
            while (true) {
                val ob = codec.dequeueOutputBuffer(info, if (toEnd) 10_000 else 0)
                when {
                    ob == MediaCodec.INFO_TRY_AGAIN_LATER -> { if (!toEnd || ++turns > 3000) return }
                    ob == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { track = muxer.addTrack(codec.outputFormat); muxer.start(); muxing = true }
                    ob >= 0 -> {
                        val buf = codec.getOutputBuffer(ob)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && muxing) { buf.position(info.offset); buf.limit(info.offset + info.size); muxer.writeSampleData(track, buf, info) }
                        codec.releaseOutputBuffer(ob, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }

        fun release() {
            runCatching { codec.stop() }; runCatching { codec.release() }
            runCatching { if (muxing) muxer.stop() }; runCatching { muxer.release() }
        }
    }
}
