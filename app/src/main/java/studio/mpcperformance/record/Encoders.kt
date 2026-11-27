package studio.mpcperformance.record

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Receives encoded samples. Implementations must copy what they need before returning. */
interface EncodedSink {
    fun onVideoFormat(sps: ByteArray, pps: ByteArray, width: Int, height: Int)
    fun onAudioFormat(asc: ByteArray)
    fun onSample(buf: ByteBuffer, ptsUs: Long, keyFrame: Boolean)
    fun onEnd()
    fun onError(message: String)
}

object CodecCaps {
    fun avcEncoder(): MediaCodecInfo? = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
        .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
        .firstOrNull()

    fun supports(w: Int, h: Int, fps: Int): Boolean {
        val info = avcEncoder() ?: return false
        val vc = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities ?: return false
        return runCatching { vc.areSizeAndRateSupported(w, h, fps.toDouble()) || vc.areSizeAndRateSupported(h, w, fps.toDouble()) }.getOrDefault(false)
    }

    fun describe(): String {
        val info = avcEncoder() ?: return "nessun encoder H.264"
        return "${info.name}${if (info.isHardwareAccelerated) " (hardware)" else " (software)"}"
    }
}

private fun splitAnnexB(buf: ByteBuffer): List<ByteArray> {
    val b = ByteArray(buf.remaining()); buf.duplicate().get(b)
    val out = ArrayList<ByteArray>()
    var s = -1; var i = 0
    while (i + 3 <= b.size) {
        if (i + 2 < b.size && b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
            if (s >= 0) { var e = i; while (e > s && b[e - 1].toInt() == 0) e--; out += b.copyOfRange(s, e) }
            s = i + 3; i += 3; continue
        }
        i++
    }
    if (s >= 0 && s < b.size) out += b.copyOfRange(s, b.size)
    if (out.isEmpty() && b.isNotEmpty()) out += b
    return out
}

/**
 * H.264 encoder fed by a GL surface (no CPU copy). High profile, no B-frames (PTS = DTS), 1 s GOP.
 */
class VideoEncoder(val width: Int, val height: Int, val fps: Int, val bitrate: Int, private val sink: EncodedSink, name: String) {
    private val thread = HandlerThread("venc-$name").apply { start() }
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    val inputSurface: Surface
    @Volatile private var ended = false
    @Volatile private var formatSent = false

    /**
     * SPS/PPS may arrive in the output format (csd-0/csd-1), in a CODEC_CONFIG buffer, or only in-band in
     * the first key frame, depending on the encoder: accept the first source that has both.
     */
    private fun trySendFormat(nals: List<ByteArray>): Boolean {
        if (formatSent) return true
        val sps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1f) == 7 }
        val pps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1f) == 8 }
        if (sps == null || pps == null) return false
        formatSent = true
        sink.onVideoFormat(sps, pps, width, height)
        return true
    }

    init {
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        f.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 1f)
        f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        f.setInteger(MediaFormat.KEY_PRIORITY, 0)
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        val caps = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val hasHigh = caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
        // Only the profile is requested; the encoder picks the level for size/rate (setting it can fail configure).
        if (hasHigh) f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(c: MediaCodec, index: Int) {}
            override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                try {
                    val buf = c.getOutputBuffer(index)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            trySendFormat(splitAnnexB(buf))
                        } else {
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            if (!formatSent && key) trySendFormat(splitAnnexB(buf))
                            if (formatSent) sink.onSample(buf, info.presentationTimeUs, key)
                        }
                    }
                    c.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 && !ended) { ended = true; sink.onEnd() }
                } catch (e: Exception) {
                    Log.e("VideoEncoder", "output", e); sink.onError("Encoder video: ${e.message}")
                }
            }
            override fun onError(c: MediaCodec, e: MediaCodec.CodecException) { sink.onError("Encoder video: ${e.diagnosticInfo}") }
            override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
                val csd0 = format.getByteBuffer("csd-0"); val csd1 = format.getByteBuffer("csd-1")
                val nals = (csd0?.let { splitAnnexB(it) }.orEmpty()) + (csd1?.let { splitAnnexB(it) }.orEmpty())
                trySendFormat(nals) // otherwise taken from the config buffer or the first key frame
            }
        }, Handler(thread.looper))
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            Log.w("VideoEncoder", "configure with profile failed, retrying with defaults", e)
            f.removeKey(MediaFormat.KEY_PROFILE); f.removeKey(MediaFormat.KEY_COLOR_RANGE); f.removeKey(MediaFormat.KEY_COLOR_STANDARD); f.removeKey(MediaFormat.KEY_COLOR_TRANSFER)
            codec.reset()
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        inputSurface = codec.createInputSurface()
        codec.start()
    }

    fun signalEnd() { runCatching { codec.signalEndOfInputStream() }.onFailure { if (!ended) { ended = true; sink.onEnd() } } }

    fun release() {
        runCatching { codec.stop() }; runCatching { codec.release() }; inputSurface.release(); thread.quitSafely()
    }
}

