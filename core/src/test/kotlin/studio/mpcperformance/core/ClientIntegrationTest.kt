package studio.mpcperformance.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import studio.mpcperformance.core.protocol.AudioFormat
import studio.mpcperformance.core.protocol.ClientConfig
import studio.mpcperformance.core.protocol.ClientListener
import studio.mpcperformance.core.protocol.ConnState
import studio.mpcperformance.core.protocol.FrameHeader
import studio.mpcperformance.core.protocol.RemoteScreenClient
import studio.mpcperformance.core.protocol.RemoteScreenProbe
import studio.mpcperformance.core.protocol.ServerInit
import studio.mpcperformance.core.screen.DirtyRect
import studio.mpcperformance.core.screen.ScreenDecoder
import studio.mpcperformance.core.sync.AudioClockMapper
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * SIMULATED end-to-end test: the Kotlin client against tools/mock_mpc.py on loopback.
 * Validates handshake, decoding, ACK flow control, ping, audio framing and reconnection.
 * It does not prove compatibility with a real MPC.
 */
class ClientIntegrationTest {
    private val procs = ArrayList<Process>()

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun startMock(port: Int, vararg extra: String): Process {
        val script = System.getProperty("mock.server") ?: "tools/mock_mpc.py"
        assumeTrue("python3 + mock available", File(script).exists())
        val p = ProcessBuilder(listOf("python3", script, "--host", "127.0.0.1", "--port", port.toString(), "--password", "test1234") + extra)
            .redirectErrorStream(true).start()
        procs += p
        val line = p.inputStream.bufferedReader().readLine()
        assertTrue("mock started: $line", line?.contains("listening") == true)
        Thread { runCatching { p.inputStream.bufferedReader().forEachLine { println("[mock] $it") } } }.apply { isDaemon = true; start() }
        return p
    }

    @After fun cleanup() { procs.forEach { it.destroyForcibly() } }

    @Test fun streamsScreenAndAudio() {
        val port = freePort()
        startMock(port, "--fps", "30", "--drift-ppm", "100", "--jitter-ms", "4")
        assertTrue(RemoteScreenProbe.probe("127.0.0.1", port) != null)
        val init = CountDownLatch(1)
        val frames = AtomicInteger()
        val audioFrames = AtomicLong()
        val fmt = arrayOfNulls<AudioFormat>(1)
        val states = CopyOnWriteArrayList<ConnState>()
        val mapper = AudioClockMapper(48000)
        var lastDecoder: ScreenDecoder? = null
        val client = RemoteScreenClient(ClientConfig("127.0.0.1", port, "test1234"), object : ClientListener {
            override fun onState(state: ConnState) { states += state }
            override fun onServerInit(init: ServerInit, decoder: ScreenDecoder, generation: Int) { lastDecoder = decoder; initLatch(init) }
            fun initLatch(i: ServerInit) { assertEquals(1280, i.nativeWidth); init.countDown() }
            override fun onFrame(decoder: ScreenDecoder, header: FrameHeader, dirty: List<DirtyRect>, arrivalNs: Long, generation: Int) { frames.incrementAndGet() }
            override fun onAudioFormat(format: AudioFormat, epoch: Int) { fmt[0] = format }
            override fun onAudio(pcm: ShortArray, frames: Int, format: AudioFormat, firstIndex: Long, arrivalNs: Long, epoch: Int) {
                audioFrames.addAndGet(frames.toLong()); mapper.observe(firstIndex, arrivalNs)
            }
        }, jpeg = null)
        client.start()
        assertTrue(init.await(10, TimeUnit.SECONDS))
        Thread.sleep(4000)
        client.stop(); client.join(3000)
        println("frames=${frames.get()} audioFrames=${audioFrames.get()} rtt=${client.stats.minRttNs / 1e6}ms ${mapper.describe()} states=$states")
        assertTrue("frames ${frames.get()}", frames.get() > 60)
        assertEquals(48000, fmt[0]!!.sampleRate)
        assertTrue("audio ${audioFrames.get()}", audioFrames.get() > 48000 * 3)
        assertEquals(0L, client.stats.audioGapFrames.get())
        assertTrue(client.stats.minRttNs < 100_000_000L)
        // screen content: centre row contains the red moving square somewhere
        val px = lastDecoder!!.snapshot()
        val y = 400
        var red = 0
        for (x in 0 until 1280) { val o = (y * 1280 + x) * 4; if ((px[o].toInt() and 0xff) > 200 && (px[o + 1].toInt() and 0xff) < 60) red++ }
        assertTrue("red pixels $red", red > 100)
        assertTrue(states.any { it is ConnState.Streaming })
    }

    @Test fun wrongPasswordIsTerminal() {
        val port = freePort()
        startMock(port)
        val done = CountDownLatch(1)
        var failed: ConnState.Failed? = null
        val client = RemoteScreenClient(ClientConfig("127.0.0.1", port, "nope"), object : ClientListener {
            override fun onState(state: ConnState) { if (state is ConnState.Failed) { failed = state; done.countDown() } }
        }, null)
        client.start()
        assertTrue(done.await(15, TimeUnit.SECONDS))
        assertTrue(failed!!.reason, failed!!.reason.contains("Password"))
        client.stop()
    }

    @Test fun badServerProofIsRejected() {
        val port = freePort()
        startMock(port, "--bad-server-proof")
        val done = CountDownLatch(1)
        var failed: ConnState.Failed? = null
        val client = RemoteScreenClient(ClientConfig("127.0.0.1", port, "test1234"), object : ClientListener {
            override fun onState(state: ConnState) { if (state is ConnState.Failed) { failed = state; done.countDown() } }
        }, null)
        client.start()
        assertTrue(done.await(15, TimeUnit.SECONDS))
        assertTrue(failed!!.reason, failed!!.reason.contains("password"))
        client.stop()
    }

    @Test fun reconnectsAfterDrop() {
        val port = freePort()
        startMock(port, "--drop-after", "1.5")
        val streams = AtomicInteger()
        val retries = AtomicInteger()
        val client = RemoteScreenClient(ClientConfig("127.0.0.1", port, "test1234"), object : ClientListener {
            override fun onState(state: ConnState) {
                if (state is ConnState.Streaming) streams.incrementAndGet()
                if (state is ConnState.RetryWait) retries.incrementAndGet()
            }
        }, null)
        client.start()
        val end = System.nanoTime() + 12_000_000_000L
        while (streams.get() < 2 && System.nanoTime() < end) Thread.sleep(100)
        client.stop()
        assertTrue("streams ${streams.get()} retries ${retries.get()}", streams.get() >= 2 && retries.get() >= 1)
    }
}
