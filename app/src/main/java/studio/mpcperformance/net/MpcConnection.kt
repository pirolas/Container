package studio.mpcperformance.net

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import studio.mpcperformance.core.audio.LevelMeter
import studio.mpcperformance.core.protocol.AudioFormat
import studio.mpcperformance.core.protocol.ClientConfig
import studio.mpcperformance.core.protocol.ClientListener
import studio.mpcperformance.core.protocol.ConnState
import studio.mpcperformance.core.protocol.DeviceInfo
import studio.mpcperformance.core.protocol.FrameHeader
import studio.mpcperformance.core.protocol.Hello
import studio.mpcperformance.core.protocol.MsgType
import studio.mpcperformance.core.protocol.RemoteScreenClient
import studio.mpcperformance.core.protocol.ServerInit
import studio.mpcperformance.core.screen.BytePool
import studio.mpcperformance.core.screen.DirtyRect
import studio.mpcperformance.core.screen.JpegDecoder
import studio.mpcperformance.core.screen.ScreenDecoder
import studio.mpcperformance.core.screen.ScreenDelta
import studio.mpcperformance.core.screen.ScreenDeltaQueue
import studio.mpcperformance.core.sync.AudioClockMapper
import java.util.ArrayDeque

/** JPEG rectangles through the platform decoder (hardware-accelerated where available). */
class AndroidJpegDecoder : JpegDecoder {
    private var reuse: Bitmap? = null
    override fun decode(data: ByteArray, offset: Int, length: Int, width: Int, height: Int, out: IntArray): Boolean {
        val o = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
            reuse?.let { if (it.width == width && it.height == height) inBitmap = it }
        }
        val bmp = runCatching { BitmapFactory.decodeByteArray(data, offset, length, o) }.getOrNull()
            ?: runCatching { BitmapFactory.decodeByteArray(data, offset, length, BitmapFactory.Options()) }.getOrNull() ?: return false
        if (bmp.width != width || bmp.height != height) return false
        bmp.getPixels(out, 0, width, 0, 0, width, height)
        reuse = bmp
        return true
    }
}

/** Everything the engine needs to know about the stream, as plain values (read from any thread). */
data class StreamInfo(
    val state: ConnState = ConnState.Idle,
    val hello: Hello? = null,
    val init: ServerInit? = null,
    val device: DeviceInfo? = null,
    val audio: AudioFormat? = null,
)

interface AudioConsumer {
    fun onMpcAudio(pcm: ShortArray, frames: Int, format: AudioFormat, firstIndex: Long, arrivalNs: Long, epoch: Int, mapper: AudioClockMapper)
    fun onAudioFormat(format: AudioFormat, epoch: Int)
}

/**
 * Bridges the protocol client to the app: screen updates become timestamped GPU deltas, audio goes to
 * the meter/monitor/recorder with its clock mapping, and connection facts are published for the UI.
 */
