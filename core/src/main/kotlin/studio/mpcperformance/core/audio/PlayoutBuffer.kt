package studio.mpcperformance.core.audio

/**
 * Adaptive jitter buffer for the optional live monitor (headphones/speaker of the phone).
 * It is NOT on the recording path: the recording uses the original samples by index.
 *
 * Samples are written at their source index (gaps become silence, overlaps are trimmed). The reader
 * pulls frames for the output device at a slightly variable ratio (±0.5 %, linear interpolation) that
 * keeps the fill level at [targetFrames], absorbing both network jitter and clock drift between the
 * MPC and the phone's DAC.
 */
class PlayoutBuffer(val channels: Int, capacityPow2: Int = 1 shl 16) {
    private val cap = capacityPow2
    private val mask = cap - 1
    private val ring = ShortArray(cap * channels)
    private var writeIndex = Long.MIN_VALUE // source index of next frame to write
    private var readPos = 0.0               // fractional source index of next output frame
    private var priming = true
    @Volatile var targetFrames = 4800
    var underruns = 0L; private set
    var trims = 0L; private set
    var gapsFilled = 0L; private set
    @Volatile var lastRatio = 1.0; private set

    @Synchronized
    fun reset() { writeIndex = Long.MIN_VALUE; priming = true }

    @Synchronized
    fun write(pcm: ShortArray, frames: Int, firstIndex: Long) {
        var start = 0
        var idx = firstIndex
        if (writeIndex == Long.MIN_VALUE) {
            writeIndex = firstIndex; readPos = firstIndex.toDouble(); priming = true
        }
        if (idx < writeIndex) { // overlap: drop what we already have
            val skip = (writeIndex - idx).coerceAtMost(frames.toLong()).toInt()
            start += skip; idx += skip
        } else if (idx > writeIndex) { // gap: silence
            val gap = idx - writeIndex
            if (gap > cap / 2) { // too big: restart
                writeIndex = idx; readPos = idx.toDouble(); priming = true
            } else {
                var i = writeIndex
                while (i < idx) { val b = (i and mask.toLong()).toInt() * channels; for (c in 0 until channels) ring[b + c] = 0; i++ }
                gapsFilled++
                writeIndex = idx
            }
        }
        for (f in start until frames) {
            val b = (writeIndex and mask.toLong()).toInt() * channels
            for (c in 0 until channels) ring[b + c] = pcm[f * channels + c]
            writeIndex++
        }
        // Overflow (reader stalled): jump the reader forward to keep latency bounded.
        val fill = writeIndex - readPos
        if (fill > minOf(cap - 1024, targetFrames * 4).toDouble()) { readPos = (writeIndex - targetFrames).toDouble(); trims++ }
    }

    /** Fills [out] with [frames] interleaved frames; always produces output (silence on underrun). */
    @Synchronized
    fun read(out: ShortArray, frames: Int) {
        if (writeIndex == Long.MIN_VALUE) { java.util.Arrays.fill(out, 0, frames * channels, 0); return }
        var fill = writeIndex - readPos
        if (priming) {
            if (fill < targetFrames) { java.util.Arrays.fill(out, 0, frames * channels, 0); return }
            priming = false
        }
        val err = (fill - targetFrames) / targetFrames.coerceAtLeast(1)
        val ratio = 1.0 + (err * 0.01).coerceIn(-0.005, 0.005)
        lastRatio = ratio
        for (f in 0 until frames) {
            if (readPos + 1 >= writeIndex) { // underrun
                underruns++; priming = true
                java.util.Arrays.fill(out, f * channels, frames * channels, 0)
                return
            }
            val i0 = kotlin.math.floor(readPos).toLong()
            val fr = readPos - i0
            val b0 = (i0 and mask.toLong()).toInt() * channels
            val b1 = ((i0 + 1) and mask.toLong()).toInt() * channels
            for (c in 0 until channels) {
                val v = ring[b0 + c] + (ring[b1 + c] - ring[b0 + c]) * fr
                out[f * channels + c] = v.toInt().toShort()
            }
            readPos += ratio
            fill = writeIndex - readPos
        }
    }

    @Synchronized
    fun fillFrames(): Long = if (writeIndex == Long.MIN_VALUE) 0 else (writeIndex - readPos).toLong()
}