/**
 * AAC-LC encoder fed with PCM16 from the recording timeline. Runs its own thread; [queuePcm] never
 * blocks the network thread (bounded queue; overflow is reported, not silently dropped).
 */
class AacEncoder(val sampleRate: Int, val channels: Int, val bitrate: Int, private val sink: EncodedSink) {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val queue = ArrayBlockingQueue<Any>(4096)
    private val EOS = ShortArray(0)
    /** Silence is queued as a frame count, so even a long disconnection costs one queue slot. */
    private class Silence(var frames: Long)
    private val thread: Thread
    @Volatile var overflow = false; private set
    private var samplesQueued = 0L

    init {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels)
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * channels * 2 * 8)
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        thread = Thread({ loop() }, "aenc").apply { priority = Thread.MAX_PRIORITY - 1; start() }
    }

    /** Copies [frames] interleaved frames. */
    fun queuePcm(pcm: ShortArray, offsetFrames: Int, frames: Int) {
        if (frames <= 0) return
        val copy = pcm.copyOfRange(offsetFrames * channels, (offsetFrames + frames) * channels)
        if (!queue.offer(copy)) overflow = true
    }

    fun queueSilence(frames: Long) {
        if (frames > 0 && !queue.offer(Silence(frames))) overflow = true
    }

    fun finish() { queue.put(EOS) }

    private fun loop() {
        val info = MediaCodec.BufferInfo()
        var pending: ShortArray? = null
        var pendingOff = 0
        var silence: Silence? = null
        val zeros = ShortArray(4096 * channels)
        var eosQueued = false
        var done = false
        try {
            while (!done) {
                if (!eosQueued) {
                    if (pending == null && silence == null) {
                        when (val item = queue.poll(5, TimeUnit.MILLISECONDS)) {
                            is Silence -> silence = item
                            is ShortArray -> { pending = item; pendingOff = 0 }
                        }
                    }
                    val sil = silence
                    if (sil != null && pending == null) {
                        val n = minOf(sil.frames, 4096L).toInt()
                        pending = zeros.copyOf(n * channels); pendingOff = 0
                        sil.frames -= n
                        if (sil.frames <= 0) silence = null
                    }
                    val p = pending
                    if (p != null) {
                        val idx = codec.dequeueInputBuffer(2_000)
                        if (idx >= 0) {
                            val inBuf = codec.getInputBuffer(idx)!!
                            inBuf.clear()
                            if (p === EOS) {
                                codec.queueInputBuffer(idx, 0, 0, samplesQueued * 1_000_000L / sampleRate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                eosQueued = true; pending = null
                            } else {
                                val capShorts = inBuf.capacity() / 2
                                val n = minOf(capShorts / channels * channels, p.size - pendingOff)
                                // PCM must be little-endian (native order); ByteBuffer defaults to big-endian.
                                val sb = inBuf.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer(); sb.put(p, pendingOff, n)
                                val pts = samplesQueued * 1_000_000L / sampleRate
                                codec.queueInputBuffer(idx, 0, n * 2, pts, 0)
                                samplesQueued += n / channels
                                pendingOff += n
                                if (pendingOff >= p.size) pending = null
                            }
                        }
                    }
                }
                while (true) {
                    val o = codec.dequeueOutputBuffer(info, if (eosQueued) 10_000 else 0)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val csd = codec.outputFormat.getByteBuffer("csd-0")
                        if (csd != null) { val asc = ByteArray(csd.remaining()); csd.get(asc); sink.onAudioFormat(asc) }
                        continue
                    }
                    if (o < 0) break
                    val buf = codec.getOutputBuffer(o)
                    if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        sink.onSample(buf, info.presentationTimeUs, true)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { done = true; break }
                }
            }
            sink.onEnd()
        } catch (e: Exception) {
            Log.e("AacEncoder", "loop", e); sink.onError("Encoder audio: ${e.message}"); sink.onEnd()
        } finally {
            runCatching { codec.stop() }; runCatching { codec.release() }
        }
    }
}

