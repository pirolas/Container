package studio.mpcperformance.core.media

sealed class TrackFormat {
    data class Video(
        val width: Int, val height: Int,
        val sps: ByteArray, val pps: ByteArray,
        val timescale: Int = 90_000,
    ) : TrackFormat()

    data class Audio(
        val sampleRate: Int, val channels: Int,
        /** AudioSpecificConfig (codec-specific data from MediaCodec). */
        val asc: ByteArray,
        /** Encoder priming samples, removed for playback through an edit list. */
        val encoderDelay: Int,
        val avgBitrate: Int,
        val samplesPerFrame: Int = 1024,
    ) : TrackFormat()
}

class LongList(initial: Int = 1024) {
    var a = LongArray(initial); var size = 0
    fun add(v: Long) { if (size == a.size) a = a.copyOf(a.size * 2); a[size++] = v }
    operator fun get(i: Int) = a[i]
}

class IntList(initial: Int = 1024) {
    var a = IntArray(initial); var size = 0
    fun add(v: Int) { if (size == a.size) a = a.copyOf(a.size * 2); a[size++] = v }
    operator fun get(i: Int) = a[i]
}

class TrackState(val id: Int, val format: TrackFormat) {
    val sizes = IntList()
    val offsets = LongList()
    val times = LongList() // decode = presentation time (no B-frames), track timescale
    val syncSamples = IntList() // 1-based sample numbers
    val timescale: Int get() = when (format) { is TrackFormat.Video -> format.timescale; is TrackFormat.Audio -> format.sampleRate }
    val sampleCount: Int get() = sizes.size

    fun lastDelta(): Long = when {
        format is TrackFormat.Audio -> format.samplesPerFrame.toLong()
        sampleCount >= 2 -> (times[sampleCount - 1] - times[sampleCount - 2]).coerceAtLeast(1)
        else -> (timescale / 30).toLong()
    }

    fun mediaDuration(): Long = if (sampleCount == 0) 0 else times[sampleCount - 1] + lastDelta()

    /** Duration after the edit list (priming removed), in track timescale. */
    fun presentedDuration(): Long {
        val delay = (format as? TrackFormat.Audio)?.encoderDelay?.toLong() ?: 0L
        return (mediaDuration() - delay).coerceAtLeast(0)
    }
}

/** Big-endian ISO-BMFF box builder with nested size back-patching. */
class BoxWriter {
    private var buf = ByteArray(64 * 1024)
    private var n = 0
    private val stack = ArrayList<Int>()

    private fun ensure(k: Int) { if (n + k > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, n + k)) }
    fun begin(type: String) { stack.add(n); u32(0); fourcc(type) }
    fun beginFull(type: String, version: Int, flags: Int) { begin(type); u8(version); u24(flags) }
    fun end() {
        val start = stack.removeAt(stack.size - 1)
        val size = n - start
        buf[start] = (size ushr 24).toByte(); buf[start + 1] = (size ushr 16).toByte()
        buf[start + 2] = (size ushr 8).toByte(); buf[start + 3] = size.toByte()
    }
    fun u8(v: Int) { ensure(1); buf[n++] = v.toByte() }
    fun u16(v: Int) { u8(v ushr 8); u8(v) }
    fun u24(v: Int) { u8(v ushr 16); u8(v ushr 8); u8(v) }
    fun u32(v: Long) { ensure(4); for (s in intArrayOf(24, 16, 8, 0)) buf[n++] = (v ushr s).toByte() }
    fun u32(v: Int) = u32(v.toLong() and 0xffffffffL)
    fun u64(v: Long) { ensure(8); for (s in 56 downTo 0 step 8) buf[n++] = (v ushr s).toByte() }
    fun fourcc(s: String) { ensure(4); for (c in s) buf[n++] = c.code.toByte() }
    fun bytes(b: ByteArray) { ensure(b.size); System.arraycopy(b, 0, buf, n, b.size); n += b.size }
    fun zeros(k: Int) { ensure(k); java.util.Arrays.fill(buf, n, n + k, 0); n += k }
    fun size() = n
    fun toByteArray(): ByteArray { check(stack.isEmpty()); return buf.copyOf(n) }
}

object MoovBuilder {
    const val MOVIE_TIMESCALE = 1000
    private const val EPOCH_1904 = 2_082_844_800L

    private fun toMovie(t: Long, ts: Int) = t * MOVIE_TIMESCALE / ts

