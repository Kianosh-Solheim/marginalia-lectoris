package com.example.reader

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteOrder
import java.util.Locale

/**
 * Audio made playable in Apple Books: an EPUB there may only carry MP3 or AAC (in .m4a). [needsConverting] says
 * whether a file must change; [toM4a] turns any audio Android (or the app's own Opus decoder) can read into
 * AAC-LC in an .m4a, keeping its sample rate and its length, so the sync times in the SMIL files stay right.
 */
object AacTranscoder {
    private val AAC_RATES = intArrayOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)

    /** The file's audio type as Android sees it ("audio/mpeg", "audio/mp4a-latm", …), or null. */
    fun mimeOf(f: File): String? = runCatching {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(f.absolutePath)
            (0 until ex.trackCount).firstNotNullOfOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.takeIf { m -> m.startsWith("audio/") } }
        } finally { ex.release() }
    }.getOrNull()

    /** True unless the file is already MP3, or AAC in an MP4 container (.m4a/.m4b/.mp4), which Apple Books plays. */
    fun needsConverting(f: File): Boolean {
        val ext = f.extension.lowercase(Locale.ROOT)
        val mime = mimeOf(f)?.lowercase(Locale.ROOT)
        if (ext == "mp3" && (mime == null || mime == "audio/mpeg")) return false
        if (ext in setOf("m4a", "m4b", "mp4") && mime == "audio/mp4a-latm") return false
        return true
    }

    /** Writes [src] as AAC in [dst] (.m4a). [progress] gets 0–100. */
    fun toM4a(src: File, dst: File, progress: (Int) -> Unit = {}) {
        dst.parentFile?.mkdirs()
        val opus = src.extension.lowercase(Locale.ROOT) in setOf("opus", "ogg", "oga") &&
            runCatching { OggAudio.packets(src, 1).firstOrNull()?.let { String(it, 0, 8, Charsets.ISO_8859_1) == "OpusHead" } }.getOrNull() == true
        val mime = mimeOf(src)
        val decoders = if (mime == null) emptyList() else runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, ignoreCase = true) } }
                .sortedBy { if (it.name.startsWith("c2.android.") || it.name.startsWith("OMX.google.")) 0 else 1 }
                .map { it.name }
        }.getOrDefault(emptyList())
        val errors = ArrayList<String>()
        for (name in (if (mime != null) listOf<String?>(null) + decoders else emptyList())) {
            try { Writer(dst).use { w -> decodeWith(src, name, w, progress) }; return }
            catch (t: Throwable) { dst.delete(); if (t is AudiobookEpub.Cancelled) throw t; errors += "${name ?: "default decoder"}: ${t.message ?: t.javaClass.simpleName}" }
        }
        if (opus) {
            try {
                val total = runCatching { OggAudio.durationMs(src) }.getOrDefault(0L).coerceAtLeast(1) * 48
                var done = 0L; var last = -1
                Writer(dst).use { w ->
                    OggOpusPcm.stream(src) { pcm, frames, ch ->
                        w.write(pcm, frames, 48_000, ch)
                        done += frames
                        val pc = (done * 100 / total).toInt().coerceIn(0, 100); if (pc != last) { last = pc; progress(pc) }
                    }
                }
                return
            } catch (t: Throwable) { dst.delete(); if (t is AudiobookEpub.Cancelled) throw t; errors += "in the app: ${t.message ?: t.javaClass.simpleName}" }
        }
        throw IllegalStateException("Could not convert “${src.name}” to AAC. " + errors.distinct().joinToString("; ").ifBlank { "Android cannot read it." })
    }

    private fun decodeWith(src: File, codecName: String?, w: Writer, progress: (Int) -> Unit) {
        val ex = MediaExtractor()
        ex.setDataSource(src.absolutePath)
        val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            ?: run { ex.release(); error("No audio in the file.") }
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1) else 1L
        val codec = try { if (codecName != null) MediaCodec.createByCodecName(codecName) else MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!) }
            catch (t: Throwable) { ex.release(); throw t }
        try { codec.configure(fmt, null, null, 0); codec.start() } catch (t: Throwable) { codec.release(); ex.release(); throw t }
        fun intOf(f: MediaFormat, key: String, def: Int) = if (f.containsKey(key)) runCatching { f.getInteger(key) }.getOrDefault(def) else def
        var rate = intOf(fmt, MediaFormat.KEY_SAMPLE_RATE, 44_100).takeIf { it > 0 } ?: 44_100
        var channels = intOf(fmt, MediaFormat.KEY_CHANNEL_COUNT, 1).coerceAtLeast(1)
        var floats = false
        var shorts = ShortArray(0)
        var last = -1
        try {
            val info = MediaCodec.BufferInfo()
            var inputDone = false; var outputDone = false; var idle = 0
            while (!outputDone) {
                if (inputDone && ++idle > 600) error("the decoder stopped giving sound")
                if (!inputDone) {
                    val ib = codec.dequeueInputBuffer(10_000)
                    if (ib >= 0) {
                        val n = ex.readSampleData(codec.getInputBuffer(ib)!!, 0)
                        if (n < 0) { codec.queueInputBuffer(ib, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else {
                            codec.queueInputBuffer(ib, 0, n, ex.sampleTime, 0)
                            val pc = (ex.sampleTime * 100 / durUs).toInt().coerceIn(0, 100); if (pc != last) { last = pc; progress(pc) }
                            ex.advance()
                        }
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
                    val count = if (floats) info.size / 4 else info.size / 2
                    if (shorts.size < count) shorts = ShortArray(count)
                    if (floats) { val fb = buf.asFloatBuffer(); for (i in 0 until count) shorts[i] = (fb.get(i) * 32767f).toInt().coerceIn(-32768, 32767).toShort() }
                    else buf.asShortBuffer().get(shorts, 0, count)
                    codec.releaseOutputBuffer(ob, false)
                    if (count > 0) w.write(shorts, count / channels, rate, channels)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
        } finally { runCatching { codec.stop() }; codec.release(); ex.release() }
    }

    /**
     * PCM in, AAC in an .m4a out. Started by the first sound it gets (its rate and channels); more than two
     * channels are mixed down to two, and a rate AAC does not have is resampled to 44.1 kHz.
     */
    private class Writer(private val dst: File) : AutoCloseable {
        private var enc: MediaCodec? = null
        private var mux: MediaMuxer? = null
        private var track = -1
        private var outRate = 0; private var outCh = 0; private var inRate = 0
        private var frames = 0L                  // frames given to the encoder
        private var pending = ShortArray(0); private var pendingFrames = 0
        private var rsPos = 0.0; private var rsPrev = ShortArray(2); private var rsHave = false; private var rsIndex = 0L
        private val info = MediaCodec.BufferInfo()

        private fun start(rate: Int, ch: Int) {
            inRate = rate
            outRate = if (rate in AAC_RATES) rate else 44_100
            outCh = ch.coerceIn(1, 2)
            val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, outRate, outCh).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, if (outCh == 1) 64_000 else 96_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 16)
            }
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply { configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); start() }
            mux = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            pending = ShortArray(outRate / 10 * outCh)   // 100 ms
        }

        fun write(pcm: ShortArray, n: Int, rate: Int, ch: Int) {
            if (enc == null) start(rate, ch)
            for (i in 0 until n) {
                // mix to the output's channels
                val a: Int; val b: Int
                if (outCh == 1) { var s = 0; for (c in 0 until ch) s += pcm[i * ch + c]; a = s / ch; b = a }
                else if (ch == 1) { a = pcm[i].toInt(); b = a }
                else { a = pcm[i * ch].toInt(); b = pcm[i * ch + 1].toInt() }
                if (inRate == outRate) put(a, b)
                else {
                    // linear resampling across buffers
                    val step = inRate.toDouble() / outRate
                    val pa = if (rsHave) rsPrev[0].toInt() else a; val pb = if (rsHave) rsPrev[1].toInt() else b
                    while (rsPos <= rsIndex) {
                        val fr = (rsPos - (rsIndex - 1)).coerceIn(0.0, 1.0)
                        put((pa + (a - pa) * fr).toInt(), (pb + (b - pb) * fr).toInt())
                        rsPos += step
                    }
                    rsPrev[0] = a.toShort(); rsPrev[1] = b.toShort(); rsHave = true; rsIndex++
                }
            }
        }

        private fun put(a: Int, b: Int) {
            pending[pendingFrames * outCh] = a.coerceIn(-32768, 32767).toShort()
            if (outCh == 2) pending[pendingFrames * 2 + 1] = b.coerceIn(-32768, 32767).toShort()
            if (++pendingFrames * outCh == pending.size) flush(false)
        }

        private fun flush(end: Boolean) {
            val e = enc ?: return
            var off = 0
            val total = pendingFrames * outCh
            while (off < total || end) {
                val ib = e.dequeueInputBuffer(10_000)
                if (ib >= 0) {
                    val buf = e.getInputBuffer(ib)!!.order(ByteOrder.nativeOrder())
                    val room = buf.remaining() / 2 / outCh * outCh
                    val k = minOf(room, total - off)
                    buf.asShortBuffer().put(pending, off, k)
                    val pts = frames * 1_000_000L / outRate
                    frames += k / outCh; off += k
                    val last = end && off >= total
                    e.queueInputBuffer(ib, 0, k * 2, pts, if (last) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    if (last) { drain(true); break }
                }
                drain(false)
            }
            pendingFrames = 0
        }

        private fun drain(toEnd: Boolean) {
            val e = enc ?: return
            var idle = 0
            while (true) {
                val ob = e.dequeueOutputBuffer(info, 10_000)
                when {
                    ob == MediaCodec.INFO_TRY_AGAIN_LATER -> { if (!toEnd || ++idle > 600) return }
                    ob == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { track = mux!!.addTrack(e.outputFormat); mux!!.start() }
                    ob >= 0 -> {
                        idle = 0
                        val buf = e.getOutputBuffer(ob)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && track >= 0) { buf.position(info.offset); buf.limit(info.offset + info.size); mux!!.writeSampleData(track, buf, info) }
                        e.releaseOutputBuffer(ob, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }

        override fun close() {
            try { if (enc != null) flush(true) }
            finally {
                runCatching { enc?.stop() }; runCatching { enc?.release() }
                runCatching { if (track >= 0) mux?.stop() }; runCatching { mux?.release() }
            }
            check(track >= 0) { "no sound came out of the file" }
        }
    }
}
