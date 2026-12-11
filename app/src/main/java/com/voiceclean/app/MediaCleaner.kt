package com.voiceclean.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class CleanException(message: String) : IOException(message)

data class CleanResult(val uri: Uri, val displayName: String, val isVideo: Boolean, val folder: String)

/**
 * Full pipeline:
 *   1. decode the audio track -> mono float -> native engine (denoise / de-reverb / EQ / compressor) -> temp file
 *   2. find the gain that hits the target loudness through the limiter
 *   3. limiter -> AAC encoder
 *   4. mux the untouched original video track with the new audio, save to the gallery
 */
class MediaCleaner(private val ctx: Context) {

    fun interface Progress {
        fun update(fraction: Float, stage: Int)
    }

    companion object {
        const val STAGE_CLEAN = 0
        const val STAGE_LEVEL = 1
        const val STAGE_ENCODE = 2
        const val STAGE_SAVE = 3

        private const val OUT_RATE = 48000
        private const val OUT_CHANNELS = 2
        private const val OUT_BITRATE = 192_000
        private const val CEILING_DB = -1.5f
        private const val TIMEOUT_US = 10_000L
    }

    private class EncodedFrame(val size: Int, val ptsUs: Long, val flags: Int)

    suspend fun process(input: Uri, displayName: String, s: CleanSettings, progress: Progress): CleanResult =
        withContext(Dispatchers.Default) {
            val work = File(ctx.cacheDir, "work").apply { mkdirs() }
            work.listFiles()?.forEach { it.delete() }
            val midFile = File(work, "clean.f32")
            val aacFile = File(work, "audio.aac")
            val outFile = File(work, "out.mp4")
            try {
                val probe = probe(input)
                var last = -1f
                val report: (Float, Int) -> Unit = { f, stage ->
                    if (abs(f - last) >= 0.004f || f >= 1f) {
                        last = f
                        progress.update(f, stage)
                    }
                }

                // 1. clean
                val clean = decodeAndClean(input, probe, s, midFile) { report(it * 0.62f, STAGE_CLEAN) }
                if (clean.samples < OUT_RATE / 10) throw CleanException(ctx.getString(R.string.err_too_short))

                // 2. loudness calibration through the limiter
                val gainDb = calibrateGain(midFile, clean.loudness, s.targetLufs) { report(0.62f + it * 0.08f, STAGE_LEVEL) }

                // 3. encode
                val (encFormat, frames) = encode(midFile, gainDb, clean.startUs, clean.samples, aacFile) {
                    report(0.70f + it * 0.20f, STAGE_ENCODE)
                }

                // 4. mux + save
                mux(input, probe, encFormat, frames, aacFile, outFile) { report(0.90f + it * 0.07f, STAGE_SAVE) }
                val result = saveToGallery(outFile, displayName, probe.videoTrack >= 0)
                report(1f, STAGE_SAVE)
                result
            } finally {
                midFile.delete(); aacFile.delete(); outFile.delete()
            }
        }

    // ------------------------------------------------------------------ probe

    private class Probe(
        val audioTrack: Int, val audioFormat: MediaFormat,
        val videoTrack: Int, val videoFormat: MediaFormat?,
        val durationUs: Long, val rotation: Int,
    )

    private fun extractor(uri: Uri) = MediaExtractor().apply {
        try {
            setDataSource(ctx, uri, null)
        } catch (e: Exception) {
            release(); throw CleanException(ctx.getString(R.string.err_open))
        }
    }