    fun build(tracks: List<TrackState>, creationUnixSec: Long): ByteArray {
        val b = BoxWriter()
        val ct = creationUnixSec + EPOCH_1904
        val movieDur = tracks.maxOfOrNull { toMovie(it.presentedDuration(), it.timescale) } ?: 0
        b.begin("moov")
        b.beginFull("mvhd", 1, 0)
        b.u64(ct); b.u64(ct); b.u32(MOVIE_TIMESCALE); b.u64(movieDur)
        b.u32(0x00010000); b.u16(0x0100); b.zeros(10)
        matrix(b)
        b.zeros(24)
        b.u32((tracks.maxOfOrNull { it.id } ?: 0) + 1)
        b.end()
        for (t in tracks) if (t.sampleCount > 0) trak(b, t, ct)
        b.end()
        return b.toByteArray()
    }

    private fun matrix(b: BoxWriter) {
        b.u32(0x00010000); b.u32(0); b.u32(0)
        b.u32(0); b.u32(0x00010000); b.u32(0)
        b.u32(0); b.u32(0); b.u32(0x40000000)
    }

    private fun trak(b: BoxWriter, t: TrackState, ct: Long) {
        val isVideo = t.format is TrackFormat.Video
        val presented = toMovie(t.presentedDuration(), t.timescale)
        b.begin("trak")
        b.beginFull("tkhd", 1, 0x000003)
        b.u64(ct); b.u64(ct); b.u32(t.id); b.u32(0); b.u64(presented)
        b.zeros(8); b.u16(0); b.u16(if (isVideo) 0 else 1); b.u16(if (isVideo) 0 else 0x0100); b.u16(0)
        matrix(b)
        if (t.format is TrackFormat.Video) { b.u32(t.format.width shl 16); b.u32(t.format.height shl 16) } else { b.u32(0); b.u32(0) }
        b.end()
        // Edit list: plays the media from encoderDelay (AAC priming) or 0.
        b.begin("edts")
        b.beginFull("elst", 1, 0)
        b.u32(1)
        b.u64(presented)
        b.u64((t.format as? TrackFormat.Audio)?.encoderDelay?.toLong() ?: 0L)
        b.u16(1); b.u16(0)
        b.end(); b.end()
        b.begin("mdia")
        b.beginFull("mdhd", 1, 0)
        b.u64(ct); b.u64(ct); b.u32(t.timescale); b.u64(t.mediaDuration())
        b.u16(0x55c4) // 'und'
        b.u16(0)
        b.end()
        b.beginFull("hdlr", 0, 0)
        b.u32(0); b.fourcc(if (isVideo) "vide" else "soun"); b.zeros(12)
        b.bytes((if (isVideo) "MPC Performance Studio Video" else "MPC Performance Studio Audio").toByteArray()); b.u8(0)
        b.end()
        b.begin("minf")
        if (isVideo) { b.beginFull("vmhd", 0, 1); b.zeros(8); b.end() } else { b.beginFull("smhd", 0, 0); b.zeros(4); b.end() }
        b.begin("dinf"); b.beginFull("dref", 0, 0); b.u32(1); b.beginFull("url ", 0, 1); b.end(); b.end(); b.end()
        stbl(b, t)
        b.end() // minf
        b.end() // mdia
        b.end() // trak
    }

