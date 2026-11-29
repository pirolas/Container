package studio.mpcperformance.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.mpcperformance.core.collab.PcmAssembler
import studio.mpcperformance.core.collab.PlaybackScheduler

class CollabTest {
    @Test fun scheduledStartLandsOnTarget() {
        val rate = 48000
        // Output with 37.3 ms of latency: frame 4800 was presented at t = 1.0373 s
        val tsFrame = 4800L
        val tsNs = 1_037_300_000L
        val written = 9600L
        val target = 2_500_000_000L
        val silence = PlaybackScheduler.silenceBeforeStart(target, written, tsFrame, tsNs, rate)
        assertTrue(silence > 0)
        val firstBaseFrame = written + silence
        val presented = PlaybackScheduler.timeOfFrame(firstBaseFrame, tsFrame, tsNs, rate)
        assertEquals(target.toDouble(), presented.toDouble(), 1e9 / rate) // within one sample
    }

    @Test fun unreachableTargetIsReported() {
        val s = PlaybackScheduler.silenceBeforeStart(1_000_000_000L, 96_000, 0, 0, 48000)
        assertTrue(s < 0)
    }

    @Test fun assemblerPlacesByTimestamp() {
        val a = PcmAssembler(48000, 2, 48000L * 60)
        val chunk = ShortArray(1024 * 2) { 1000 }
        // Audio starts 25 ms after media time 0 (e.g. an edit list): 1200 frames of leading silence.
        a.add(25_000, chunk, 1024)
        a.add(25_000 + 1024 * 1_000_000L / 48000, chunk, 1024)
        assertEquals(1200L + 2048, a.frames)
        val out = a.toArray()
        assertEquals(0, out[1199 * 2].toInt())
        assertEquals(1000, out[1200 * 2].toInt())
        assertEquals(1200L, a.gapsFilled)
    }

    @Test fun assemblerTrimsOverlapAndCaps() {
        val a = PcmAssembler(1000, 1, 1400)
        a.add(0, ShortArray(1000) { 1 }, 1000)
        a.add(500_000, ShortArray(1000) { 2 }, 1000) // overlaps the second half, then hits the cap
        assertEquals(1400L, a.frames)
        assertEquals(500L, a.overlapsTrimmed)
        assertTrue(a.truncated)
        assertEquals(1, a.toArray()[999].toInt())
        assertEquals(2, a.toArray()[1399].toInt())
    }
}
