package studio.mpcperformance.collab

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import studio.mpcperformance.core.collab.PlaybackScheduler
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Plays the collaboration's audio in the headphones so that its first sample is *heard* at a chosen
 * instant of the common clock (CLOCK_BOOTTIME). The output's own latency (wired, USB or Bluetooth) is
 * read from AudioTrack timestamps and absorbed by writing the exact amount of silence first.
 * The original video is optionally shown on a Surface (preview only, never recorded), paced on the
 * same start instant.
 */
class CollabPlayer(private val ctx: Context, private val track: BaseTrack) {
    @Volatile var volume = 0.8f
    /** Measured instant (boottime ns) at which base frame 0 is presented; 0 until known. */
    @Volatile var startNs = 0L; private set
    @Volatile private var running = false
    @Volatile var finished = false; private set
    @Volatile var error: String? = null; private set
    private var audioThread: Thread? = null
    private var videoThread: Thread? = null
    private val locked = CountDownLatch(1)

    /** Monotonic (System.nanoTime) → boottime offset; constant while the device is awake. */
    private fun bootMinusMono(): Long = SystemClock.elapsedRealtimeNanos() - System.nanoTime()

    /**
     * Starts playback so that the first sample is heard at [targetBoottimeNs] (or as soon as possible
     * if that is too close). Returns once the start instant is known (or after [lockTimeoutMs]).
     */
    fun start(targetBoottimeNs: Long, videoSurface: (() -> Surface?)?, onEnded: () -> Unit, lockTimeoutMs: Long = 2500): Long {
        running = true
        audioThread = Thread({ audioLoop(targetBoottimeNs, onEnded) }, "collab-audio").apply { start() }
        locked.await(lockTimeoutMs, TimeUnit.MILLISECONDS)
        if (videoSurface != null && track.hasVideo && startNs != 0L) {
            videoThread = Thread({
                // The preview surface may appear a moment after the start (it is shown while playing).
                var s: Surface? = null
                val until = SystemClock.elapsedRealtime() + 2000
                while (running && s == null && SystemClock.elapsedRealtime() < until) { s = videoSurface()?.takeIf { it.isValid }; if (s == null) Thread.sleep(20) }
                if (s != null) videoLoop(s)
            }, "collab-video").apply { start() }
        }
        return startNs
    }

    fun stop() {
        running = false
        audioThread?.join(1000); videoThread?.join(1000)
        audioThread = null; videoThread = null
    }

    /** Position in the base track (ms) at boottime [nowNs]; negative before the start. */
    fun positionMs(nowNs: Long): Long = if (startNs == 0L) Long.MIN_VALUE else (nowNs - startNs) / 1_000_000

    private fun audioLoop(target: Long, onEnded: () -> Unit) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val ch = track.channels
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val rate = track.sampleRate
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val at = try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(min * 2, rate / 10 * ch * 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            error = "Uscita audio non disponibile: ${e.message}"; locked.countDown(); return
        }
        val chunk = rate / 100 // 10 ms
        val silence = ShortArray(chunk * ch)
        val out = ShortArray(chunk * ch)
        val ts = AudioTimestamp()
        var written = 0L
        var firstBaseFrame = -1L
        var basePos = 0L // frames of the base already written
        try {
            at.play()
            while (running) {
                if (firstBaseFrame < 0) {
                    // Phase 1: silence until the output reports timestamps, then compute the exact start.
                    var n = chunk
                    if (at.getTimestamp(ts) && ts.framePosition > 0) {
                        val tsBoot = ts.nanoTime + bootMinusMono()
                        val need = PlaybackScheduler.silenceBeforeStart(target, written, ts.framePosition, tsBoot, rate)
                        if (need <= 0) {
                            firstBaseFrame = written
                            startNs = PlaybackScheduler.timeOfFrame(firstBaseFrame, ts.framePosition, tsBoot, rate)
                            locked.countDown()
                            continue
                        }
                        n = minOf(need, chunk.toLong()).toInt()
                        if (need <= chunk) {
                            at.write(silence, 0, n * ch, AudioTrack.WRITE_BLOCKING); written += n
                            firstBaseFrame = written
                            startNs = PlaybackScheduler.timeOfFrame(firstBaseFrame, ts.framePosition, tsBoot, rate)
                            locked.countDown()
                            continue
                        }
                    }
                    at.write(silence, 0, n * ch, AudioTrack.WRITE_BLOCKING); written += n
                    continue
                }
                // Phase 2: the base track, then silence until the last sample has been heard.
                if (basePos < track.frames) {
                    val n = minOf(chunk.toLong(), track.frames - basePos).toInt()
                    val v = volume
                    val off = (basePos * ch).toInt()
                    for (i in 0 until n * ch) out[i] = (track.pcm[off + i] * v).toInt().toShort()
                    at.write(out, 0, n * ch, AudioTrack.WRITE_BLOCKING)
                    written += n; basePos += n
                } else {
                    if (at.getTimestamp(ts) && ts.framePosition >= written) break
                    at.write(silence, 0, chunk * ch, AudioTrack.WRITE_BLOCKING); written += chunk
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "audio", e); error = "Riproduzione collab: ${e.message}"
        } finally {
            locked.countDown()
            runCatching { at.stop() }; at.release()
            val natural = running
            running = false
            finished = true
            if (natural) onEnded()
        }
    }

    private fun videoLoop(surface: Surface) {
        val ex = MediaExtractor()
        var dec: MediaCodec? = null
        try {
            ex.setDataSource(ctx, track.uri, null)
            val idx = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            val f = ex.getTrackFormat(idx)
            ex.selectTrack(idx)
            val d = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME)!!)
            dec = d
            d.configure(f, surface, null, 0)
            d.start()
            val info = MediaCodec.BufferInfo()
            val startMono = startNs - bootMinusMono()
            var inEos = false
            while (running) {
                if (!inEos) {
                    val i = d.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(d.getInputBuffer(i)!!, 0)
                        if (n < 0) { d.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true }
                        else { d.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = d.dequeueOutputBuffer(info, 5_000)
                if (o >= 0) {
                    val due = startMono + info.presentationTimeUs * 1000
                    // Do not run ahead: hand the frame over shortly before it is due.
                    while (running && due - System.nanoTime() > 50_000_000L) Thread.sleep(5)
                    val late = System.nanoTime() - due > 40_000_000L
                    // Rendered by the system at its due time (System.nanoTime base); late frames are dropped.
                    if (late) d.releaseOutputBuffer(o, false) else d.releaseOutputBuffer(o, due)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "video preview", e)
        } finally {
            runCatching { dec?.stop() }; runCatching { dec?.release() }; ex.release()
        }
    }

    companion object { private const val TAG = "CollabPlayer" }
}
