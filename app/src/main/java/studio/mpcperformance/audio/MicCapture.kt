package studio.mpcperformance.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log

/**
 * Phone microphone (OFF by default; used for voice-over or for pad-hit calibration). Uses the
 * UNPROCESSED source when the device supports it (no AGC/noise suppression), otherwise VOICE_RECOGNITION.
 * Every buffer is stamped on CLOCK_BOOTTIME through AudioRecord.getTimestamp, the same base as the camera.
 */
class MicCapture(val sampleRate: Int, private val onPcm: (pcm: ShortArray, frames: Int, firstFrameBoottimeNs: Long) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile var error: String? = null; private set

    fun start(unprocessed: Boolean) {
        if (running) return
        running = true
        thread = Thread({ loop(unprocessed) }, "mic").apply { start() }
    }

    fun stop() { running = false; thread?.join(500); thread = null }

    @SuppressLint("MissingPermission")
    private fun loop(unprocessed: Boolean) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val chMask = AudioFormat.CHANNEL_IN_MONO
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
        val sources = (if (unprocessed) listOf(MediaRecorder.AudioSource.UNPROCESSED) else emptyList()) +
            listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        var rec: AudioRecord? = null
        for (src in sources) {
            val r = runCatching {
                AudioRecord.Builder().setAudioSource(src)
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(chMask).build())
                    .setBufferSizeInBytes(maxOf(minBuf * 4, sampleRate / 5 * 2))
                    .build()
            }.getOrNull()
            if (r != null && r.state == AudioRecord.STATE_INITIALIZED) { rec = r; break }
            r?.release()
        }
        if (rec == null) { error = "Microfono non disponibile"; running = false; return }
        val frames = sampleRate / 100 // 10 ms
        val buf = ShortArray(frames)
        val ts = AudioTimestamp()
        var framesRead = 0L
        var tsFrame = -1L
        var tsNs = 0L
        rec.startRecording()
        try {
            while (running) {
                val n = rec.read(buf, 0, frames, AudioRecord.READ_BLOCKING)
                if (n <= 0) { if (n < 0) Log.w("MicCapture", "read $n"); continue }
                if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) { tsFrame = ts.framePosition; tsNs = ts.nanoTime }
                val firstNs = if (tsFrame >= 0) tsNs + (framesRead - tsFrame) * 1_000_000_000L / sampleRate
                else SystemClock.elapsedRealtimeNanos() - n * 1_000_000_000L / sampleRate // fallback: end of read ≈ now
                onPcm(buf, n, firstNs)
                framesRead += n
            }
        } finally {
            runCatching { rec.stop() }; rec.release()
        }
    }
}
