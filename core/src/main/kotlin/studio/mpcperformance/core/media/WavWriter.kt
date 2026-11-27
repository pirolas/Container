package studio.mpcperformance.core.media

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * 16-bit PCM WAV writer for the untouched MPC stream (and the optional microphone track).
 * The header reserves a JUNK chunk that becomes a `ds64` chunk (RF64, EBU Tech 3306) if the data grows
 * beyond 4 GiB. The header is refreshed every few seconds, so an interrupted file is readable up to
 * the last refresh even before [repair] runs.
 */
class WavWriter(
    private val ch: FileChannel,
    val sampleRate: Int,
    val channels: Int,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val buf = ByteBuffer.allocateDirect(256 * 1024).order(ByteOrder.LITTLE_ENDIAN)
    var dataBytes = 0L; private set
    private var lastHeaderMs = 0L
    private var closed = false

    init {
        writeHeader(0)
        ch.position(HEADER_SIZE.toLong())
    }

    val framesWritten: Long get() = dataBytes / (2 * channels)

    fun write(pcm: ShortArray, frames: Int, offsetFrames: Int = 0) {
        check(!closed)
        val n = frames * channels
        var i = offsetFrames * channels
        val end = i + n
        while (i < end) {
            if (buf.remaining() < 2) flush()
            buf.putShort(pcm[i++])
        }
        dataBytes += n * 2L
        val now = nowMs()
        if (now - lastHeaderMs > 3000) { flush(); writeHeader(dataBytes); lastHeaderMs = now }
    }

    fun writeSilence(frames: Long) {
        if (frames <= 0) return
        flush()
        var left = frames * channels * 2
        val zeros = ByteBuffer.allocateDirect(minOf(left, 1L shl 20).toInt())
        while (left > 0) {
            zeros.clear(); zeros.limit(minOf(left, zeros.capacity().toLong()).toInt())
            while (zeros.hasRemaining()) ch.write(zeros)
            left -= zeros.limit()
        }
        dataBytes += frames * channels * 2
    }

    private fun flush() {
        buf.flip()
        while (buf.hasRemaining()) ch.write(buf)
        buf.clear()
    }

    private fun writeHeader(data: Long) = writeHeader(ch, sampleRate, channels, data)

    fun close() {
        if (closed) return
        flush()
        writeHeader(dataBytes)
        ch.force(true)
        closed = true
    }

    companion object {
        const val HEADER_SIZE = 12 + 36 + 24 + 8 // RIFF/WAVE + JUNK(28) + fmt(16) + data hdr

        fun writeHeader(ch: FileChannel, rate: Int, channels: Int, dataBytes: Long) {
            val h = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            val rf64 = dataBytes + HEADER_SIZE - 8 > 0xffffffffL
            val riffSize = dataBytes + HEADER_SIZE - 8
            h.put((if (rf64) "RF64" else "RIFF").toByteArray()); h.putInt(if (rf64) -1 else riffSize.toInt())
            h.put("WAVE".toByteArray())
            h.put((if (rf64) "ds64" else "JUNK").toByteArray()); h.putInt(28)
            if (rf64) {
                h.putLong(riffSize); h.putLong(dataBytes); h.putLong(dataBytes / (2 * channels)); h.putInt(0)
            } else {
                repeat(28) { h.put(0) }
            }
            h.put("fmt ".toByteArray()); h.putInt(16)
            h.putShort(1); h.putShort(channels.toShort()); h.putInt(rate); h.putInt(rate * channels * 2)
            h.putShort((channels * 2).toShort()); h.putShort(16)
            h.put("data".toByteArray()); h.putInt(if (rf64) -1 else dataBytes.toInt())
            h.flip()
            var p = 0L
            while (h.hasRemaining()) p += ch.write(h, p)
        }

        /** Fixes the header of an interrupted file from its actual size. */
        fun repair(ch: FileChannel, rate: Int, channels: Int): Long {
            val data = ((ch.size() - HEADER_SIZE).coerceAtLeast(0) / (2 * channels)) * (2 * channels)
            ch.truncate(HEADER_SIZE + data)
            writeHeader(ch, rate, channels, data)
            ch.force(true)
            return data
        }
    }
}