/**
 * Measures the end-to-end AAC priming delay of this device's encoder+decoder (an impulse is encoded,
 * decoded and located). The MP4 edit list removes exactly this many samples so the MPC sound is not
 * shifted late by the codec. Falls back to 2048 samples (typical AAC-LC) if measurement fails.
 */
object AacDelayProbe {
    fun measure(sampleRate: Int, channels: Int, bitrate: Int): Int {
        return runCatching { doMeasure(sampleRate, channels, bitrate) }.getOrNull()?.takeIf { it in 0..8192 } ?: 2048
    }

    private fun doMeasure(rate: Int, ch: Int, bitrate: Int): Int {
        val total = rate // 1 s
        val impulseAt = rate / 2
        val pcm = ShortArray(total * ch)
        for (c in 0 until ch) pcm[impulseAt * ch + c] = 30000
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, ch).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC); setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        }
        enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); enc.start()
        val frames = ArrayList<ByteArray>()
        var asc: ByteArray? = null
        val info = MediaCodec.BufferInfo()
        var inPos = 0; var eos = false; var outEos = false
        while (!outEos) {
            if (!eos) {
                val i = enc.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val b = enc.getInputBuffer(i)!!; b.clear()
                    val n = minOf(b.capacity() / 2 / ch * ch, pcm.size - inPos)
                    if (n <= 0) { enc.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eos = true }
                    else { b.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer().put(pcm, inPos, n); enc.queueInputBuffer(i, 0, n * 2, inPos.toLong() / ch * 1_000_000 / rate, 0); inPos += n }
                }
            }
            val o = enc.dequeueOutputBuffer(info, 10_000)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { val c = enc.outputFormat.getByteBuffer("csd-0")!!; asc = ByteArray(c.remaining()).also { c.get(it) } }
            else if (o >= 0) {
                val b = enc.getOutputBuffer(o)!!
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) { val a = ByteArray(info.size); b.position(info.offset); b.get(a); frames += a }
                enc.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outEos = true
            }
        }
        enc.stop(); enc.release()
        val dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val df = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, ch).apply { setByteBuffer("csd-0", ByteBuffer.wrap(asc!!)); setInteger(MediaFormat.KEY_IS_ADTS, 0) }
        dec.configure(df, null, null, 0); dec.start()
        val decoded = ArrayList<Short>(total * ch * 2)
        var fi = 0; eos = false; outEos = false
        while (!outEos) {
            if (!eos) {
                val i = dec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    if (fi < frames.size) { val b = dec.getInputBuffer(i)!!; b.clear(); b.put(frames[fi]); dec.queueInputBuffer(i, 0, frames[fi].size, fi * 1024L * 1_000_000 / rate, 0); fi++ }
                    else { dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eos = true }
                }
            }
            val o = dec.dequeueOutputBuffer(info, 10_000)
            if (o >= 0) {
                val b = dec.getOutputBuffer(o)!!; b.position(info.offset); b.limit(info.offset + info.size)
                val sb = b.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer()
                while (sb.hasRemaining()) decoded += sb.get()
                dec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outEos = true
            }
        }
        dec.stop(); dec.release()
        var best = -1; var bestV = 0
        for (i in 0 until decoded.size / ch) { val v = kotlin.math.abs(decoded[i * ch].toInt()); if (v > bestV) { bestV = v; best = i } }
        return best - impulseAt
    }
}
