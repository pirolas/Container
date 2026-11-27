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
class MonitorPlayer(private val sampleRate: Int, private val channels: Int) {
    val buffer = PlayoutBuffer(channels)
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile var volume = 1f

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
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Log.e("MonitorPlayer", "AudioTrack", e); running = false; return
        }
        val frames = 96 // 2 ms at 48 kHz
        val src = ShortArray(frames * channels)
        val out = ShortArray(frames * outCh)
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
                track.setVolume(1f)
                track.write(out, 0, out.size, AudioTrack.WRITE_BLOCKING)
            }
        } finally {
            track.stop(); track.release()
        }
    }
}
