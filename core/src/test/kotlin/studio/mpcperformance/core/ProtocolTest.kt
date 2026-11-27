package studio.mpcperformance.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.mpcperformance.core.codec.Lz4Block
import studio.mpcperformance.core.protocol.Hello
import studio.mpcperformance.core.protocol.LeWriter
import studio.mpcperformance.core.protocol.ProtocolException
import studio.mpcperformance.core.protocol.RemoteScreenAuth
import studio.mpcperformance.core.protocol.ServerInit
import studio.mpcperformance.core.screen.DirtyRect
import studio.mpcperformance.core.screen.ScreenDecoder
import kotlin.random.Random

fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

class AuthTest {
    // Vectors computed independently with Python hashlib.pbkdf2_hmac / hmac (see tools/).
    private val sn = ByteArray(16) { it.toByte() }
    private val cn = ByteArray(16) { (100 + it).toByte() }
    private val vectors = listOf(
        Triple("", "e7c4c3ff633238a1e32f853dee38f72c655f9a50c86d6e20ea7ab86c42081f85", "0be9bbf5c44c6f8e82d9c10a97a598281233c6fd0be02ad87fa347687ac0469e"),
        Triple("test1234", "002a9f3ba81509e1170d3655f26dd7ec8f606edf188506748c592e693069d686", "7f1118643a2cbca51579d23a958b13b5653fb4be496f5b4c9d085395e8f07717"),
        Triple("pässwörd ", "036b88d90a80e412d4c7d18f05250d5abfaa8ba54496b2ee220de5cf3a6dff3a", "b6b1d951c053cdde84be48de5ddc717438282b595f699f5b78a90e46ee3a37b1"),
    )

    @Test fun pbkdf2AndProofsMatchPython() {
        for ((pw, key, proof) in vectors) {
            val k = RemoteScreenAuth.deriveKey(pw)
            assertEquals("key for '$pw'", key, k.hex())
            assertEquals("proof for '$pw'", proof, RemoteScreenAuth.clientProof(k, sn, cn).hex())
        }
        val k = RemoteScreenAuth.deriveKey("test1234")
        assertEquals("676e1a2bbadbe5003dba08234c923929183699ee29b63b98b170e0594bc09c4b", RemoteScreenAuth.serverProof(k, sn, cn).hex())
    }
}

class MessagesTest {
    @Test fun helloParses() {
        val p = "RSCR".toByteArray() + byteArrayOf(2, 0, 1, 0) + ByteArray(16) { it.toByte() }
        val h = Hello.parse(p, p.size)
        assertEquals(2, h.version); assertTrue(h.requiresServerProof); assertEquals(0, h.extraBytes)
    }

    @Test(expected = ProtocolException::class) fun helloRejectsWrongMagic() {
        val p = "HTTP".toByteArray() + ByteArray(20)
        Hello.parse(p, p.size)
    }

    @Test fun serverInitOptionalAudioByte() {
        val base = LeWriter().u16(1280).u16(800).bytes(byteArrayOf(32, 16, 8, 8, 8, 0, 8)).u8(3).bytes("MPC".toByteArray()).u8(0).u8(1)
        val noAudio = base.toByteArray()
        assertFalse(ServerInit.parse(noAudio, noAudio.size).audioAvailable)
        val withAudio = noAudio + byteArrayOf(1)
        val init = ServerInit.parse(withAudio, withAudio.size)
        assertTrue(init.audioAvailable); assertEquals(1280, init.uprightWidth); assertEquals("MPC", init.screenName)
        assertTrue(init.pixelFormat.jpegCompatible)
    }
}

class Lz4Test {
    @Test fun roundTrip() {
        val r = Random(1)
        val inputs = listOf(
            ByteArray(1000) { 7 },
            ByteArray(5000) { (it % 37).toByte() },
            ByteArray(4096) { r.nextInt(256).toByte() },
            ByteArray(20) { it.toByte() },
            ByteArray(200_000) { if (it % 1000 < 900) 0 else r.nextInt(256).toByte() },
        )
        for (src in inputs) {
            val c = Lz4Block.compress(src)
            val out = ByteArray(src.size)
            assertTrue(Lz4Block.decompress(c, 0, c.size, out, 0, src.size))
            assertArrayEquals(src, out)
        }
    }

