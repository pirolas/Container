package studio.mpcperformance.core.sync

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Maps the MPC's audio sample clock (AudioPacket.firstSampleIndex) onto the phone's common monotonic
 * clock (CLOCK_BOOTTIME, ns), and back.
 *
 * Packets are delayed by a variable amount (network, Wi-Fi power save, scheduling) on top of a constant
 * part. The minimum-delay envelope of (arrival − index·period) is the best estimate of the constant part;
 * its slope is the clock drift between the MPC's crystal and the phone's. The model is
 *
 *     t(index) = anchorNs + x·P + a + b·x,   x = index − anchorIndex,  P = 1e9 / rate
 *
 * where a is the envelope offset and b the drift (ns per frame). Once locked, changes to the model are
 * slew-limited so that video timestamps derived from it never jump.
 *
 * The time returned is the *min-delay arrival time* of a sample: it still contains the fixed latency of
 * the MPC's sender plus the minimum network delay. That remaining constant is the "audio latency"
 * compensated by [SyncParams.audioLatencyNs] (estimated, then calibrated with pad hits).
 */
class AudioClockMapper(val sampleRate: Int, private val maxSlewNsPerSec: Double = 2_000_000.0) {
    private val period = 1e9 / sampleRate
    private var anchorIndex = Long.MIN_VALUE
    private var anchorNs = 0L

    private val bucketNs = 1_000_000_000L
    private val maxBuckets = 300
    private val bx = DoubleArray(maxBuckets)
    private val by = DoubleArray(maxBuckets)
    private val bid = LongArray(maxBuckets)
    private var bucketCount = 0
    private var bucketHead = 0 // index of oldest

    // Effective (slewed) model and target model
    private var a = 0.0
    private var b = 0.0
    private var targetA = 0.0
    private var targetB = 0.0
    private var lastUpdateNs = 0L
    var observations = 0L
        private set
    private var firstObsNs = 0L

    // Residual history for jitter estimation
    private val resid = DoubleArray(512)
    private var residN = 0
    private var residPos = 0

    val isLocked: Boolean get() = observations > 0 && lastUpdateNs - firstObsNs >= 3_000_000_000L
    val driftPpm: Double get() = b / period * 1e6

    @Synchronized
    fun reset() {
        anchorIndex = Long.MIN_VALUE; bucketCount = 0; bucketHead = 0; a = 0.0; b = 0.0; targetA = 0.0; targetB = 0.0
        observations = 0; residN = 0; residPos = 0
    }

    @Synchronized
    fun observe(firstIndex: Long, arrivalNs: Long) {
        if (anchorIndex == Long.MIN_VALUE) {
            anchorIndex = firstIndex; anchorNs = arrivalNs; firstObsNs = arrivalNs; lastUpdateNs = arrivalNs
        }
        val x = (firstIndex - anchorIndex).toDouble()
        val y = (arrivalNs - anchorNs) - x * period
        observations++

        // jitter residual against the current target model
        if (observations > 1) {
            val r = y - (targetA + targetB * x)
            resid[residPos] = r; residPos = (residPos + 1) % resid.size; if (residN < resid.size) residN++
        }

        val id = (arrivalNs - anchorNs) / bucketNs
        val lastSlot = (bucketHead + bucketCount - 1 + maxBuckets) % maxBuckets
        if (bucketCount > 0 && bid[lastSlot] == id) {
            if (y < by[lastSlot]) { by[lastSlot] = y; bx[lastSlot] = x }
        } else {
            if (bucketCount == maxBuckets) { bucketHead = (bucketHead + 1) % maxBuckets; bucketCount-- }
            val slot = (bucketHead + bucketCount) % maxBuckets
            bid[slot] = id; bx[slot] = x; by[slot] = y; bucketCount++
        }
        fitTarget()
        applySlew(arrivalNs)
    }

    private fun slot(i: Int) = (bucketHead + i) % maxBuckets

