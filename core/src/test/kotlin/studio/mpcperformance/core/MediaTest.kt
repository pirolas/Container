package studio.mpcperformance.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import studio.mpcperformance.core.media.Mp4Recovery
import studio.mpcperformance.core.media.Mp4Writer
import studio.mpcperformance.core.media.TrackFormat
import studio.mpcperformance.core.media.WavWriter
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardOpenOption

private fun run(vararg cmd: String): String {
    val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText()
    val code = p.waitFor()
    if (code != 0) throw AssertionError("${cmd.joinToString(" ")} failed ($code):\n$out")
    return out
}

private fun hasFfmpeg() = runCatching { run("ffmpeg", "-version"); run("ffprobe", "-version"); true }.getOrDefault(false)

/** Elementary streams produced by ffmpeg, re-muxed by our writer, validated by ffprobe/ffmpeg. */
class Mp4WriterTest {
    private val dir: File = Files.createTempDirectory("mp4test").toFile()

    private fun makeStreams(): Pair<List<ByteArray>, List<ByteArray>> {
        val v = File(dir, "v.h264"); val a = File(dir, "a.aac")
        run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=30", "-t", "2", "-c:v", "libx264", "-bf", "0",
            "-g", "15", "-profile:v", "high", "-pix_fmt", "yuv420p", "-x264-params", "aud=1", "-bsf:v", "h264_mp4toannexb", "-f", "h264", v.path)
        run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=1000:sample_rate=48000", "-ac", "2", "-t", "2", "-c:a", "aac", "-b:a", "128k", "-f", "adts", a.path)
        val vb = v.readBytes()
        // split access units at AUD (NAL type 9)
        val aus = ArrayList<ByteArray>()
        var start = -1
        var i = 0
        while (i + 4 < vb.size) {
            if (vb[i].toInt() == 0 && vb[i + 1].toInt() == 0 && vb[i + 2].toInt() == 0 && vb[i + 3].toInt() == 1 && (vb[i + 4].toInt() and 0x1f) == 9) {
                if (start >= 0) aus += vb.copyOfRange(start, i)
                start = i
            }
            i++
        }
        aus += vb.copyOfRange(start, vb.size)
        val ab = a.readBytes()
        val frames = ArrayList<ByteArray>()
        var p = 0
        while (p + 7 <= ab.size) {
            val len = ((ab[p + 3].toInt() and 3) shl 11) or ((ab[p + 4].toInt() and 0xff) shl 3) or ((ab[p + 5].toInt() and 0xff) ushr 5)
            frames += ab.copyOfRange(p + 7, p + len)
            p += len
        }
        return aus to frames
    }

    private fun nals(au: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>(); var s = -1; var i = 0
        while (i + 3 < au.size) {
            if (au[i].toInt() == 0 && au[i + 1].toInt() == 0 && au[i + 2].toInt() == 1) { if (s >= 0) out += au.copyOfRange(s, if (au[i - 1].toInt() == 0) i - 1 else i); s = i + 3; i += 3; continue }
            i++
        }
        out += au.copyOfRange(s, au.size)
        return out
    }

    private fun writeFile(out: File, journal: File?, finish: Boolean): Pair<Int, Int> {
        val (aus, aac) = makeStreams()
        val n = nals(aus[0])
        val sps = n.first { (it[0].toInt() and 0x1f) == 7 }
        val pps = n.first { (it[0].toInt() and 0x1f) == 8 }
        val ch = RandomAccessFile(out, "rw").channel
        val jch = journal?.let { Files.newByteChannel(it.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE) as java.nio.channels.FileChannel }
        val w = Mp4Writer(ch, jch)
        val vt = w.addTrack(TrackFormat.Video(320, 240, sps, pps))
        // AAC-LC, 48 kHz (index 3), stereo: ASC = 0x11 0x90
        val at = w.addTrack(TrackFormat.Audio(48000, 2, byteArrayOf(0x11, 0x90.toByte()), 1024, 128000))
        w.start()
        var ai = 0
        aus.forEachIndexed { i, au ->
            val pts = i * 1_000_000L / 30 + 5_000 // first frame not exactly at 0: the writer pins it to 0
            val key = nals(au).any { (it[0].toInt() and 0x1f) == 5 }
            w.writeSample(vt, ByteBuffer.wrap(au), pts, key)
            while (ai < aac.size && ai * 1024L * 1_000_000 / 48000 <= pts) { w.writeSample(at, ByteBuffer.wrap(aac[ai]), ai * 1024L * 1_000_000 / 48000, true); ai++ }
        }
        while (ai < aac.size) { w.writeSample(at, ByteBuffer.wrap(aac[ai]), 0, true); ai++ }
        if (finish) w.finish()
        else { // simulate a crash: data on disk, journal flushed, no moov
            w.javaClass.getDeclaredMethod("flushData").apply { isAccessible = true }.invoke(w)
            w.javaClass.getDeclaredMethod("flushJournal", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(w, true)
        }
        ch.close(); jch?.close()
        return aus.size to aac.size
    }

    private fun probe(f: File): String = run("ffprobe", "-v", "error", "-show_entries", "stream=codec_type,codec_name,nb_frames,duration,width,height,sample_rate,channels", "-of", "compact", f.path)

    @Test fun ffprobeAcceptsOurMp4() {
        assumeTrue(hasFfmpeg())
        val f = File(dir, "out.mp4")
        val (nv, na) = writeFile(f, File(dir, "j1"), finish = true)
        val p = probe(f)
        println(p)
        assertTrue(p, p.contains("codec_name=h264") && p.contains("width=320") && p.contains("nb_frames=$nv"))
        assertTrue(p, p.contains("codec_name=aac") && p.contains("sample_rate=48000") && p.contains("channels=2"))
        // full decode without errors
        val dec = run("ffmpeg", "-v", "error", "-i", f.path, "-f", "null", "-")
        assertEquals("", dec.trim())
        assertTrue(na > 80)
    }

    @Test fun recoversInterruptedRecording() {
        assumeTrue(hasFfmpeg())
        val f = File(dir, "crash.mp4"); val j = File(dir, "crash.journal")
        val (nv, _) = writeFile(f, j, finish = false)
        // unplayable before recovery
        assertTrue(runCatching { probe(f) }.isFailure || !probe(f).contains("h264"))
        val report = RandomAccessFile(f, "rw").channel.use { Mp4Recovery.recover(it, j.readBytes()) }
        println(report)
        assertEquals(nv, report.samples[1])
        val p = probe(f)
        assertTrue(p, p.contains("codec_name=h264") && p.contains("nb_frames=$nv") && p.contains("codec_name=aac"))
        assertEquals("", run("ffmpeg", "-v", "error", "-i", f.path, "-f", "null", "-").trim())
    }
}

