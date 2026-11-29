package studio.mpcperformance.core.collab

import kotlin.math.roundToLong

/**
 * Sample-accurate scheduling of a playback start on an audio output.
 *
 * An output device reports timestamps: "frame [tsFrame] of the stream is (was) presented at [tsNs]".
 * Frames are counted from the first frame written to the stream, so silence written before the base
 * track shifts it later by exactly that many frames.
 */
object PlaybackScheduler {
    /** Stream frame that is presented at [targetNs]. */
    fun frameAt(targetNs: Long, tsFrame: Long, tsNs: Long, rate: Int): Long =
        tsFrame + ((targetNs - tsNs) * rate / 1e9).roundToLong()

    /** Presentation time of stream frame [frame]. */
    fun timeOfFrame(frame: Long, tsFrame: Long, tsNs: Long, rate: Int): Long =
        tsNs + ((frame - tsFrame) * 1e9 / rate).roundToLong()

    /**
     * How many silent frames must still be written so that the next written frame (the first frame of
     * the base track) is presented at [targetNs]. Negative = the target is already unreachable by that
     * many frames (start as soon as possible and report the real start).
     */
    fun silenceBeforeStart(targetNs: Long, written: Long, tsFrame: Long, tsNs: Long, rate: Int): Long =
        frameAt(targetNs, tsFrame, tsNs, rate) - written
}

/**
 * Rebuilds a contiguous PCM16 buffer from decoder output chunks, placing each chunk at its
 * presentation time: if the first audio sample of the file is not at t = 0 (edit list, encoder delay
 * reported by the container) the gap becomes silence, so buffer index 0 is media time 0 — the instant
 * at which the platform starts the original video when it shows the collaboration side by side.
 */
class PcmAssembler(val sampleRate: Int, val channels: Int, private val maxFrames: Long) {
    private var buf = ShortArray(sampleRate * channels * 10)
    var frames = 0L
        private set
    var truncated = false
        private set
    var gapsFilled = 0L
        private set
    var overlapsTrimmed = 0L
        private set

    private fun ensure(totalFrames: Long) {
        val need = (totalFrames * channels).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (need > buf.size) buf = buf.copyOf(maxOf(need, minOf(Int.MAX_VALUE / 2, buf.size * 2)))
    }

    /** Adds [n] interleaved frames from [pcm] whose first frame has presentation time [ptsUs]. */
    fun add(ptsUs: Long, pcm: ShortArray, n: Int) {
        if (truncated || n <= 0) return
        val at = (ptsUs * sampleRate / 1e6).roundToLong().coerceAtLeast(0)
        var skip = 0
        // Small timestamp jitter (< 2 ms) is ignored: decoders' outputs are contiguous.
        val tol = sampleRate / 500
        if (at > frames + tol) {
            val gap = at - frames
            if (frames + gap > maxFrames) { truncated = true; return }
            ensure(frames + gap)
            java.util.Arrays.fill(buf, (frames * channels).toInt(), ((frames + gap) * channels).toInt(), 0)
            frames += gap
            gapsFilled += gap
        } else if (at < frames - tol) {
            skip = (frames - at).coerceAtMost(n.toLong()).toInt()
            overlapsTrimmed += skip
        }
        var count = n - skip
        if (count <= 0) return
        if (frames + count > maxFrames) { count = (maxFrames - frames).toInt(); truncated = true }
        ensure(frames + count)
        System.arraycopy(pcm, skip * channels, buf, (frames * channels).toInt(), count * channels)
        frames += count
    }

    fun toArray(): ShortArray = buf.copyOf((frames * channels).toInt())
}
