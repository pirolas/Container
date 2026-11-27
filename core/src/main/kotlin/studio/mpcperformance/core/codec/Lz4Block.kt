package studio.mpcperformance.core.codec

/**
 * Raw LZ4 *block* decoder (not the LZ4 frame format). Used by the MPC for screen rectangles (codec 1).
 * Bounds-checked: returns false on any malformed input instead of throwing or over-reading.
 */
object Lz4Block {
    fun decompress(src: ByteArray, srcOff: Int, srcLen: Int, dst: ByteArray, dstOff: Int, expected: Int): Boolean {
        if (srcLen <= 0 || expected <= 0 || dstOff + expected > dst.size || srcOff + srcLen > src.size) return false
        val end = srcOff + srcLen
        val outEnd = dstOff + expected
        var ip = srcOff
        var op = dstOff
        while (ip < end) {
            val token = src[ip++].toInt() and 0xff
            var lit = token ushr 4
            if (lit == 15) {
                var b: Int
                do {
                    if (ip >= end) return false
                    b = src[ip++].toInt() and 0xff
                    lit += b
                    if (lit > expected) return false
                } while (b == 255)
            }
            if (lit > end - ip || lit > outEnd - op) return false
            System.arraycopy(src, ip, dst, op, lit)
            ip += lit; op += lit
            if (ip == end) return op == outEnd // last sequence has literals only
            if (end - ip < 2) return false
            val dist = (src[ip].toInt() and 0xff) or ((src[ip + 1].toInt() and 0xff) shl 8)
            ip += 2
            if (dist == 0 || dist > op - dstOff) return false
            var m = (token and 15) + 4
            if ((token and 15) == 15) {
                var b: Int
                do {
                    if (ip >= end) return false
                    b = src[ip++].toInt() and 0xff
                    m += b
                    if (m > expected) return false
                } while (b == 255)
            }
            if (m > outEnd - op) return false
            var from = op - dist
            if (dist >= m) {
                System.arraycopy(dst, from, dst, op, m); op += m
            } else {
                // Overlapping copy must go byte by byte (run-length style matches).
                repeat(m) { dst[op++] = dst[from++] }
            }
        }
        return op == outEnd
    }

    /** Minimal greedy LZ4 block compressor, used only by tests and the diagnostics self-test. */
    fun compress(src: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val table = IntArray(1 shl 16) { -1 }
        var anchor = 0
        var i = 0
        val n = src.size
        fun hash(p: Int): Int {
            val v = (src[p].toInt() and 0xff) or ((src[p + 1].toInt() and 0xff) shl 8) or
                ((src[p + 2].toInt() and 0xff) shl 16) or ((src[p + 3].toInt() and 0xff) shl 24)
            return (v * -1640531535 ushr 16) and 0xffff
        }
        fun writeLen(len: Int) { var l = len; while (l >= 255) { out.write(255); l -= 255 }; out.write(l) }
        // The last 5 bytes must be literals; matches must not start within the last 12 bytes.
        while (i + 12 <= n) {
            val h = hash(i)
            val ref = table[h]
            table[h] = i
            if (ref >= 0 && i - ref <= 65535 && src[ref] == src[i] && src[ref + 1] == src[i + 1] && src[ref + 2] == src[i + 2] && src[ref + 3] == src[i + 3]) {
                var len = 4
                while (i + len < n - 5 && src[ref + len] == src[i + len]) len++
                val lit = i - anchor
                val token = (minOf(lit, 15) shl 4) or minOf(len - 4, 15)
                out.write(token)
                if (lit >= 15) writeLen(lit - 15)
                out.write(src, anchor, lit)
                val d = i - ref
                out.write(d and 0xff); out.write(d ushr 8)
                if (len - 4 >= 15) writeLen(len - 4 - 15)
                i += len
                anchor = i
            } else {
                i++
            }
        }
        val lit = n - anchor
        out.write(minOf(lit, 15) shl 4)
        if (lit >= 15) writeLen(lit - 15)
        out.write(src, anchor, lit)
        return out.toByteArray()
    }
}
