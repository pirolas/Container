package studio.mpcperformance.core.audio

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

data class MeterSnapshot(
    val peakDb: FloatArray,
    val rmsDb: FloatArray,
    val holdDb: FloatArray,
    val clipping: BooleanArray,
    val clipCount: Long,
)

/**
 * Stereo (n-channel) peak/RMS meter for the MPC stream. Measures the samples exactly as received.
 * Clipping = at least 2 consecutive samples at digital full scale (±32767/−32768), held for 2 s.
 */
class LevelMeter(val channels: Int) {
    private val peak = FloatArray(channels)
    private val sumSq = DoubleArray(channels)
    private var count = 0
    private val hold = FloatArray(channels) { -120f }
    private val holdUntil = LongArray(channels)
    private val clipUntil = LongArray(channels)
    private val fsRun = IntArray(channels)
    @Volatile var clipEvents = 0L; private set

    @Synchronized
    fun process(pcm: ShortArray, frames: Int, nowNs: Long) {
        for (f in 0 until frames) {
            for (c in 0 until channels) {
                val s = pcm[f * channels + c].toInt()
                val a = if (s < 0) -s else s
                val v = a / 32768f
                if (v > peak[c]) peak[c] = v
                sumSq[c] += (v * v).toDouble()
                if (s >= 32767 || s <= -32768) {
                    fsRun[c]++
                    if (fsRun[c] == 2) { clipUntil[c] = nowNs + 2_000_000_000L; clipEvents++ }
                } else fsRun[c] = 0
            }
        }
        count += frames
    }

    /** Returns levels since the previous call and resets the integration window. */
    @Synchronized
    fun snapshot(nowNs: Long): MeterSnapshot {
        val p = FloatArray(channels); val r = FloatArray(channels); val clip = BooleanArray(channels)
        for (c in 0 until channels) {
            p[c] = toDb(peak[c])
            r[c] = if (count > 0) toDb(sqrt(sumSq[c] / count).toFloat()) else -120f
            if (p[c] >= hold[c] || nowNs > holdUntil[c]) { hold[c] = p[c]; holdUntil[c] = nowNs + 1_500_000_000L }
            clip[c] = nowNs < clipUntil[c]
            peak[c] = 0f; sumSq[c] = 0.0
        }
        count = 0
        return MeterSnapshot(p, r, hold.copyOf(), clip, clipEvents)
    }

    companion object {
        fun toDb(v: Float): Float = if (v <= 1e-6f) -120f else max(-120f, 20f * log10(v))
    }
}
