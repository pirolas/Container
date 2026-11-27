package studio.mpcperformance.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.mpcperformance.core.sync.AudioClockMapper
import studio.mpcperformance.core.sync.OnsetDetector
import studio.mpcperformance.core.sync.PadCalibrator
import studio.mpcperformance.core.sync.RecordingTimeline
import studio.mpcperformance.core.sync.SyncParams
import kotlin.math.abs
import kotlin.math.ln

class ClockMapperTest {
    /**
     * Synthetic stream: MPC clock +80 ppm, constant latency 25 ms, exponential network jitter (mean 6 ms)
     * plus occasional 150 ms stalls (Wi-Fi power save). The mapper must track the real emission time.
     */
    @Test fun tracksDriftAndRejectsJitter() {
        val rate = 48000
        val m = AudioClockMapper(rate)
        val rnd = java.util.Random(7)
        val drift = 80e-6
        val latency = 25_000_000.0
        val t0 = 1_000_000_000_000L
        var index = 0L
        var maxErrAfterLock = 0.0
        for (p in 0 until (600 * rate / 240)) { // 10 minutes
            val realEmit = t0 + index / (rate * (1 + drift)) * 1e9
            var delay = latency + -ln(1 - rnd.nextDouble()) * 6e6
            if (rnd.nextDouble() < 0.002) delay += 150e6
            m.observe(index, (realEmit + delay).toLong())
            if (index > rate * 60L) {
                val err = abs(m.timeOf(index) - (realEmit + latency))
                maxErrAfterLock = maxOf(maxErrAfterLock, err)
            }
            index += 240
        }
        assertTrue("drift ${m.driftPpm}", abs(m.driftPpm - (-80.0)) < 8.0) // MPC faster => fewer ns per frame
        assertTrue("max mapping error ${maxErrAfterLock / 1e6} ms", maxErrAfterLock < 3e6)
        val back = m.indexOf(m.timeOf(1_000_000))
        assertEquals(1_000_000.0, back, 0.01)
    }
}

class TimelineTest {
    @Test fun videoFrameOfAPadHitLandsOnItsSound() {
        val rate = 48000
        val m = AudioClockMapper(rate)
        val audioLatency = 60_000_000L
        val origin = 5_000_000_000L
        // MPC emits sample n at real time origin - 1s + n/rate, it arrives audioLatency later
        for (k in 0 until 2000) {
            val n = k * 240L
            m.observe(n, origin - 1_000_000_000L + n * 1_000_000_000L / rate + audioLatency)
        }
        val tl = RecordingTimeline(origin, rate, SyncParams(audioLatency, 40_000_000L))
        tl.beginAudioEpoch(1, m, 48000L)
        // A hit at real time origin + 3 s produces the sound at sample n = (4 s)*rate
        val hitReal = origin + 3_000_000_000L
        val soundIndex = 4L * rate
        val soundPos = tl.audioPosition(1, soundIndex)!!
        val videoPos = tl.positionOfRealTime(hitReal)
        assertEquals(soundPos.toDouble(), videoPos, 2.0) // within 2 samples
        assertEquals(3L * rate, soundPos)
        // trims: +10 ms audio trim => sound appears 10 ms later relative to the picture
        val tl2 = RecordingTimeline(origin, rate, SyncParams(audioLatency, 0, audioTrimNs = 10_000_000L))
        tl2.beginAudioEpoch(1, m, 48000L)
        val shift = tl2.audioPosition(1, soundIndex)!! - tl2.positionOfRealTime(hitReal)
        assertEquals(480.0, shift, 2.0)
        // strictly increasing PTS
        val a = tl.videoPtsUs(hitReal); val b = tl.videoPtsUs(hitReal)
        assertTrue(b > a)
    }
}

class CalibrationTest {
    @Test fun onsetDetectorFindsClicks() {
        val rate = 48000
        val det = OnsetDetector(rate, 2)
        val pcm = ShortArray(rate * 2 * 3)
        val clicks = listOf(10000, 40000, 70000, 100000)
        for (c in clicks) for (k in 0 until 1000) {
            val v = (20000 * Math.exp(-k / 200.0) * if ((k / 3) % 2 == 0) 1 else -1).toInt()
            pcm[(c + k) * 2] = v.toShort(); pcm[(c + k) * 2 + 1] = v.toShort()
        }
        val found = ArrayList<Double>()
        det.process(pcm, rate * 3, 0, found)
        assertEquals(clicks.size, found.size)
        for (i in clicks.indices) assertTrue(abs(found[i] - clicks[i]) < 100)
    }

    @Test fun calibratorMedian() {
        val c = PadCalibrator()
        for (i in 0 until 8) {
            val hit = 1_000_000_000L * (i + 1)
            c.addMicOnset(hit + (i % 3) * 1_000_000L)
            c.addMpcOnset(hit + 70_000_000L)
            c.addScreenUpdate(hit + 45_000_000L + (i % 2) * 5_000_000L)
            c.addScreenUpdate(hit + 300_000_000L)
        }
        val r = c.compute(50_000_000L)
        assertNotNull(r.audioLatencyNs)
        assertEquals(69.0, r.audioLatencyNs!! / 1e6, 1.5)
        assertEquals(46.0, r.screenLatencyNs!! / 1e6, 4.0)
    }
}