    private fun probe(uri: Uri): Probe {
        val ex = extractor(uri)
        try {
            var a = -1; var v = -1
            var aFmt: MediaFormat? = null; var vFmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (a < 0 && mime.startsWith("audio/")) { a = i; aFmt = f }
                if (v < 0 && mime.startsWith("video/")) { v = i; vFmt = f }
            }
            if (a < 0 || aFmt == null) throw CleanException(ctx.getString(R.string.err_no_audio))
            var dur = if (aFmt.containsKey(MediaFormat.KEY_DURATION)) aFmt.getLong(MediaFormat.KEY_DURATION) else 0L
            if (vFmt != null && vFmt.containsKey(MediaFormat.KEY_DURATION)) dur = max(dur, vFmt.getLong(MediaFormat.KEY_DURATION))
            var rotation = 0
            if (v >= 0) {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(ctx, uri)
                    rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    if (dur <= 0) dur = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000
                } catch (_: Exception) {
                } finally {
                    runCatching { r.release() }
                }
            }
            return Probe(a, aFmt, v, vFmt, dur, rotation)
        } finally {
            ex.release()
        }
    }

    // ------------------------------------------------------------- 1. decode + clean

    private class CleanOut(val samples: Long, val loudness: Double, val startUs: Long)

    private suspend fun decodeAndClean(
        uri: Uri, probe: Probe, s: CleanSettings, midFile: File, onProgress: (Float) -> Unit,
    ): CleanOut {
        val ex = extractor(uri)
        ex.selectTrack(probe.audioTrack)
        val inFmt = probe.audioFormat
        val mime = inFmt.getString(MediaFormat.KEY_MIME)!!
        val dec = try {
            MediaCodec.createDecoderByType(mime).also { it.configure(inFmt, null, null, 0); it.start() }
        } catch (e: Exception) {
            ex.release(); throw CleanException(ctx.getString(R.string.err_codec, mime))
        }

        var engine = 0L
        var rate = if (inFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
        var channels = if (inFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1
        var floatPcm = false
        var startUs = -1L
        var written = 0L
        var mono = FloatArray(8192)
        var out = FloatArray(0)
        val bytes = ByteBuffer.allocate(65536 * 4).order(ByteOrder.LITTLE_ENDIAN)
        val sink = BufferedOutputStream(FileOutputStream(midFile), 1 shl 20)

        fun writeFloats(src: FloatArray, n: Int) {
            var off = 0
            while (off < n) {
                val k = min(n - off, 65536)
                bytes.clear()
                bytes.asFloatBuffer().put(src, off, k)
                sink.write(bytes.array(), 0, k * 4)
                off += k
            }
            written += n
        }

        fun pushMono(n: Int) {
            if (engine == 0L) {
                engine = NativeDsp.engineCreate(rate, s.denoise, s.dereverb, s.voice, s.level)
                if (engine == 0L) throw CleanException(ctx.getString(R.string.err_rate, rate))
            }
            val need = NativeDsp.engineMaxOut(engine, n)
            if (out.size < need) out = FloatArray(need)
            val w = NativeDsp.engineProcess(engine, mono, n, out)
            if (w < 0) throw CleanException(ctx.getString(R.string.err_internal))
            writeFloats(out, w)
        }

        try {
            val info = MediaCodec.BufferInfo()
            var inEos = false
            var outEos = false
            var idle = 0
            while (!outEos) {
                currentCoroutineContext().ensureActive()
                if (!inEos) {
                    val ii = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (ii >= 0) {
                        val buf = dec.getInputBuffer(ii)!!
                        val sz = ex.readSampleData(buf, 0)
                        if (sz < 0) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inEos = true
                        } else {
                            dec.queueInputBuffer(ii, 0, sz, max(0L, ex.sampleTime), 0)
                            ex.advance()
                        }
                    }
                }
                val oi = dec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = dec.outputFormat
                        if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        floatPcm = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                    }
                    oi >= 0 -> {
                        idle = 0
                        val ob = dec.getOutputBuffer(oi)
                        if (ob != null && info.size > 0) {
                            if (startUs < 0) startUs = info.presentationTimeUs
                            ob.position(info.offset); ob.limit(info.offset + info.size)
                            val ch = max(1, channels)
                            val frames = info.size / ((if (floatPcm) 4 else 2) * ch)
                            if (mono.size < frames) mono = FloatArray(frames)
                            if (floatPcm) {
                                val fb = ob.slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                                for (i in 0 until frames) {
                                    var acc = 0f
                                    for (c in 0 until ch) acc += fb.get(i * ch + c)
                                    mono[i] = acc / ch
                                }
                            } else {
                                val sb = ob.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                val scale = 1f / (32768f * ch)
                                for (i in 0 until frames) {
                                    var acc = 0
                                    for (c in 0 until ch) acc += sb.get(i * ch + c).toInt()
                                    mono[i] = acc * scale
                                }
                            }
                            pushMono(frames)
                            if (probe.durationUs > 0)
                                onProgress(((info.presentationTimeUs - max(0L, startUs)).toFloat() / probe.durationUs).coerceIn(0f, 1f))
                        }
                        dec.releaseOutputBuffer(oi, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outEos = true
                    }
                    else -> if (inEos && ++idle > 500) outEos = true   // decoder stalled after EOS (5 s)
                }
            }
            if (engine == 0L) throw CleanException(ctx.getString(R.string.err_no_audio))
            val tail = FloatArray(NativeDsp.engineFlushMax(engine))
            val w = NativeDsp.engineFlush(engine, tail)
            if (w > 0) writeFloats(tail, w)
            onProgress(1f)
            return CleanOut(written, NativeDsp.engineLoudness(engine), max(0L, startUs))
        } catch (e: CleanException) {
            throw e
        } catch (e: IllegalStateException) {
            throw CleanException(ctx.getString(R.string.err_codec, mime))
        } finally {
            runCatching { sink.close() }
            runCatching { dec.stop() }; runCatching { dec.release() }
            ex.release()
            if (engine != 0L) NativeDsp.engineDestroy(engine)
        }
    }

    // ------------------------------------------------------------ 2. loudness calibration

    /** Streams the cleaned audio through gain + limiter, `pull` returns -1 at the end. */
    private class LimitedSource(file: File, gainDb: Float) : AutoCloseable {
        private val input = DataInputStream(BufferedInputStream(FileInputStream(file), 1 shl 20))
        private val handle = NativeDsp.limiterCreate(gainDb, CEILING_DB)
        private val raw = ByteArray(16384 * 4)
        private val inBuf = FloatArray(16384)
        private var outBuf = FloatArray(16384)
        private var outLen = 0
        private var outPos = 0
        private var eof = false
        private var flushed = false

        val loudness: Double get() = NativeDsp.limiterLoudness(handle)

        private fun refill(): Boolean {
            while (outPos >= outLen) {
                if (flushed) return false
                outPos = 0
                if (!eof) {
                    var got = 0
                    while (got < raw.size) {
                        val r = input.read(raw, got, raw.size - got)
                        if (r < 0) { eof = true; break }
                        got += r
                    }
                    val n = got / 4
                    if (n > 0) {
                        ByteBuffer.wrap(raw, 0, n * 4).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(inBuf, 0, n)
                        outLen = NativeDsp.limiterProcess(handle, inBuf, n, outBuf)
                    } else outLen = 0
                } else {
                    if (outBuf.size < 512) outBuf = FloatArray(512)
                    outLen = NativeDsp.limiterFlush(handle, outBuf)
                    flushed = true
                }
            }
            return true
        }

        fun pull(dst: FloatArray, max: Int): Int {
            if (!refill()) return -1
            val k = min(max, outLen - outPos)
            System.arraycopy(outBuf, outPos, dst, 0, k)
            outPos += k
            return k
        }

        override fun close() {
            runCatching { input.close() }
            NativeDsp.limiterDestroy(handle)
        }
    }

    private suspend fun calibrateGain(mid: File, measured: Double, target: Float, onProgress: (Float) -> Unit): Float {
        if (measured <= -69.0) return 0f                // silence: nothing to normalise
        var gain = (target - measured).toFloat().coerceIn(-20f, 30f)
        val total = max(1L, mid.length() / 4)
        val buf = FloatArray(16384)
        for (iter in 0 until 3) {
            var done = 0L
            val l = LimitedSource(mid, gain).use { src ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = src.pull(buf, buf.size)
                    if (n < 0) break
                    done += n
                    onProgress(((iter + done.toFloat() / total) / 3f).coerceAtMost(1f))
                }
                src.loudness
            }
            val diff = (target - l).toFloat()
            if (abs(diff) < 0.3f) break
            gain = (gain + diff).coerceIn(-20f, 30f)
        }
        onProgress(1f)
        return gain
    }

    // --------------------------------------------------------------------- 3. encode

    private suspend fun encode(
        mid: File, gainDb: Float, startUs: Long, totalSamples: Long, aacFile: File, onProgress: (Float) -> Unit,
    ): Pair<MediaFormat, List<EncodedFrame>> {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, OUT_RATE, OUT_CHANNELS).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, OUT_BITRATE)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val enc = try {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                it.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); it.start()
            }
        } catch (e: Exception) {
            throw CleanException(ctx.getString(R.string.err_encoder))
        }
        val frames = ArrayList<EncodedFrame>()
        var outFormat: MediaFormat? = null
        val sink = BufferedOutputStream(FileOutputStream(aacFile), 1 shl 18)
        var chunk = ByteArray(8192)
        val mono = FloatArray(4096)
        var queued = 0L
        var lastPts = -1L

        try {
            LimitedSource(mid, gainDb).use { src ->
                val info = MediaCodec.BufferInfo()
                var inEos = false
                var outEos = false
                while (!outEos) {
                    currentCoroutineContext().ensureActive()
                    if (!inEos) {
                        val ii = enc.dequeueInputBuffer(TIMEOUT_US)
                        if (ii >= 0) {
                            val buf = enc.getInputBuffer(ii)!!
                            buf.clear()
                            buf.order(ByteOrder.LITTLE_ENDIAN)
                            val maxFrames = min(mono.size, buf.capacity() / (2 * OUT_CHANNELS))
                            val n = src.pull(mono, maxFrames)
                            val pts = startUs + queued * 1_000_000L / OUT_RATE
                            if (n < 0) {
                                enc.queueInputBuffer(ii, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inEos = true
                            } else {
                                for (i in 0 until n) {
                                    val v = (mono[i] * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
                                    buf.putShort(v); buf.putShort(v)
                                }
                                enc.queueInputBuffer(ii, 0, n * 2 * OUT_CHANNELS, pts, 0)
                                queued += n
                                if (totalSamples > 0) onProgress((queued.toFloat() / totalSamples).coerceAtMost(1f))
                            }
                        }
                    }
                    val oi = enc.dequeueOutputBuffer(info, TIMEOUT_US)
                    when {
                        oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outFormat = enc.outputFormat
                        oi >= 0 -> {
                            val ob = enc.getOutputBuffer(oi)
                            val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            if (ob != null && info.size > 0 && !isConfig) {
                                if (chunk.size < info.size) chunk = ByteArray(info.size)
                                ob.position(info.offset); ob.limit(info.offset + info.size)
                                ob.get(chunk, 0, info.size)
                                sink.write(chunk, 0, info.size)
                                val pts = if (info.presentationTimeUs <= lastPts) lastPts + 1 else info.presentationTimeUs
                                lastPts = pts
                                frames.add(EncodedFrame(info.size, pts, info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()))
                            }
                            enc.releaseOutputBuffer(oi, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outEos = true
                        }
                    }
                }
            }
        } finally {
            runCatching { sink.close() }
            runCatching { enc.stop() }; runCatching { enc.release() }
        }
        val f = outFormat ?: throw CleanException(ctx.getString(R.string.err_encoder))
        if (frames.isEmpty()) throw CleanException(ctx.getString(R.string.err_encoder))
        onProgress(1f)
        return f to frames
    }

    // ------------------------------------------------------------------------ 4. mux

    private suspend fun mux(
        input: Uri, probe: Probe, audioFormat: MediaFormat, frames: List<EncodedFrame>,
        aacFile: File, outFile: File, onProgress: (Float) -> Unit,
    ) {
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var vEx: MediaExtractor? = null
        var started = false
        val audioIn = DataInputStream(BufferedInputStream(FileInputStream(aacFile), 1 shl 18))
        try {
            var vTrack = -1
            if (probe.videoTrack >= 0 && probe.videoFormat != null) {
                if (probe.rotation in listOf(90, 180, 270)) muxer.setOrientationHint(probe.rotation)
                vTrack = try {
                    muxer.addTrack(probe.videoFormat)
                } catch (e: Exception) {
                    throw CleanException(ctx.getString(R.string.err_video_format))
                }
                vEx = extractor(input).also { it.selectTrack(probe.videoTrack) }
            }
            val aTrack = muxer.addTrack(audioFormat)
            muxer.start(); started = true

            val vf = probe.videoFormat
            var vCap = if (vf != null && vf.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
                vf.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 4 shl 20
            vCap = max(vCap, 1 shl 20)
            var vBuf = ByteBuffer.allocateDirect(vCap)
            var aBytes = ByteArray(8192)
            var aBuf = ByteBuffer.allocateDirect(8192)
            val info = MediaCodec.BufferInfo()
            var ai = 0
            var vHas = vEx != null
            val endUs = max(1L, frames.last().ptsUs)

            while (vHas || ai < frames.size) {
                currentCoroutineContext().ensureActive()
                val vPts = if (vHas) vEx!!.sampleTime else Long.MAX_VALUE
                if (vHas && vPts < 0) { vHas = false; continue }
                val aPts = if (ai < frames.size) frames[ai].ptsUs else Long.MAX_VALUE
                if (vHas && vPts <= aPts) {
                    val ex = vEx!!
                    val size = ex.sampleSize
                    if (size > vBuf.capacity()) vBuf = ByteBuffer.allocateDirect(size.toInt() + (1 shl 16))
                    vBuf.clear()
                    val n = ex.readSampleData(vBuf, 0)
                    if (n < 0) { vHas = false; continue }
                    val key = ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                    info.set(0, n, vPts, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(vTrack, vBuf, info)
                    vHas = ex.advance()
                    onProgress((vPts.toFloat() / endUs).coerceIn(0f, 1f))
                } else {
                    val fr = frames[ai++]
                    if (aBytes.size < fr.size) { aBytes = ByteArray(fr.size); aBuf = ByteBuffer.allocateDirect(fr.size) }
                    audioIn.readFully(aBytes, 0, fr.size)
                    aBuf.clear(); aBuf.put(aBytes, 0, fr.size); aBuf.flip()
                    info.set(0, fr.size, fr.ptsUs, fr.flags)
                    muxer.writeSampleData(aTrack, aBuf, info)
                    if (vEx == null) onProgress((fr.ptsUs.toFloat() / endUs).coerceIn(0f, 1f))
                }
            }
        } finally {
            runCatching { audioIn.close() }
            vEx?.release()
            if (started) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
        if (!outFile.exists() || outFile.length() == 0L) throw CleanException(ctx.getString(R.string.err_save))
    }

    // ----------------------------------------------------------------------- save

    private fun saveToGallery(file: File, sourceName: String, isVideo: Boolean): CleanResult {
        val base = sourceName.substringBeforeLast('.').ifBlank { "video" }.take(80)
        val stamp = System.currentTimeMillis() / 1000 % 100000
        val name = if (isVideo) "${base}_clean_$stamp.mp4" else "${base}_clean_$stamp.m4a"
        val folder = if (isVideo) "${Environment.DIRECTORY_MOVIES}/VoiceClean" else "${Environment.DIRECTORY_MUSIC}/VoiceClean"
        val collection = if (isVideo)
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, if (isVideo) "video/mp4" else "audio/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(collection, values) ?: throw CleanException(ctx.getString(R.string.err_save))
        try {
            resolver.openOutputStream(uri)?.use { os -> FileInputStream(file).use { it.copyTo(os, 1 shl 20) } }
                ?: throw CleanException(ctx.getString(R.string.err_save))
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            if (e is CleanException) throw e
            throw CleanException(ctx.getString(R.string.err_save))
        }
        return CleanResult(uri, name, isVideo, folder)
    }
}
