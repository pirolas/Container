package studio.mpcperformance.core.media

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Minimal, crash-recoverable MP4 (ISO-BMFF) writer for H.264 video + AAC audio.
 *
 * Why not MediaMuxer: MediaMuxer cannot add a track after start, keeps the sample table only in memory
 * and leaves an unplayable file if the process dies. Here every sample is written once, sequentially,
 * into a single 64-bit `mdat`; its size/offset/time are also appended to a small journal file. On a
 * normal stop the `moov` is appended; after a crash [Mp4Recovery] rebuilds the `moov` from the journal
 * in a fraction of a second, without re-encoding or copying media data.
 *
 * Not thread-safe: call from a single muxing thread.
 */
class Mp4Writer(
    private val ch: FileChannel,
    private val journal: FileChannel?,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val tracks = ArrayList<TrackState>()
    private val data = ByteBuffer.allocateDirect(1 shl 20)
    private val jbuf = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)
    private var filePos = 0L       // logical end of data (including what is buffered)
    private var mdatStart = 0L
    private var started = false
    private var finished = false
    private var lastFlushMs = 0L
    private var lastForceMs = 0L
    private val nalHeader = ByteBuffer.allocate(4)
    var bytesWritten = 0L; private set

    val trackStates: List<TrackState> get() = tracks
    val isFinished: Boolean get() = finished

    fun addTrack(format: TrackFormat): Int {
        check(!finished)
        val id = tracks.size + 1
        tracks += TrackState(id, format)
        if (started) journalTrack(id, format)
        return id
    }

    fun start() {
        check(!started)
        val ftyp = MoovBuilder.ftyp()
        writeRaw(ByteBuffer.wrap(ftyp))
        mdatStart = filePos
        val hdr = ByteBuffer.allocate(16)
        hdr.putInt(1); hdr.put("mdat".toByteArray()); hdr.putLong(0); hdr.flip()
        writeRaw(hdr)
        started = true
        if (journal != null) {
            jbuf.put("MPSJ".toByteArray()).put(1.toByte()).putLong(mdatStart)
            for (t in tracks) journalTrack(t.id, t.format)
            flushJournal(force = true)
        }
    }

    private fun journalTrack(id: Int, f: TrackFormat) {
        if (journal == null) return
        when (f) {
            is TrackFormat.Video -> {
                ensureJ(32 + f.sps.size + f.pps.size)
                jbuf.put('V'.code.toByte()).put(id.toByte()).putInt(f.width).putInt(f.height).putInt(f.timescale)
                    .putShort(f.sps.size.toShort()).put(f.sps).putShort(f.pps.size.toShort()).put(f.pps)
            }
            is TrackFormat.Audio -> {
                ensureJ(32 + f.asc.size)
                jbuf.put('A'.code.toByte()).put(id.toByte()).putInt(f.sampleRate).put(f.channels.toByte()).putInt(f.encoderDelay)
                    .putInt(f.avgBitrate).putShort(f.samplesPerFrame.toShort()).putShort(f.asc.size.toShort()).put(f.asc)
            }
        }
    }

    private fun ensureJ(n: Int) { if (jbuf.remaining() < n) flushJournal(force = false) }

    /**
     * Writes one encoded sample. Video input is Annex-B (as produced by MediaCodec); it is converted to
     * 4-byte length-prefixed NAL units, dropping in-band SPS/PPS (they live in avcC).
     */
    fun writeSample(trackId: Int, buf: ByteBuffer, ptsUs: Long, keyFrame: Boolean) {
        check(started && !finished)
        val t = tracks[trackId - 1]
        val offset = filePos
        val size = when (t.format) {
            is TrackFormat.Video -> writeAnnexBAsAvcc(buf)
            is TrackFormat.Audio -> { val n = buf.remaining(); writeRaw(buf); n }
        }
        if (size == 0) return
        val time: Long = when (val f = t.format) {
            is TrackFormat.Audio -> t.sampleCount.toLong() * f.samplesPerFrame
            is TrackFormat.Video -> {
                if (t.sampleCount == 0) 0L
                else {
                    val raw = Math.floorDiv(ptsUs * f.timescale, 1_000_000L)
                    maxOf(raw, t.times[t.sampleCount - 1] + 1)
                }
            }
        }
        t.sizes.add(size); t.offsets.add(offset); t.times.add(time)
        if (keyFrame || t.format is TrackFormat.Audio) t.syncSamples.add(t.sampleCount)
        if (journal != null) {
            ensureJ(32)
            jbuf.put('S'.code.toByte()).put(trackId.toByte()).put(if (keyFrame) 1 else 0).putInt(size).putLong(offset).putLong(time)
        }
        val now = nowMs()
        if (now - lastFlushMs >= 1000) {
            flushData()
            flushJournal(force = now - lastForceMs >= 5000)
            lastFlushMs = now
        }
    }

    private fun writeAnnexBAsAvcc(buf: ByteBuffer): Int {
        val start = buf.position(); val end = buf.limit()
        var total = 0
        var i = findStart(buf, start, end)
        if (i < 0) { // no start code: assume a single NAL unit
            return writeNal(buf, start, end)
        }
        while (i >= 0) {
            val scLen = if (i + 3 < end && buf.get(i + 2).toInt() == 0) 4 else 3
            val nalStart = i + scLen
            var next = findStart(buf, nalStart, end)
            var nalEnd = if (next < 0) end else next
            while (nalEnd > nalStart && buf.get(nalEnd - 1).toInt() == 0 && next >= 0) nalEnd-- // trailing zeros before next start code
            if (nalEnd > nalStart) {
                val type = buf.get(nalStart).toInt() and 0x1f
                if (type != 7 && type != 8) total += writeNal(buf, nalStart, nalEnd)
            }
            i = next
        }
        buf.position(end)
        return total
    }

    /** Position of the next 00 00 01 (or 00 00 00 01) start code at or after [from], or -1. */
    private fun findStart(buf: ByteBuffer, from: Int, end: Int): Int {
        var i = from
        while (i + 2 < end) {
            val b2 = buf.get(i + 2).toInt()
            if (b2 > 1) { i += 3; continue }
            if (b2 == 1 && buf.get(i).toInt() == 0 && buf.get(i + 1).toInt() == 0) {
                return if (i > from && buf.get(i - 1).toInt() == 0) i - 1 else i
            }
            i++
        }
        return -1
    }

    private fun writeNal(buf: ByteBuffer, s: Int, e: Int): Int {
        val len = e - s
        nalHeader.clear(); nalHeader.putInt(len); nalHeader.flip()
        writeRaw(nalHeader)
        val dup = buf.duplicate(); dup.limit(e); dup.position(s)
        writeRaw(dup)
        return len + 4
    }

    private fun writeRaw(src: ByteBuffer) {
        val n = src.remaining()
        if (n > data.remaining()) flushData()
        if (n > data.capacity()) {
            flushData()
            while (src.hasRemaining()) ch.write(src)
        } else {
            data.put(src)
        }
        filePos += n
        bytesWritten += n
    }

    private fun flushData() {
        data.flip()
        while (data.hasRemaining()) ch.write(data)
        data.clear()
    }

    private fun flushJournal(force: Boolean) {
        val j = journal ?: return
        if (force) { flushData(); ch.force(false) }
        jbuf.flip()
        while (jbuf.hasRemaining()) j.write(jbuf)
        jbuf.clear()
        if (force) { j.force(false); lastForceMs = nowMs() }
    }

    /** Appends the moov and patches the mdat size. The file is then a regular, complete MP4. */
    fun finish(creationUnixSec: Long = System.currentTimeMillis() / 1000) {
        check(started && !finished)
        flushData()
        val mdatEnd = filePos
        val moov = MoovBuilder.build(tracks, creationUnixSec)
        val mb = ByteBuffer.wrap(moov)
        while (mb.hasRemaining()) ch.write(mb, mdatEnd + (moov.size - mb.remaining()))
        val size = ByteBuffer.allocate(8).putLong(mdatEnd - mdatStart); size.flip()
        while (size.hasRemaining()) ch.write(size, mdatStart + 8 + (8 - size.remaining()))
        ch.force(true)
        finished = true
        journal?.let { flushJournal(force = false); it.write(ByteBuffer.wrap(byteArrayOf('F'.code.toByte()))); it.force(true) }
    }

    fun durationUs(): Long = tracks.maxOfOrNull { if (it.sampleCount == 0) 0 else it.presentedDuration() * 1_000_000 / it.timescale } ?: 0
}