    private fun fitTarget() {
        val n = bucketCount
        if (n == 0) return
        val spanNs = (bid[slot(n - 1)] - bid[slot(0)]) * bucketNs
        var slope = 0.0
        if (n >= 6 && spanNs >= 8_000_000_000L) {
            // Least squares over bucket minima (lower envelope), excluding the newest (still filling) bucket.
            val m = n - 1
            val use = BooleanArray(m) { true }
            for (pass in 0 until 2) {
                var cnt = 0; var sx = 0.0; var sy = 0.0
                for (i in 0 until m) if (use[i]) { sx += bx[slot(i)]; sy += by[slot(i)]; cnt++ }
                if (cnt < 3) break
                val mx = sx / cnt; val my = sy / cnt
                var sxx = 0.0; var sxy = 0.0
                for (i in 0 until m) if (use[i]) { val dx = bx[slot(i)] - mx; sxx += dx * dx; sxy += dx * (by[slot(i)] - my) }
                if (sxx > 0) slope = sxy / sxx
                if (pass == 0) {
                    // Second pass keeps only buckets on or below the median residual: buckets whose
                    // *best* packet was still late (congestion) must not tilt the clock estimate.
                    val r = DoubleArray(m) { by[slot(it)] - (my + slope * (bx[slot(it)] - mx)) }
                    val med = r.copyOf().also { it.sort() }[m / 2]
                    for (i in 0 until m) use[i] = r[i] <= med
                }
            }
            val maxB = period * 500e-6 // |drift| <= 500 ppm, anything else is not a clock
            slope = slope.coerceIn(-maxB, maxB)
        }
        // Offset: lowest point of the recent envelope (last minute) relative to the fitted slope.
        var off = Double.MAX_VALUE
        val recent = minOf(n, 60)
        for (i in n - recent until n) { val s = slot(i); off = minOf(off, by[s] - slope * bx[s]) }
        targetA = off
        targetB = slope
    }

    private fun applySlew(nowNs: Long) {
        val dt = (nowNs - lastUpdateNs).coerceAtLeast(0L) / 1e9
        lastUpdateNs = nowNs
        if (!isLocked) { a = targetA; b = targetB; return }
        // Evaluate the difference at the current position, limit it, then move.
        val x = currentX(nowNs)
        val cur = a + b * x
        val tgt = targetA + targetB * x
        val maxStep = maxSlewNsPerSec * dt
        val step = (tgt - cur).coerceIn(-maxStep, maxStep)
        // Slope follows slowly (first-order low pass, ~10 s).
        val alpha = (dt / 10.0).coerceIn(0.0, 1.0)
        val newB = b + (targetB - b) * alpha
        a = cur + step - newB * x
        b = newB
    }

    private fun currentX(nowNs: Long): Double = ((nowNs - anchorNs) / (period + b))

    /** Min-delay arrival time (ns, common clock) of a sample index. */
    @Synchronized
    fun timeOf(index: Long): Long {
        check(anchorIndex != Long.MIN_VALUE) { "no observations" }
        val x = (index - anchorIndex).toDouble()
        return anchorNs + (x * period + a + b * x).roundToLong()
    }

    /** Fractional sample index whose min-delay arrival time is [timeNs]. */
    @Synchronized
    fun indexOf(timeNs: Long): Double {
        check(anchorIndex != Long.MIN_VALUE) { "no observations" }
        val x = ((timeNs - anchorNs) - a) / (period + b)
        return anchorIndex + x
    }

    val hasModel: Boolean @Synchronized get() = anchorIndex != Long.MIN_VALUE

    /** 95th percentile of packet delay above the min-delay envelope (ns): the network jitter. */
    @Synchronized
    fun jitterP95Ns(): Long {
        if (residN < 8) return 30_000_000L
        val copy = resid.copyOf(residN)
        copy.sort()
        return copy[((residN - 1) * 0.95).toInt()].coerceAtLeast(0.0).roundToLong()
    }

    @Synchronized
    fun describe(): String = "drift=${"%.1f".format(driftPpm)}ppm locked=$isLocked obs=$observations jitterP95=${jitterP95Ns() / 1_000_000}ms offsetErr=${"%.2f".format(abs(targetA - a) / 1e6)}ms"
}
