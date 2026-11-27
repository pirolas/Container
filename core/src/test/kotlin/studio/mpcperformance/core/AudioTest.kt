package studio.mpcperformance.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.mpcperformance.core.audio.AudioDecoder
import studio.mpcperformance.core.audio.LevelMeter
import studio.mpcperformance.core.audio.PlayoutBuffer
import studio.mpcperformance.core.protocol.AudioFormat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class AudioDecoderTest {
    @Test fun pcm16IsBitExact() {
        val frames = 256
        val src = ShortArray(frames * 2) { (it * 977 - 30000).toShort() }
        val bytes = ByteArray(src.size * 2)
        for (i in src.indices) { bytes[2 * i] = src[i].toByte(); bytes[2 * i + 1] = (src[i].toInt() shr 8).toByte() }
        val out = ShortArray(frames * 2)
        assertEquals(frames, AudioDecoder(AudioFormat(48000, 2, 0)).decode(bytes, 0, bytes.size, frames, out))
        assertTrue(src.contentEquals(out))
        assertEquals(-1, AudioDecoder(AudioFormat(48000, 2, 0)).decode(bytes, 0, bytes.size - 2, frames, out))
    }

    /** Reference IMA encoder (standard algorithm) to exercise the decoder's framing. */
    private fun imaEncode(pcm: ShortArray, frames: Int, ch: Int): ByteArray {
        val pred = IntArray(ch) { pcm[it].toInt() }
        val idx = IntArray(ch)
        val out = java.io.ByteArrayOutputStream()
        for (c in 0 until ch) { out.write(pred[c] and 0xff); out.write((pred[c] shr 8) and 0xff); out.write(idx[c]); out.write(0) }
        val nibbles = ArrayList<Int>()
        for (f in 1 until frames) for (c in 0 until ch) {
            val step = AudioDecoder.IMA_STEP[idx[c]]
            var diff = pcm[f * ch + c] - pred[c]
            var code = 0
            if (diff < 0) { code = 8; diff = -diff }
            var tmp = step
            if (diff >= tmp) { code = code or 4; diff -= tmp }
            tmp = tmp shr 1; if (diff >= tmp) { code = code or 2; diff -= tmp }
            tmp = tmp shr 1; if (diff >= tmp) code = code or 1
            var d = step shr 3
            if (code and 4 != 0) d += step; if (code and 2 != 0) d += step shr 1; if (code and 1 != 0) d += step shr 2
            pred[c] = (if (code and 8 != 0) pred[c] - d else pred[c] + d).coerceIn(-32768, 32767)
            idx[c] = (idx[c] + AudioDecoder.IMA_INDEX[code]).coerceIn(0, 88)
            nibbles += code
        }
        var i = 0
        while (i < nibbles.size) { val lo = nibbles[i]; val hi = if (i + 1 < nibbles.size) nibbles[i + 1] else 0; out.write(lo or (hi shl 4)); i += 2 }
        return out.toByteArray()
    }

    @Test fun imaAdpcmApproximatesSignal() {
        val frames = 1024; val ch = 2
        val pcm = ShortArray(frames * ch) { (8000 * sin(2 * PI * 440 * (it / ch) / 48000.0)).toInt().toShort() }
        val enc = imaEncode(pcm, frames, ch)
        val out = ShortArray(frames * ch)
        assertEquals(frames, AudioDecoder(AudioFormat(48000, ch, 1)).decode(enc, 0, enc.size, frames, out))
        var maxErr = 0
        for (i in 200 until pcm.size) maxErr = maxOf(maxErr, abs(pcm[i] - out[i]))
        assertTrue("max error $maxErr", maxErr < 800)
    }

    /** Reference Rice encoder for the described predictive format (order 0..3, LSB-first bits). */
    private fun riceEncode(pcm: ShortArray, frames: Int, ch: Int, order: Int, k: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (c in 0 until ch) {
            val block = java.io.ByteArrayOutputStream()
            val s = IntArray(frames) { pcm[it * ch + c].toInt() }
            for (f in 0 until order) { block.write(s[f] and 0xff); block.write((s[f] shr 8) and 0xff) }
            var acc = 0L; var nb = 0
            fun bit(b: Int) { acc = acc or (b.toLong() shl nb); nb++; if (nb == 8) { block.write(acc.toInt()); acc = 0; nb = 0 } }
            for (f in order until frames) {
                val pred = when (order) { 0 -> 0; 1 -> s[f - 1]; 2 -> 2 * s[f - 1] - s[f - 2]; else -> 3 * s[f - 1] - 3 * s[f - 2] + s[f - 3] }
                val r = s[f] - pred
                val u = (r shl 1) xor (r shr 31)
                val q = u ushr k
                if (q >= 24) { repeat(24) { bit(1) }; for (i in 0 until 21) bit((u ushr i) and 1) }
                else { repeat(q) { bit(1) }; bit(0); for (i in 0 until k) bit((u ushr i) and 1) }
            }
            if (nb > 0) block.write(acc.toInt())
            val b = block.toByteArray()
            out.write((order shl 4) or k); out.write(b.size and 0xff); out.write(b.size shr 8); out.write(b)
        }
        return out.toByteArray()
    }

    @Test fun riceIsLossless() {
        val frames = 480; val ch = 2
        val pcm = ShortArray(frames * ch) { (12000 * sin(2 * PI * 1000 * (it / ch) / 48000.0) + (it % 7) * 3).toInt().toShort() }
        pcm[300] = 32000 // forces escapes
        for (order in 0..3) {
            val enc = riceEncode(pcm, frames, ch, order, 6)
            val out = ShortArray(frames * ch)
            assertEquals("order $order", frames, AudioDecoder(AudioFormat(48000, ch, 2)).decode(enc, 0, enc.size, frames, out))
            assertTrue("order $order lossless", pcm.contentEquals(out))
        }
    }
}

