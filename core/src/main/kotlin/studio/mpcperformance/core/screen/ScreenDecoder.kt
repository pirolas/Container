package studio.mpcperformance.core.screen

import studio.mpcperformance.core.codec.Lz4Block
import studio.mpcperformance.core.protocol.FrameHeader
import studio.mpcperformance.core.protocol.FrameUpdateParser
import studio.mpcperformance.core.protocol.PixelFormat
import studio.mpcperformance.core.protocol.RectVisitor
import studio.mpcperformance.core.protocol.ServerInit

/** Decodes a JPEG rectangle into ARGB ints (platform specific: BitmapFactory on Android). */
fun interface JpegDecoder {
    /** @return true if [out] (size >= w*h) now holds w*h ARGB pixels. */
    fun decode(data: ByteArray, offset: Int, length: Int, width: Int, height: Int, out: IntArray): Boolean
}

/** Rectangle in native (unrotated) MPC framebuffer coordinates. */
data class DirtyRect(val x: Int, val y: Int, val w: Int, val h: Int)

class FrameStats {
    @Volatile var frames = 0L
    @Volatile var rects = 0L
    @Volatile var skippedRects = 0L
    @Volatile var unsupportedCodecRects = 0L
    @Volatile var codecCounts = LongArray(5)
    @Volatile var lastQuality = -1
}

/**
 * Persistent MPC framebuffer (RGBA8888, native orientation, row-major) plus the decoder that applies
 * FrameUpdate deltas in message order. Thread confinement: written by the network thread; readers use
 * [copyRegion]/[snapshot] which synchronize on this object.
 */
class ScreenDecoder(val init: ServerInit, private val jpeg: JpegDecoder?) {
    val width = init.nativeWidth
    val height = init.nativeHeight
    val pixels = ByteArray(width * height * 4)
    val stats = FrameStats()
    private val pf: PixelFormat = init.pixelFormat
    private val bpp = pf.bytesPerPixel

    // LUT[channel][drop][value] -> 8-bit value
    private val luts: Array<Array<IntArray>> = arrayOf(
        buildLuts(pf.redBits), buildLuts(pf.greenBits), buildLuts(pf.blueBits),
    )
    private var scratch = ByteArray(0)
    private var argbScratch = IntArray(0)
    private val budgetPixels = 64L * 1024 * 1024
    private var budget = 0L
    private val dirty = ArrayList<DirtyRect>(16)

    init {
        // Opaque black until the first full update.
        var i = 3
        while (i < pixels.size) { pixels[i] = -1; i += 4 }
    }

    private val visitor = object : RectVisitor {
        override fun rect(x: Int, y: Int, w: Int, h: Int, codec: Int, dropBits: Int, data: ByteArray, offset: Int, length: Int) {
            stats.rects++
            if (w <= 0 || h <= 0 || x + w > width || y + h > height) { stats.skippedRects++; return }
            val area = w.toLong() * h
            if (area > budget) { stats.skippedRects++; return }
            budget -= area
            if (codec in 0..4) stats.codecCounts[codec]++
            val ok = synchronized(this@ScreenDecoder) { applyRect(x, y, w, h, codec, dropBits, data, offset, length) }
            if (ok) dirty.add(DirtyRect(x, y, w, h)) else stats.skippedRects++
        }
    }

    /**
     * Applies one FrameUpdate payload. Returns the header (for the ACK) and fills [dirtyOut] with the
     * rectangles that changed. Throws ProtocolException on structural corruption.
     */
    fun apply(payload: ByteArray, len: Int, dirtyOut: MutableList<DirtyRect>): FrameHeader {
        budget = budgetPixels
        dirty.clear()
        val header = FrameUpdateParser.parse(payload, len, visitor)
        stats.frames++
        stats.lastQuality = header.quality
        dirtyOut.addAll(dirty)
        return header
    }

    private fun applyRect(x: Int, y: Int, w: Int, h: Int, codec: Int, drop: Int, data: ByteArray, off: Int, len: Int): Boolean {
        val expected = w * h * bpp
        when (codec) {
            0 -> {
                if (len != expected) return false
                unpackRect(data, off, x, y, w, h, drop)
            }
            1 -> {
                if (scratch.size < expected) scratch = ByteArray(expected)
                if (!Lz4Block.decompress(data, off, len, scratch, 0, expected)) return false
                unpackRect(scratch, 0, x, y, w, h, drop)
            }
            3 -> {
                if (len != bpp) return false
                val c = unpackPixel(data, off, drop)
                fillRect(x, y, w, h, c)
            }
            4 -> {
                val dec = jpeg ?: return false
                if (!pf.jpegCompatible) return false
                if (argbScratch.size < w * h) argbScratch = IntArray(w * h)
                if (!dec.decode(data, off, len, w, h, argbScratch)) return false
                writeArgb(argbScratch, x, y, w, h, drop)
            }
            else -> { stats.unsupportedCodecRects++; return false } // 2 = Zstandard (never requested)
        }
        return true
    }