class WavWriterTest {
    @Test fun writesAndRepairs() {
        val dir = Files.createTempDirectory("wav").toFile()
        val f = File(dir, "a.wav")
        val ch = RandomAccessFile(f, "rw").channel
        val w = WavWriter(ch, 48000, 2)
        val pcm = ShortArray(4800) { (it * 3).toShort() }
        repeat(10) { w.write(pcm, 2400) }
        w.close(); ch.close()
        assertEquals(80L + 10 * 2400 * 4, f.length())
        val b = f.readBytes()
        assertEquals("RIFF", String(b, 0, 4)); assertEquals("data", String(b, 72, 4))
        if (hasFfmpeg()) assertTrue(run("ffprobe", "-v", "error", "-show_entries", "stream=sample_rate,channels,duration", "-of", "compact", f.path).contains("duration=0.5"))
        // interrupted file: header says 0 bytes, repair fixes it
        val g = File(dir, "b.wav")
        RandomAccessFile(g, "rw").channel.use { c -> WavWriter.writeHeader(c, 48000, 2, 0); c.write(ByteBuffer.wrap(ByteArray(9603)), 80) }
        RandomAccessFile(g, "rw").channel.use { c -> assertEquals(9600L, WavWriter.repair(c, 48000, 2)) }
        assertEquals(80L + 9600, g.length())
    }
}