class MpcConnection(
    private val config: ClientConfig,
    val deltas: ScreenDeltaQueue,
    private val pool: BytePool,
    private val audio: AudioConsumer,
    private val onInfo: (StreamInfo) -> Unit,
    private val onLog: (String) -> Unit,
    private val onScreenChange: (Long) -> Unit,
) {
    @Volatile var info = StreamInfo(); private set
    @Volatile var decoder: ScreenDecoder? = null; private set
    @Volatile var mapper: AudioClockMapper? = null; private set
    @Volatile var meter: LevelMeter? = null; private set
    private var generation = 0
    private val frameTimes = ArrayDeque<Long>()
    @Volatile var screenFps = 0f; private set
    private val clock: () -> Long = SystemClock::elapsedRealtimeNanos
    val log = ArrayDeque<String>()
    private var lastAudioArrival = 0L

    private val listener = object : ClientListener {
        override fun onState(state: ConnState) {
            publish(info.copy(state = state))
            if (state !is ConnState.Streaming) { screenFps = 0f }
            log("Stato: $state")
        }
        override fun onHello(hello: Hello) { publish(info.copy(hello = hello)); log("Hello: protocollo v${hello.version}, flag 0x${hello.flags.toString(16)}") }
        override fun onDeviceInfo(info: DeviceInfo) { publish(this@MpcConnection.info.copy(device = info)); log("Dispositivo: ${info.model}, firmware ${info.firmware}") }
        override fun onServerInit(init: ServerInit, decoder: ScreenDecoder, generation: Int) {
            this@MpcConnection.decoder = decoder
            this@MpcConnection.generation = generation
            deltas.clearAndRequestResync()
            val px = pool.obtain(4)
            deltas.push(ScreenDelta(generation, clock(), 0, 0, 0, 0, px, true, init.nativeWidth, init.nativeHeight, init.rotation))
            publish(info.copy(init = init))
        }
        override fun onFrame(decoder: ScreenDecoder, header: FrameHeader, dirty: List<DirtyRect>, arrivalNs: Long, generation: Int) {
            if (dirty.isEmpty()) return
            val rects = if (dirty.size > 16) listOf(union(dirty)) else dirty
            for (r in rects) {
                val buf = pool.obtain(r.w * r.h * 4)
                decoder.copyRegion(r.x, r.y, r.w, r.h, buf)
                deltas.push(ScreenDelta(generation, arrivalNs, r.x, r.y, r.w, r.h, buf, false, decoder.width, decoder.height, decoder.init.rotation))
            }
            frameTimes.addLast(arrivalNs)
            while (frameTimes.isNotEmpty() && arrivalNs - frameTimes.first() > 2_000_000_000L) frameTimes.removeFirst()
            screenFps = if (frameTimes.size > 1) (frameTimes.size - 1) * 1e9f / (arrivalNs - frameTimes.first()).coerceAtLeast(1) else 0f
            onScreenChange(arrivalNs)
        }
        override fun onAudioFormat(format: AudioFormat, epoch: Int) {
            mapper = AudioClockMapper(format.sampleRate)
            meter = LevelMeter(format.channels)
            publish(info.copy(audio = format))
            audio.onAudioFormat(format, epoch)
        }
        override fun onAudio(pcm: ShortArray, frames: Int, format: AudioFormat, firstIndex: Long, arrivalNs: Long, epoch: Int) {
            val m = mapper ?: return
            m.observe(firstIndex, arrivalNs)
            meter?.process(pcm, frames, arrivalNs)
            lastAudioArrival = arrivalNs
            audio.onMpcAudio(pcm, frames, format, firstIndex, arrivalNs, epoch, m)
        }
        override fun onAudioError(reason: String) { log("Audio: $reason") }
        override fun onBye(reason: String) { log("Bye dalla MPC: $reason") }
        override fun onLog(message: String) { log(message) }
        override fun onRawMessage(type: Int, length: Int, arrivalNs: Long) {
            if (type != MsgType.FRAME_UPDATE && type != MsgType.AUDIO_PACKET && type != MsgType.PING && type != MsgType.PONG) log("← ${MsgType.name(type)} ($length byte)")
        }
    }

    private val client = RemoteScreenClient(config, listener, AndroidJpegDecoder(), clock)
    val stats get() = client.stats
    val audioActive: Boolean get() = clock() - lastAudioArrival < 1_000_000_000L

    private fun union(d: List<DirtyRect>): DirtyRect {
        var l = Int.MAX_VALUE; var t = Int.MAX_VALUE; var r = 0; var b = 0
        for (x in d) { l = minOf(l, x.x); t = minOf(t, x.y); r = maxOf(r, x.x + x.w); b = maxOf(b, x.y + x.h) }
        return DirtyRect(l, t, r - l, b - t)
    }

    private fun publish(i: StreamInfo) { info = i; onInfo(i) }

    @Synchronized
    private fun log(s: String) {
        val line = "${String.format(java.util.Locale.US, "%.3f", clock() / 1e9)}  $s"
        log.addLast(line); while (log.size > 400) log.removeFirst()
        onLog(line)
    }

    @Synchronized fun logSnapshot(): List<String> = log.toList()

    fun start() = client.start()
    fun stop() { client.stop() }
    fun setAudioEnabled(on: Boolean) = client.setAudioEnabled(on)
    fun setFps(fps: Int) = client.setFpsLimit(fps)
    fun requestRefresh() = client.requestFullRefresh()
    fun pointer(phase: Int, x: Int, y: Int) = client.sendPointer(phase, x, y)
    fun releaseInput() = client.releaseAllInput()
}
