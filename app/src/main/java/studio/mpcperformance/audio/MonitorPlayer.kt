package studio.mpcperformance.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import studio.mpcperformance.core.audio.PlayoutBuffer

/**
 * Optional live monitoring of the MPC stream on the phone (OFF by default). Low-latency AudioTrack fed
 * from an adaptive [PlayoutBuffer]. It never touches the recording path.
 */
class MonitorPlayer(val sampleRate: Int, val channels: Int) {
    val buffer = PlayoutBuffer(channels)
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile var volume = 1f
    /** Phone-side delay (jitter buffer + output queue), ms; 0 until measured. */
    @Volatile var latencyMs = 0f; private set

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "monitor").apply { start() }
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val chMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val outCh = if (channels == 1) 1 else 2
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(chMask).build())
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Log.e("MonitorPlayer", "AudioTrack", e); running = false; return
        }
        val frames = 96 // 2 ms at 48 kHz
        val src = ShortArray(frames * channels)
        val out = ShortArray(frames * outCh)
        val ts = android.media.AudioTimestamp()
        var written = 0L
        var lastMeasure = 0L
        track.play()
        try {
            while (running) {
                buffer.read(src, frames)
                val v = volume
                if (channels == outCh) {
                    if (v >= 0.999f) System.arraycopy(src, 0, out, 0, out.size)
                    else for (i in out.indices) out[i] = (src[i] * v).toInt().toShort()
                } else {
                    // more than 2 channels: first two to the output
                    for (f in 0 until frames) { out[2 * f] = (src[f * channels] * v).toInt().toShort(); out[2 * f + 1] = (src[f * channels + 1] * v).toInt().toShort() }
                }
                track.write(out, 0, out.size, AudioTrack.WRITE_BLOCKING)
                written += frames
                val now = System.nanoTime()
                if (now - lastMeasure > 250_000_000L && track.getTimestamp(ts)) {
                    // frames written but not yet heard = output queue; plus what waits in the jitter buffer
                    val heardNow = ts.framePosition + (now - ts.nanoTime) * sampleRate / 1_000_000_000L
                    val queued = (written - heardNow).coerceAtLeast(0)
                    latencyMs = (queued + buffer.fillFrames()) * 1000f / sampleRate
                    lastMeasure = now
                }
            }
        } finally {
            track.stop(); track.release()
        }
    }
}
