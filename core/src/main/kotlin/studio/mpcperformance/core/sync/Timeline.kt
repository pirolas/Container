package studio.mpcperformance.core.sync

import kotlin.math.floor
import kotlin.math.roundToLong

/**
 * Latency figures used to place every source on one time axis (all ns, positive = "arrives later than
 * the real event"). Frozen for the duration of a recording.
 */
data class SyncParams(
    /** Real event → min-delay arrival of the corresponding MPC audio sample. */
    val audioLatencyNs: Long,
    /** Real event → arrival of the MPC screen update that shows it. */
    val screenLatencyNs: Long,
    /** Manual trims added on top (user sliders), ns. Positive audio trim delays audio in the video. */
    val audioTrimNs: Long = 0,
    val screenTrimNs: Long = 0,
) {
    val effectiveAudioLatencyNs: Long get() = audioLatencyNs - audioTrimNs
    val effectiveScreenLatencyNs: Long get() = screenLatencyNs - screenTrimNs
}

/**
 * Recording time axis. The MPC audio clock is the master: audio samples are written untouched (no
 * resampling, bit-exact) and every video frame is positioned on that sample axis through the clock
 * mapper, so drift between the MPC and the phone moves video timestamps by a few ppm instead of
 * altering the audio.
 *
 * Positions are expressed in frames at [rate] (the MPC sample rate, or 48 kHz if no MPC audio exists).
 * Position 0 is the real time [originNs] (the REC press).
 */
class RecordingTimeline(val originNs: Long, val rate: Int, val params: SyncParams) {
    private class Epoch(val id: Int, val mapper: AudioClockMapper, val base: Long)

    private var epoch: Epoch? = null
    private var lastVideoPos = Long.MIN_VALUE

    /** Called for the first packet of each audio epoch seen while recording. */
    @Synchronized
    fun beginAudioEpoch(id: Int, mapper: AudioClockMapper, firstIndex: Long): Long {
        epoch?.let { if (it.id == id) return it.base }
        val realTime = mapper.timeOf(firstIndex) - params.effectiveAudioLatencyNs
        val pos = ((realTime - originNs) * rate / 1e9).roundToLong()
        val e = Epoch(id, mapper, firstIndex - pos)
        epoch = e
        return e.base
    }

    @Synchronized
    fun audioBase(id: Int): Long? = epoch?.takeIf { it.id == id }?.base

    /** Timeline position of an MPC audio sample of the current epoch. */
    @Synchronized
    fun audioPosition(epochId: Int, index: Long): Long? {
        val e = epoch ?: return null
        if (e.id != epochId) return null
        return index - e.base
    }

    /** Fractional timeline position of a real-world instant (camera exposure time). */
    @Synchronized
    fun positionOfRealTime(realNs: Long): Double {
        val e = epoch
        if (e != null && e.mapper.hasModel) {
            return e.mapper.indexOf(realNs + params.effectiveAudioLatencyNs) - e.base
        }
        return (realNs - originNs) * rate / 1e9
    }

    /** Video presentation time in µs for a camera frame, strictly increasing. */
    @Synchronized
    fun videoPtsUs(realNs: Long, minStepUs: Long = 1): Long {
        val pos = positionOfRealTime(realNs)
        var us = floor(pos * 1e6 / rate).toLong()
        if (lastVideoPos != Long.MIN_VALUE && us < lastVideoPos + minStepUs) us = lastVideoPos + minStepUs
        lastVideoPos = us
        return us
    }

    fun positionToUs(pos: Long): Long = pos * 1_000_000L / rate
}