class LevelMeterTest {
    @Test fun peakAndClip() {
        val m = LevelMeter(2)
        val pcm = ShortArray(200) { if (it % 2 == 0) 16384 else 0 }
        m.process(pcm, 100, 0)
        val s = m.snapshot(0)
        assertEquals(-6.02f, s.peakDb[0], 0.05f)
        assertEquals(-120f, s.peakDb[1], 0.01f)
        val clip = ShortArray(20) { if (it % 2 == 1) 32767 else 0 }
        m.process(clip, 10, 0)
        assertTrue(m.snapshot(1_000_000).clipping[1])
        assertTrue(!m.snapshot(3_000_000_000).clipping[1])
    }
}

class PlayoutBufferTest {
    @Test fun absorbsJitterAndDrift() {
        val rate = 48000; val ch = 2
        val pb = PlayoutBuffer(ch)
        pb.targetFrames = 2400 // 50 ms
        val rnd = java.util.Random(3)
        val packet = 240
        val buf = ShortArray(packet * ch) { 1000 }
        val out = ShortArray(192 * ch)
        var srcIndex = 0L
        var srcTime = 0.0
        var outTime = 0.0
        val sourceRate = rate * (1 + 200e-6) // MPC clock 200 ppm fast
        var nextArrival = 0.0
        val end = 120.0
        var underrunsAfterPrime = -1L
        while (outTime < end) {
            // produce packets whose arrival is jittered up to 20 ms
            while (nextArrival <= outTime) {
                pb.write(buf, packet, srcIndex)
                srcIndex += packet; srcTime += packet / sourceRate
                nextArrival = srcTime + rnd.nextDouble() * 0.020
            }
            pb.read(out, 192)
            outTime += 192.0 / rate
            if (outTime > 2 && underrunsAfterPrime < 0) underrunsAfterPrime = pb.underruns
        }
        val fillMs = pb.fillFrames() * 1000.0 / rate
        assertTrue("fill $fillMs ms", fillMs in 25.0..90.0)
        assertEquals("no underruns after priming", underrunsAfterPrime, pb.underruns)
    }
}