    @Test fun rejectsMalformed() {
        val src = ByteArray(3000) { (it % 11).toByte() }
        val c = Lz4Block.compress(src)
        val out = ByteArray(src.size)
        assertFalse(Lz4Block.decompress(c, 0, c.size - 3, out, 0, src.size))   // truncated
        assertFalse(Lz4Block.decompress(c, 0, c.size, out, 0, src.size - 1))  // wrong expected size
        val bad = c.copyOf(); bad[bad.size / 2] = 0xff.toByte()
        Lz4Block.decompress(bad, 0, bad.size, out, 0, src.size) // must not throw
    }
}

class ScreenDecoderTest {
    private fun init(w: Int, h: Int, pf: ByteArray) = LeWriter().u16(w).u16(h).bytes(pf).u8(0).u8(0).u8(0).toByteArray().let { ServerInit.parse(it, it.size) }

    private fun frame(id: Long, vararg rects: ByteArray): ByteArray {
        val w = LeWriter().u32(id).u8(0).u16(rects.size)
        rects.forEach { w.bytes(it) }
        return w.toByteArray()
    }

    private fun rect(x: Int, y: Int, w: Int, h: Int, codec: Int, drop: Int, data: ByteArray) =
        LeWriter().u16(x).u16(y).u16(w).u16(h).u8(codec).u8(drop).u32(data.size.toLong()).bytes(data).toByteArray()

    @Test fun rawSolidLz4AndOverlapOrder() {
        val i = init(4, 2, byteArrayOf(32, 16, 8, 8, 8, 0, 8))
        val d = ScreenDecoder(i, null)
        // pixel word little endian: B G R X
        val red = byteArrayOf(0, 0, 0xff.toByte(), 0)
        val green = byteArrayOf(0, 0xff.toByte(), 0, 0)
        val blue = byteArrayOf(0xff.toByte(), 0, 0, 0)
        val raw = red + green + red + green
        val lzSrc = blue + blue
        val lz = Lz4Block.compress(lzSrc)
        val payload = frame(42, rect(0, 0, 4, 1, 0, 0, raw), rect(0, 1, 4, 1, 3, 0, green), rect(2, 1, 2, 1, 1, 0, lz))
        val dirty = ArrayList<DirtyRect>()
        val h = d.apply(payload, payload.size, dirty)
        assertEquals(42L, h.frameId)
        assertEquals(3, dirty.size)
        val px = d.snapshot()
        fun at(x: Int, y: Int) = px.copyOfRange((y * 4 + x) * 4, (y * 4 + x) * 4 + 4).hex()
        assertEquals("ff0000ff", at(0, 0)); assertEquals("00ff00ff", at(1, 0))
        assertEquals("00ff00ff", at(1, 1)); assertEquals("0000ffff", at(2, 1)); assertEquals("0000ffff", at(3, 1))
    }

    @Test fun skipsOutOfBoundsButKeepsOthers() {
        val d = ScreenDecoder(init(2, 2, byteArrayOf(32, 16, 8, 8, 8, 0, 8)), null)
        val payload = frame(1, rect(1, 1, 5, 5, 3, 0, byteArrayOf(1, 2, 3, 0)), rect(0, 0, 1, 1, 3, 0, byteArrayOf(0, 0, 0x80.toByte(), 0)))
        val dirty = ArrayList<DirtyRect>()
        d.apply(payload, payload.size, dirty)
        assertEquals(1, dirty.size)
        assertEquals(1L, d.stats.skippedRects)
    }

    @Test fun quantizationReconstruction() {
        // 8-bit value 128 with 7 dropped bits is reconstructed as 192 (single OR), not 255.
        assertEquals(192, ScreenDecoder.buildLut(8, 7)[128])
        assertEquals(255, ScreenDecoder.buildLut(5, 0)[31])
        assertEquals(132, ScreenDecoder.buildLut(5, 0)[16])
        assertEquals(255, ScreenDecoder.buildLut(6, 0)[63])
        assertEquals(0, ScreenDecoder.buildLut(8, 3)[0])
    }

    @Test fun rgb565() {
        val d = ScreenDecoder(init(1, 1, byteArrayOf(16, 11, 5, 5, 6, 0, 5)), null)
        val white = byteArrayOf(0xff.toByte(), 0xff.toByte())
        val payload = frame(1, rect(0, 0, 1, 1, 0, 0, white))
        d.apply(payload, payload.size, ArrayList())
        assertEquals("ffffffff", d.snapshot().hex())
    }
}