    private fun stbl(b: BoxWriter, t: TrackState) {
        b.begin("stbl")
        b.beginFull("stsd", 0, 0)
        b.u32(1)
        when (val f = t.format) {
            is TrackFormat.Video -> avc1(b, f)
            is TrackFormat.Audio -> mp4a(b, f)
        }
        b.end()
        // stts: run-length of sample durations
        val n = t.sampleCount
        val durCounts = LongList(64); val durValues = LongList(64)
        for (i in 0 until n) {
            val d = if (i + 1 < n) t.times[i + 1] - t.times[i] else t.lastDelta()
            if (durValues.size > 0 && durValues[durValues.size - 1] == d) durCounts.a[durCounts.size - 1]++ else { durCounts.add(1); durValues.add(d) }
        }
        b.beginFull("stts", 0, 0); b.u32(durCounts.size)
        for (i in 0 until durCounts.size) { b.u32(durCounts[i]); b.u32(durValues[i]) }
        b.end()
        if (t.format is TrackFormat.Video) {
            b.beginFull("stss", 0, 0); b.u32(t.syncSamples.size)
            for (i in 0 until t.syncSamples.size) b.u32(t.syncSamples[i])
            b.end()
        }
        b.beginFull("stsz", 0, 0); b.u32(0); b.u32(n)
        for (i in 0 until n) b.u32(t.sizes[i])
        b.end()
        // Chunks = runs of samples contiguous in the file.
        val chunkOffsets = LongList(256); val chunkSamples = IntList(256)
        for (i in 0 until n) {
            val contiguous = i > 0 && t.offsets[i] == t.offsets[i - 1] + t.sizes[i - 1]
            if (contiguous) chunkSamples.a[chunkSamples.size - 1]++ else { chunkOffsets.add(t.offsets[i]); chunkSamples.add(1) }
        }
        val stscFirst = IntList(64); val stscCount = IntList(64)
        for (c in 0 until chunkSamples.size) {
            if (stscCount.size == 0 || stscCount[stscCount.size - 1] != chunkSamples[c]) { stscFirst.add(c + 1); stscCount.add(chunkSamples[c]) }
        }
        b.beginFull("stsc", 0, 0); b.u32(stscFirst.size)
        for (i in 0 until stscFirst.size) { b.u32(stscFirst[i]); b.u32(stscCount[i]); b.u32(1) }
        b.end()
        b.beginFull("co64", 0, 0); b.u32(chunkOffsets.size)
        for (i in 0 until chunkOffsets.size) b.u64(chunkOffsets[i])
        b.end()
        b.end()
    }

    private fun avc1(b: BoxWriter, f: TrackFormat.Video) {
        b.begin("avc1")
        b.zeros(6); b.u16(1)
        b.zeros(16)
        b.u16(f.width); b.u16(f.height)
        b.u32(0x00480000); b.u32(0x00480000)
        b.u32(0); b.u16(1)
        val name = "AVC Coding".toByteArray()
        b.u8(name.size); b.bytes(name); b.zeros(31 - name.size)
        b.u16(0x0018); b.u16(0xffff)
        b.begin("avcC")
        b.u8(1)
        b.u8(f.sps.getOrElse(1) { 100 }.toInt() and 0xff)
        b.u8(f.sps.getOrElse(2) { 0 }.toInt() and 0xff)
        b.u8(f.sps.getOrElse(3) { 40 }.toInt() and 0xff)
        b.u8(0xff) // 4-byte NAL lengths
        b.u8(0xe1); b.u16(f.sps.size); b.bytes(f.sps)
        b.u8(1); b.u16(f.pps.size); b.bytes(f.pps)
        val profile = f.sps.getOrElse(1) { 66 }.toInt() and 0xff
        if (profile == 100 || profile == 110 || profile == 122 || profile == 144) {
            b.u8(0xfc or 1); b.u8(0xf8); b.u8(0xf8); b.u8(0) // 4:2:0, 8-bit, no SPS ext
        }
        b.end()
        b.end()
    }

    private fun descriptor(b: BoxWriter, tag: Int, size: Int) {
        b.u8(tag); b.u8(0x80); b.u8(0x80); b.u8(0x80); b.u8(size)
    }

    private fun mp4a(b: BoxWriter, f: TrackFormat.Audio) {
        b.begin("mp4a")
        b.zeros(6); b.u16(1)
        b.zeros(8)
        b.u16(f.channels); b.u16(16); b.u16(0); b.u16(0)
        b.u32((f.sampleRate.toLong() and 0xffff) shl 16)
        b.beginFull("esds", 0, 0)
        val dsi = f.asc.size
        val dcd = 13 + 5 + dsi
        val es = 3 + 5 + dcd + 5 + 1
        descriptor(b, 0x03, es)
        b.u16(0); b.u8(0)
        descriptor(b, 0x04, dcd)
        b.u8(0x40); b.u8(0x15); b.u24(0); b.u32(f.avgBitrate); b.u32(f.avgBitrate)
        descriptor(b, 0x05, dsi)
        b.bytes(f.asc)
        descriptor(b, 0x06, 1)
        b.u8(0x02)
        b.end()
        b.end()
    }

    fun ftyp(): ByteArray {
        val b = BoxWriter()
        b.begin("ftyp"); b.fourcc("isom"); b.u32(0x200); b.fourcc("isom"); b.fourcc("iso2"); b.fourcc("avc1"); b.fourcc("mp41"); b.end()
        return b.toByteArray()
    }
}
