package studio.mpcperformance.core.sync

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Transient detector for pad hits. Works on interleaved PCM16, sums channels to mono, high-passes to
 * remove rumble, and compares a 1 ms energy window with a 60 ms background. Returns fractional sample
 * positions (relative to the stream's own sample counter) of each onset.
 */
class OnsetDetector(private val sampleRate: Int, private val channels: Int) {
    private val shortN = max(1, sampleRate / 1000)
    private val alphaLong = 1.0 / (0.060 * sampleRate)
    private val hpA = 1.0 - (2 * Math.PI * 120.0 / sampleRate) // ~120 Hz one-pole high-pass
    private var hpPrevIn = 0.0
    private var hpPrevOut = 0.0
    private var shortAcc = 0.0
    private var shortCnt = 0
    private var longEnv = 1e-9
    private var sampleCounter = 0L
    private var lastOnset = Long.MIN_VALUE / 2
    private val refractory = (0.120 * sampleRate).toLong()
    var thresholdRatio = 8.0
    var absoluteThreshold = 0.01 // ≈ −40 dBFS RMS over 1 ms

    /** Feeds [frames] frames. [startIndex] is the stream sample index of the first frame. */
    fun process(pcm: ShortArray, frames: Int, startIndex: Long, out: MutableList<Double>) {
        sampleCounter = startIndex
        for (f in 0 until frames) {
            var s = 0.0
            for (c in 0 until channels) s += pcm[f * channels + c]
            s /= (32768.0 * channels)
            val hp = hpA * (hpPrevOut + s - hpPrevIn)
            hpPrevIn = s; hpPrevOut = hp
            val e = hp * hp
            shortAcc += e; shortCnt++
            if (shortCnt == shortN) {
                val rms = sqrt(shortAcc / shortN)
                val idx = sampleCounter + f - shortN + 1
                if (rms > absoluteThreshold && rms * rms > thresholdRatio * longEnv && idx - lastOnset > refractory) {
                    out.add(idx.toDouble())
                    lastOnset = idx
                }
                // background follows slowly, faster when falling
                val target = shortAcc / shortN
                longEnv += (target - longEnv) * minOf(1.0, alphaLong * shortN * if (target > longEnv) 1.0 else 4.0)
                shortAcc = 0.0; shortCnt = 0
            }
        }
    }
}

data class CalibrationResult(
    val audioLatencyNs: Long?,
    val screenLatencyNs: Long?,
    val matchedHits: Int,
    val audioSpreadMs: Double?,
    val screenSpreadMs: Double?,
    val notes: List<String>,
)

/**
 * Pad-hit calibration. The phone microphone (opened only during calibration, with permission) hears
 * the physical tap on the pad; its samples are timestamped on the common clock. The MPC stream carries
 * the triggered sound; its sample indices are mapped to the common clock by [AudioClockMapper]. The
 * difference is the audio latency to compensate. Screen latency is measured from the same hits as the
 * first screen update after each tap (the MPC must show the pads, e.g. a pad/perform view).
 */
class PadCalibrator {
    private val micOnsets = ArrayList<Long>()
    private val mpcOnsets = ArrayList<Long>()
    private val screenUpdates = ArrayList<Long>()

    @Synchronized fun addMicOnset(ns: Long) { micOnsets += ns }
    @Synchronized fun addMpcOnset(ns: Long) { mpcOnsets += ns }
    @Synchronized fun addScreenUpdate(ns: Long) { if (screenUpdates.size < 100_000) screenUpdates += ns }
    @Synchronized fun counts(): Triple<Int, Int, Int> = Triple(micOnsets.size, mpcOnsets.size, screenUpdates.size)

    @Synchronized
    fun compute(fallbackAudioLatencyNs: Long): CalibrationResult {
        val notes = ArrayList<String>()
        val audioDiffs = ArrayList<Double>()
        val hitTimes = ArrayList<Long>()
        for (m in micOnsets) {
            var best: Long? = null
            for (a in mpcOnsets) {
                val d = a - m
                if (d in -30_000_000L..500_000_000L && (best == null || abs(d) < abs(best))) best = d
            }
            if (best != null) { audioDiffs += best.toDouble(); hitTimes += m }
        }
        var audioLatency: Long? = null
        var audioSpread: Double? = null
        if (audioDiffs.size >= 4) {
            audioLatency = median(audioDiffs).toLong()
            audioSpread = iqr(audioDiffs) / 1e6
            if (audioSpread > 15) notes += "Dispersione audio elevata (${"%.1f".format(audioSpread)} ms): ripetere in un ambiente più silenzioso"
        } else {
            notes += "Colpi abbinati insufficienti tra microfono e audio MPC (${audioDiffs.size}/4)"
        }
        // Screen: if no mic data, use MPC onsets shifted by the (fallback) audio latency as hit times.
        val hits = if (hitTimes.size >= 4) hitTimes else mpcOnsets.map { it - (audioLatency ?: fallbackAudioLatencyNs) }
        val screenDiffs = ArrayList<Double>()
        for (h in hits) {
            val s = screenUpdates.firstOrNull { it - h in 0..500_000_000L } ?: continue
            screenDiffs += (s - h).toDouble()
        }
        var screenLatency: Long? = null
        var screenSpread: Double? = null
        if (screenDiffs.size >= 4) {
            screenLatency = median(screenDiffs).toLong()
            screenSpread = iqr(screenDiffs) / 1e6
            if (screenSpread > 40) notes += "Aggiornamenti dello schermo irregolari: usa una vista MPC che mostri i pad e poco altro in movimento"
        } else {
            notes += "Lo schermo MPC non ha mostrato cambiamenti abbinabili ai colpi (${screenDiffs.size}/4)"
        }
        return CalibrationResult(audioLatency, screenLatency, audioDiffs.size, audioSpread, screenSpread, notes)
    }

    companion object {
        fun median(v: List<Double>): Double { val s = v.sorted(); val n = s.size; return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2 }
        fun iqr(v: List<Double>): Double { val s = v.sorted(); return s[(s.size * 3) / 4] - s[s.size / 4] }
    }
}
