package studio.mpcperformance.record

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import studio.mpcperformance.core.media.Mp4Writer
import studio.mpcperformance.core.media.TrackFormat
import studio.mpcperformance.core.media.WavWriter
import studio.mpcperformance.core.protocol.AudioFormat
import studio.mpcperformance.core.sync.AudioClockMapper
import studio.mpcperformance.core.sync.RecordingTimeline
import studio.mpcperformance.core.sync.SyncParams
import studio.mpcperformance.gl.FrameSink
import studio.mpcperformance.gl.StudioRenderer
import studio.mpcperformance.gl.TargetKind
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToLong

enum class MicMode { OFF, SEPARATE, MIX }

data class RecordingConfig(
    val outW: Int, val outH: Int, val fps: Int, val videoBitrate: Int,
    val separateCamera: Boolean, val separateScreen: Boolean,
    val saveMpcWav: Boolean,
    val micMode: MicMode, val micGain: Float,
    /** MPC audio format, or null if the MPC does not stream audio (then the timeline runs on the phone clock). */
    val mpcAudio: AudioFormat?,
    val aacBitrate: Int,
    val sync: SyncParams,
    val aacDelaySamples: Int,
    val cameraSize: Pair<Int, Int>,
    val screenSize: Pair<Int, Int>,
)

class RecordingStats {
    val videoFrames = AtomicLong()
    val audioFrames = AtomicLong()
    val silenceFrames = AtomicLong()
    val audioGaps = AtomicLong()
    val skippedOverlapFrames = AtomicLong()
    val bytes = AtomicLong()
    @Volatile var error: String? = null
}

/**
 * One recording: encoders, crash-recoverable MP4 files, WAV files and the sync metadata, all on a single
 * timeline whose master clock is the MPC audio sample counter.
 */