data class RecoveryReport(val samples: Map<Int, Int>, val durationUs: Long, val truncatedBytes: Long, val alreadyFinished: Boolean)

object Mp4Recovery {
    /**
     * Rebuilds a playable MP4 from an interrupted recording and its journal. Samples whose bytes did not
     * reach the file are dropped. Idempotent: an already finished file is left untouched.
     */
    fun recover(ch: FileChannel, journalBytes: ByteArray): RecoveryReport {
        val j = ByteBuffer.wrap(journalBytes).order(ByteOrder.LITTLE_ENDIAN)
        if (j.remaining() < 13) throw IOException("journal vuoto")
        val magic = ByteArray(4).also { j.get(it) }
        if (String(magic) != "MPSJ") throw IOException("journal non valido")
        j.get() // version
        val mdatStart = j.long
        val tracks = LinkedHashMap<Int, TrackState>()
        val fileSize = ch.size()
        var finished = false
        var lastEnd = mdatStart + 16
        try {
            while (j.hasRemaining()) {
                when (j.get().toInt().toChar()) {
                    'V' -> {
                        val id = j.get().toInt(); val w = j.int; val h = j.int; val ts = j.int
                        val sps = ByteArray(j.short.toInt() and 0xffff).also { j.get(it) }
                        val pps = ByteArray(j.short.toInt() and 0xffff).also { j.get(it) }
                        tracks[id] = TrackState(id, TrackFormat.Video(w, h, sps, pps, ts))
                    }
                    'A' -> {
                        val id = j.get().toInt(); val rate = j.int; val chs = j.get().toInt(); val delay = j.int; val br = j.int
                        val spf = j.short.toInt() and 0xffff
                        val asc = ByteArray(j.short.toInt() and 0xffff).also { j.get(it) }
                        tracks[id] = TrackState(id, TrackFormat.Audio(rate, chs, asc, delay, br, spf))
                    }
                    'S' -> {
                        val id = j.get().toInt(); val key = j.get().toInt() != 0; val size = j.int; val off = j.long; val time = j.long
                        val t = tracks[id] ?: continue
                        if (off + size > fileSize) break
                        t.sizes.add(size); t.offsets.add(off); t.times.add(time)
                        if (key || t.format is TrackFormat.Audio) t.syncSamples.add(t.sampleCount)
                        lastEnd = maxOf(lastEnd, off + size)
                    }
                    'F' -> finished = true
                    else -> break
                }
            }
        } catch (_: java.nio.BufferUnderflowException) {
            // truncated last record: ignore it
        }
        if (finished) return RecoveryReport(tracks.mapValues { it.value.sampleCount }, 0, 0, true)
        if (fileSize < mdatStart + 16 || tracks.values.all { it.sampleCount == 0 }) throw IOException("nessun campione registrato")
        val truncated = fileSize - lastEnd
        ch.truncate(lastEnd)
        val moov = MoovBuilder.build(tracks.values.toList(), System.currentTimeMillis() / 1000)
        val mb = ByteBuffer.wrap(moov)
        while (mb.hasRemaining()) ch.write(mb, lastEnd + (moov.size - mb.remaining()))
        val size = ByteBuffer.allocate(8).putLong(lastEnd - mdatStart); size.flip()
        while (size.hasRemaining()) ch.write(size, mdatStart + 8 + (8 - size.remaining()))
        ch.force(true)
        val dur = tracks.values.maxOfOrNull { if (it.sampleCount == 0) 0 else it.presentedDuration() * 1_000_000 / it.timescale } ?: 0
        return RecoveryReport(tracks.mapValues { it.value.sampleCount }, dur, truncated, false)
    }
}