    private fun unpackPixel(src: ByteArray, o: Int, drop: Int): Int {
        var word = 0
        for (i in 0 until bpp) word = word or ((src[o + i].toInt() and 0xff) shl (8 * i))
        val d = drop.coerceIn(0, 7)
        val r = luts[0][d][(word ushr pf.redShift) and ((1 shl pf.redBits) - 1)]
        val g = luts[1][d][(word ushr pf.greenShift) and ((1 shl pf.greenBits) - 1)]
        val b = luts[2][d][(word ushr pf.blueShift) and ((1 shl pf.blueBits) - 1)]
        return (r shl 24) or (g shl 16) or (b shl 8) or 0xff // RGBA packed big-endian
    }

    private fun unpackRect(src: ByteArray, srcOff: Int, x: Int, y: Int, w: Int, h: Int, drop: Int) {
        var s = srcOff
        val d = drop.coerceIn(0, 7)
        val lr = luts[0][d]; val lg = luts[1][d]; val lb = luts[2][d]
        val rs = pf.redShift; val gs = pf.greenShift; val bs = pf.blueShift
        val rm = (1 shl pf.redBits) - 1; val gm = (1 shl pf.greenBits) - 1; val bm = (1 shl pf.blueBits) - 1
        for (row in 0 until h) {
            var p = ((y + row) * width + x) * 4
            for (col in 0 until w) {
                var word = src[s].toInt() and 0xff
                if (bpp > 1) word = word or ((src[s + 1].toInt() and 0xff) shl 8)
                if (bpp > 2) word = word or ((src[s + 2].toInt() and 0xff) shl 16)
                if (bpp > 3) word = word or ((src[s + 3].toInt() and 0xff) shl 24)
                s += bpp
                pixels[p] = lr[(word ushr rs) and rm].toByte()
                pixels[p + 1] = lg[(word ushr gs) and gm].toByte()
                pixels[p + 2] = lb[(word ushr bs) and bm].toByte()
                pixels[p + 3] = -1
                p += 4
            }
        }
    }

    private fun fillRect(x: Int, y: Int, w: Int, h: Int, rgba: Int) {
        val r = (rgba ushr 24).toByte(); val g = (rgba ushr 16).toByte(); val b = (rgba ushr 8).toByte()
        for (row in 0 until h) {
            var p = ((y + row) * width + x) * 4
            for (col in 0 until w) { pixels[p] = r; pixels[p + 1] = g; pixels[p + 2] = b; pixels[p + 3] = -1; p += 4 }
        }
    }

    private fun writeArgb(src: IntArray, x: Int, y: Int, w: Int, h: Int, drop: Int) {
        val l = luts[0][drop.coerceIn(0, 7)].takeIf { pf.redBits == 8 } ?: buildLut(8, drop)
        var s = 0
        for (row in 0 until h) {
            var p = ((y + row) * width + x) * 4
            for (col in 0 until w) {
                val c = src[s++]
                pixels[p] = l[(c ushr 16) and 0xff].toByte()
                pixels[p + 1] = l[(c ushr 8) and 0xff].toByte()
                pixels[p + 2] = l[c and 0xff].toByte()
                pixels[p + 3] = -1
                p += 4
            }
        }
    }

    /** Copies a native-coordinate region as tightly packed RGBA rows into [dst] (size >= w*h*4). */
    @Synchronized
    fun copyRegion(x: Int, y: Int, w: Int, h: Int, dst: ByteArray, dstOff: Int = 0) {
        val rowBytes = w * 4
        for (row in 0 until h) {
            System.arraycopy(pixels, ((y + row) * width + x) * 4, dst, dstOff + row * rowBytes, rowBytes)
        }
    }

    @Synchronized
    fun snapshot(): ByteArray = pixels.copyOf()

    companion object {
        fun buildLuts(bits: Int): Array<IntArray> = Array(8) { drop -> buildLut(bits, drop) }

        /**
         * Quantization reconstruction as described for the protocol: the MPC may drop low bits; the client
         * ORs the top `drop` bits back in (value |= value >> (bits - drop)), then widens sub-8-bit channels
         * by bit repetition.
         */
        fun buildLut(bits: Int, dropBits: Int): IntArray {
            val n = 1 shl bits
            return IntArray(n) { raw ->
                var v = raw
                val drop = minOf(dropBits, bits - 1)
                if (drop > 0) v = v or (v ushr (bits - drop))
                expandTo8(v, bits)
            }
        }

        fun expandTo8(v: Int, bits: Int): Int {
            if (bits >= 8) return v and 0xff
            var out = 0
            var filled = 0
            while (filled < 8) { out = (out shl bits) or v; filled += bits }
            return (out ushr (filled - 8)) and 0xff
        }
    }
}