class RecordingSession(
    private val ctx: Context,
    val config: RecordingConfig,
    private val renderer: StudioRenderer,
    private val onFinished: (RecordingResult) -> Unit,
    /** Timeline t = 0. Collab mode sets it to the instant the first sample of the collaboration is heard. */
    originOverrideNs: Long? = null,
    namePrefix: String = "MPC_",
    /** Extra facts written to the _sync.json (e.g. the collaboration being answered). */
    private val extraSync: Map<String, Any> = emptyMap(),
) : FrameSink {
    val stats = RecordingStats()
    val originNs: Long = originOverrideNs ?: SystemClock.elapsedRealtimeNanos()
    val rate: Int = config.mpcAudio?.sampleRate ?: 48_000
    val channels: Int = config.mpcAudio?.channels?.coerceAtMost(2) ?: if (config.micMode != MicMode.OFF) 1 else 2
    val timeline = RecordingTimeline(originNs, rate, config.sync)
    val baseName: String = namePrefix + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    private val dir = File(SessionJournal.root(ctx), baseName).apply { mkdirs() }
    private val journal = SessionJournal(dir)

    private class Mp4Out(val out: MediaOutput, val writer: Mp4Writer, val journalCh: java.nio.channels.FileChannel) {
        val lock = Any()
        var videoTrack = 0
        var audioTrack = 0
    }

    private val outputs = ArrayList<MediaOutput>()
    private val mp4s = HashMap<OutputKind, Mp4Out>()
    private val encoders = ArrayList<VideoEncoder>()
    private val targetIds = ArrayList<Int>()
    private var aac: AacEncoder? = null
    private var mpcWav: WavWriter? = null
    private var micWav: WavWriter? = null
    private var endLatch: CountDownLatch? = null

    @Volatile private var stopNs = Long.MAX_VALUE
    @Volatile private var stopPos = Long.MAX_VALUE
    @Volatile var finishing = false; private set
    private val audioLock = Any()
    private var audioWritten = 0L
    private var micWritten = 0L
    private var mixBuf = ShortArray(0)
    // mic ring indexed by timeline position (for mixing into the MPC track)
    private val micRing = ShortArray(1 shl 17)
    private var micRingEnd = Long.MIN_VALUE
    private val hasMpcAudio = config.mpcAudio != null
    private val audioTrackPresent = hasMpcAudio || config.micMode != MicMode.OFF

    fun start() {
        try {
            val composite = openMp4(OutputKind.COMPOSITE)
            val sinks = ArrayList<Pair<TargetKind, Triple<Int, Int, OutputKind>>>()
            sinks += TargetKind.COMPOSITE to Triple(config.outW, config.outH, OutputKind.COMPOSITE)
            if (config.separateCamera && config.cameraSize.first > 0) {
                openMp4(OutputKind.CAMERA)
                sinks += TargetKind.CAMERA_ONLY to Triple(even(config.cameraSize.first), even(config.cameraSize.second), OutputKind.CAMERA)
            }
            if (config.separateScreen && config.screenSize.first > 0) {
                openMp4(OutputKind.SCREEN)
                sinks += TargetKind.SCREEN_ONLY to Triple(even(config.screenSize.first), even(config.screenSize.second), OutputKind.SCREEN)
            }
            val ends = sinks.size + (if (audioTrackPresent) 1 else 0)
            endLatch = CountDownLatch(ends)
            for ((kind, spec) in sinks) {
                val (w, h, ok) = spec
                val m = mp4s[ok]!!
                val br = when (kind) { TargetKind.COMPOSITE -> config.videoBitrate; TargetKind.CAMERA_ONLY -> config.videoBitrate; TargetKind.SCREEN_ONLY -> (config.videoBitrate / 3).coerceAtLeast(4_000_000) }
                val enc = VideoEncoder(w, h, config.fps, br, videoSink(m), ok.name)
                encoders += enc
                targetIds += renderer.addTarget(enc.inputSurface, kind, w, h)
            }
            if (audioTrackPresent) {
                aac = AacEncoder(rate, channels, config.aacBitrate, audioSink(composite))
            }
            if (hasMpcAudio && config.saveMpcWav) {
                val o = Outputs.create(ctx, baseName, OutputKind.MPC_WAV); outputs += o
                mpcWav = WavWriter(o.channel, rate, channels)
            }
            if (config.micMode != MicMode.OFF) {
                val o = Outputs.create(ctx, baseName, OutputKind.MIC_WAV); outputs += o
                micWav = WavWriter(o.channel, rate, 1)
            }
            writeJournal("recording")
            renderer.setFrameSink(this)
        } catch (e: Exception) {
            Log.e(TAG, "start", e)
            stats.error = "Avvio registrazione non riuscito: ${e.message}"
            abort()
            throw e
        }
    }

    private fun even(v: Int) = v and 1.inv()

    private fun openMp4(kind: OutputKind): Mp4Out {
        val o = Outputs.create(ctx, baseName, kind)
        outputs += o
        val jf = journal.journalFile(kind)
        val jch = RandomAccessFile(jf, "rw").channel
        val w = Mp4Writer(o.channel, jch)
        w.start()
        val m = Mp4Out(o, w, jch)
        mp4s[kind] = m
        return m
    }

    private fun videoSink(m: Mp4Out) = object : EncodedSink {
        override fun onVideoFormat(sps: ByteArray, pps: ByteArray, width: Int, height: Int) {
            synchronized(m.lock) { if (m.videoTrack == 0) m.videoTrack = m.writer.addTrack(TrackFormat.Video(width, height, sps, pps)) }
        }
        override fun onAudioFormat(asc: ByteArray) {}
        override fun onSample(buf: ByteBuffer, ptsUs: Long, keyFrame: Boolean) {
            synchronized(m.lock) {
                if (m.videoTrack == 0 || m.writer.isFinished) return
                try { m.writer.writeSample(m.videoTrack, buf, ptsUs, keyFrame) } catch (e: Exception) { fail("Scrittura video: ${e.message}") }
                stats.bytes.set(mp4s.values.sumOf { it.writer.bytesWritten })
            }
            if (m.out.kind == OutputKind.COMPOSITE) stats.videoFrames.incrementAndGet()
        }
        override fun onEnd() { endLatch?.countDown() }
        override fun onError(message: String) = fail(message)
    }

    private fun audioSink(m: Mp4Out) = object : EncodedSink {
        override fun onVideoFormat(sps: ByteArray, pps: ByteArray, width: Int, height: Int) {}
        override fun onAudioFormat(asc: ByteArray) {
            synchronized(m.lock) {
                if (m.audioTrack == 0) m.audioTrack = m.writer.addTrack(TrackFormat.Audio(rate, channels, asc, config.aacDelaySamples, config.aacBitrate))
            }
        }
        override fun onSample(buf: ByteBuffer, ptsUs: Long, keyFrame: Boolean) {
            synchronized(m.lock) {
                if (m.audioTrack == 0 || m.writer.isFinished) return
                try { m.writer.writeSample(m.audioTrack, buf, ptsUs, true) } catch (e: Exception) { fail("Scrittura audio: ${e.message}") }
            }
        }
        override fun onEnd() { endLatch?.countDown() }
        override fun onError(message: String) = fail(message)
    }

    private fun fail(msg: String) { if (stats.error == null) stats.error = msg; Log.e(TAG, msg) }

    // ---- video timing ------------------------------------------------------------------------------

    override fun videoPtsUs(realNs: Long): Long? {
        if (realNs < originNs || realNs > stopNs) return null
        return timeline.videoPtsUs(realNs).coerceAtLeast(0)
    }

    // ---- audio -------------------------------------------------------------------------------------

    /** MPC audio, network thread. Samples are written untouched at their timeline position. */
    fun onMpcAudio(pcm: ShortArray, frames: Int, format: AudioFormat, firstIndex: Long, epoch: Int, mapper: AudioClockMapper) {
        val fmt = config.mpcAudio ?: return
        if (format.sampleRate != fmt.sampleRate || format.channels != fmt.channels) { fail("Il formato audio della MPC è cambiato durante la registrazione"); return }
        if (!mapper.hasModel) return
        synchronized(audioLock) {
            if (stopPos != Long.MAX_VALUE && audioWritten >= stopPos) return
            val base = timeline.beginAudioEpoch(epoch, mapper, firstIndex)
            var pos = firstIndex - base
            var off = 0
            var n = frames
            if (pos + n <= audioWritten) { stats.skippedOverlapFrames.addAndGet(n.toLong()); return }
            if (pos < audioWritten) { val s = (audioWritten - pos).toInt(); off += s; n -= s; pos = audioWritten; stats.skippedOverlapFrames.addAndGet(s.toLong()) }
            if (pos > audioWritten) {
                val gap = (pos - audioWritten).coerceAtMost(rate * 3600L)
                writeSilence(gap)
                if (audioWritten > 0 || stats.audioFrames.get() > 0) stats.audioGaps.incrementAndGet()
            }
            if (stopPos != Long.MAX_VALUE) n = minOf(n.toLong(), stopPos - audioWritten).toInt().coerceAtLeast(0)
            if (n <= 0) return
            val ch = fmt.channels
            val src: ShortArray
            val srcOff: Int
            if (ch > 2 || config.micMode == MicMode.MIX) {
                if (mixBuf.size < n * channels) mixBuf = ShortArray(n * channels)
                for (f in 0 until n) for (c in 0 until channels) mixBuf[f * channels + c] = pcm[(off + f) * ch + c]
                if (config.micMode == MicMode.MIX) mixMic(mixBuf, n, audioWritten)
                src = mixBuf; srcOff = 0
            } else { src = pcm; srcOff = off }
            aac?.queuePcm(src, srcOff, n)
            // The WAV keeps the MPC signal alone and untouched (no voice mixed in).
            if (ch <= 2) mpcWav?.write(pcm, n, off) else mpcWav?.write(mixBuf, n, 0)
            audioWritten += n
            stats.audioFrames.addAndGet(n.toLong())
        }
    }

    private fun writeSilence(frames: Long) {
        if (frames <= 0) return
        aac?.queueSilence(frames)
        mpcWav?.writeSilence(frames)
        audioWritten += frames
        stats.silenceFrames.addAndGet(frames)
    }

    private fun mixMic(buf: ShortArray, n: Int, pos: Long) {
        val g = config.micGain
        val mask = micRing.size - 1
        for (f in 0 until n) {
            val p = pos + f
            if (micRingEnd == Long.MIN_VALUE || p >= micRingEnd || p < micRingEnd - micRing.size) continue
            val m = micRing[(p and mask.toLong()).toInt()] * g
            for (c in 0 until channels) {
                val v = buf[f * channels + c] + m
                buf[f * channels + c] = v.toInt().coerceIn(-32768, 32767).toShort()
            }
        }
    }

    /** Microphone, mic thread. Mono, at the timeline rate. */
    fun onMicAudio(pcm: ShortArray, frames: Int, firstNs: Long) {
        if (config.micMode == MicMode.OFF) return
        synchronized(audioLock) {
            if (firstNs > stopNs) return
            val pos = timeline.positionOfRealTime(firstNs).roundToLong()
            if (pos + frames <= 0) return
            // Keep the mic file continuous: only correct drift/jitter beyond 10 ms.
            val tol = rate / 100
            var off = 0; var n = frames
            if (micWritten == 0L && pos > 0) { micWav?.writeSilence(pos); micWritten = pos }
            else if (pos > micWritten + tol) { micWav?.writeSilence(pos - micWritten); micWritten = pos }
            else if (pos + n < micWritten - tol) return
            else if (pos < micWritten - tol) { val s = (micWritten - pos).toInt().coerceAtMost(n); off = s; n -= s }
            if (pos < 0 && micWritten == 0L) { val s = (-pos).toInt().coerceAtMost(n); off = maxOf(off, s); n = frames - off }
            if (n <= 0) return
            micWav?.write(pcm, n, off)
            val mask = micRing.size - 1
            for (f in 0 until n) micRing[((micWritten + f) and mask.toLong()).toInt()] = pcm[off + f]
            micWritten += n
            micRingEnd = micWritten
            if (!hasMpcAudio) {
                // No MPC audio: the voice is the soundtrack. Mono mic duplicated if the track is stereo.
                if (channels == 1) aac?.queuePcm(pcm, off, n)
                else { val st = ShortArray(n * 2); for (f in 0 until n) { st[2 * f] = pcm[off + f]; st[2 * f + 1] = pcm[off + f] }; aac?.queuePcm(st, 0, n) }
                audioWritten = micWritten
                stats.audioFrames.addAndGet(n.toLong())
            }
        }
    }

    // ---- stop / finalize -----------------------------------------------------------------------

    /** Stops at "now": everything captured before this instant is still written. Blocking; call off the UI thread. */
    fun stopAndFinalize(waitForLateDataMs: Long) {
        if (finishing) return
        finishing = true
        val now = SystemClock.elapsedRealtimeNanos()
        stopNs = now
        stopPos = timeline.positionOfRealTime(now).roundToLong().coerceAtLeast(0)
        // Late data: camera frames waiting in the sync ring and MPC audio still in flight.
        Thread.sleep(waitForLateDataMs)
        renderer.setFrameSink(null)
        targetIds.forEach { renderer.removeTarget(it) }
        if (hasMpcAudio) {
            // Keep waiting (bounded) while real MPC audio is still arriving, rather than padding with silence.
            val deadline = SystemClock.elapsedRealtime() + 4_000
            var last = -1L
            while (SystemClock.elapsedRealtime() < deadline) {
                val w = synchronized(audioLock) { audioWritten }
                if (w >= stopPos || w == last) break
                last = w
                Thread.sleep(250)
            }
            synchronized(audioLock) {
                val missing = stopPos - audioWritten
                // Pad only a short tail (connection lost right at the end); never seconds of silence.
                if (missing in 1..(rate * 2L)) writeSilence(missing)
                stopPos = audioWritten // nothing else is accepted after this point
            }
        }
        encoders.forEach { it.signalEnd() }
        aac?.finish()
        val ok = endLatch?.await(20, TimeUnit.SECONDS) ?: true
        if (!ok) fail("Gli encoder non hanno terminato in tempo: la coda finale potrebbe mancare")
        val results = ArrayList<Uri>()
        var durationMs = 0L
        for ((kind, m) in mp4s) {
            synchronized(m.lock) {
                try {
                    m.writer.finish()
                    if (kind == OutputKind.COMPOSITE) durationMs = m.writer.durationUs() / 1000
                } catch (e: Exception) { fail("Finalizzazione ${kind.name}: ${e.message}") }
            }
            m.journalCh.close()
        }
        runCatching { mpcWav?.close() }
        runCatching { micWav?.close() }
        encoders.forEach { it.release() }
        writeSyncJson(durationMs)
        outputs.forEach { it.close() }
        for (o in outputs) { Outputs.publish(ctx.contentResolver, o.uri, if (o.kind.mime.startsWith("video")) durationMs else null); results += o.uri }
        writeJournal("finalized")
        dir.listFiles()?.filter { it.name.endsWith(".journal") }?.forEach { it.delete() }
        val composite = mp4s[OutputKind.COMPOSITE]?.out?.uri
        onFinished(RecordingResult(baseName, composite, results, durationMs, stats.error, describe()))
    }

    fun abort() {
        runCatching { renderer.setFrameSink(null) }
        targetIds.forEach { runCatching { renderer.removeTarget(it) } }
        encoders.forEach { runCatching { it.release() } }
        outputs.forEach { it.close(); runCatching { ctx.contentResolver.delete(it.uri, null, null) } }
        dir.deleteRecursively()
    }

    private fun writeJournal(state: String) {
        val extra = JSONObject().put("rate", rate).put("channels", channels).put("base", baseName)
        journal.write(state, outputs.map { it.kind to it.uri }, extra)
    }

    private fun writeSyncJson(durationMs: Long) {
        runCatching {
            val o = Outputs.create(ctx, baseName, OutputKind.SYNC_JSON)
            val j = JSONObject()
            j.put("app", "MPC Performance Studio")
            j.put("note", "Tutti i file di questa sessione iniziano allo stesso istante (t = 0). L'audio MPC è il clock di riferimento.")
            j.put("durationMs", durationMs)
            j.put("timelineRate", rate)
            j.put("mpcAudio", config.mpcAudio?.let { JSONObject().put("sampleRate", it.sampleRate).put("channels", it.channels).put("codec", it.codecName) } ?: JSONObject.NULL)
            j.put("sync", JSONObject()
                .put("audioLatencyMs", config.sync.audioLatencyNs / 1e6).put("screenLatencyMs", config.sync.screenLatencyNs / 1e6)
                .put("audioTrimMs", config.sync.audioTrimNs / 1e6).put("screenTrimMs", config.sync.screenTrimNs / 1e6))
            j.put("aacPrimingSamples", config.aacDelaySamples)
            for ((k, v) in extraSync) j.put(k, v)
            j.put("video", JSONObject().put("width", config.outW).put("height", config.outH).put("fps", config.fps).put("bitrate", config.videoBitrate).put("frames", stats.videoFrames.get()))
            j.put("audioGaps", stats.audioGaps.get()).put("silenceInsertedFrames", stats.silenceFrames.get()).put("overlapSkippedFrames", stats.skippedOverlapFrames.get())
            j.put("files", JSONArray().apply { outputs.forEach { put(JSONObject().put("kind", it.kind.name).put("uri", it.uri.toString())) } })
            stats.error?.let { j.put("error", it) }
            val bytes = j.toString(2).toByteArray()
            o.channel.write(ByteBuffer.wrap(bytes))
            o.close()
            outputs += o
        }
    }

    fun describe(): String = "video ${stats.videoFrames.get()} frame, audio ${stats.audioFrames.get() / rate} s, buchi audio ${stats.audioGaps.get()}"

    companion object { private const val TAG = "RecordingSession" }
}

data class RecordingResult(val name: String, val compositeUri: Uri?, val uris: List<Uri>, val durationMs: Long, val error: String?, val summary: String)
