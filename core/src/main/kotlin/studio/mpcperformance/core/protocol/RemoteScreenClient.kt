package studio.mpcperformance.core.protocol

import studio.mpcperformance.core.audio.AudioDecoder
import studio.mpcperformance.core.screen.DirtyRect
import studio.mpcperformance.core.screen.JpegDecoder
import studio.mpcperformance.core.screen.ScreenDecoder
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

data class ClientConfig(
    val host: String,
    val port: Int = ProtocolConstants.DEFAULT_PORT,
    val password: String,
    val audioWanted: Boolean = true,
    /** Default: PCM16 only, i.e. the MPC's 16-bit samples without any lossy step. */
    val audioCodecMask: Int = ProtocolConstants.AUDIO_CODEC_PCM16,
    val screenCodecMask: Int = ProtocolConstants.SCREEN_MASK_DEFAULT,
    /** 0 = server default. Low-power mode uses a lower value. */
    val fpsLimit: Int = 0,
    val autoReconnect: Boolean = true,
    /** Remote control: OFF unless the user explicitly enables it. */
    val allowControl: Boolean = false,
    val connectTimeoutMs: Int = 5_000,
    val handshakeTimeoutMs: Int = 8_000,
    val idleTimeoutMs: Int = 20_000,
    val pingIntervalMs: Int = 2_000,
    /** Creates the TCP socket (Android binds it to the Wi-Fi network that contains the MPC). */
    val socketFactory: (() -> Socket)? = null,
)

sealed class ConnState {
    object Idle : ConnState() { override fun toString() = "Idle" }
    data class Connecting(val attempt: Int) : ConnState()
    object Authenticating : ConnState() { override fun toString() = "Authenticating" }
    object WaitingForScreen : ConnState() { override fun toString() = "WaitingForScreen" }
    data class Streaming(val sinceNs: Long) : ConnState()
    data class RetryWait(val reason: String, val retryInMs: Long, val attempt: Int) : ConnState()
    data class Failed(val reason: String) : ConnState()
}

interface ClientListener {
    fun onState(state: ConnState) {}
    fun onHello(hello: Hello) {}
    fun onDeviceInfo(info: DeviceInfo) {}
    /** A new screen configuration. [decoder] owns the framebuffer for this generation. */
    fun onServerInit(init: ServerInit, decoder: ScreenDecoder, generation: Int) {}
    /** Called on the network thread after the rectangles were applied; the ACK is sent after return. */
    fun onFrame(decoder: ScreenDecoder, header: FrameHeader, dirty: List<DirtyRect>, arrivalNs: Long, generation: Int) {}
    fun onAudioFormat(format: AudioFormat, epoch: Int) {}
    /** [pcm] is reused after return: copy what you keep. */
    fun onAudio(pcm: ShortArray, frames: Int, format: AudioFormat, firstIndex: Long, arrivalNs: Long, epoch: Int) {}
    fun onAudioError(reason: String) {}
    fun onRtt(rttNs: Long) {}
    fun onBye(reason: String) {}
    fun onLog(message: String) {}
    /** Diagnostics: every message envelope as it arrives (no payload for auth-related messages). */
    fun onRawMessage(type: Int, length: Int, arrivalNs: Long) {}
}

class ClientStats {
    val bytes = AtomicLong()
    val messages = AtomicLong()
    val frames = AtomicLong()
    val audioPackets = AtomicLong()
    val audioFrames = AtomicLong()
    val audioGapFrames = AtomicLong()
    val audioGaps = AtomicLong()
    val audioOverlapFrames = AtomicLong()
    val audioBadPackets = AtomicLong()
    val reconnects = AtomicLong()
    @Volatile var lastRttNs = 0L
    @Volatile var minRttNs = Long.MAX_VALUE
    @Volatile var lastAudioPacketFrames = 0
}

/**
 * Remote Screen client: one TCP connection, one reader thread (this class' worker) and one writer thread.
 * Reconnects with exponential backoff (2 s → 30 s, ±25 % jitter) unless the failure is terminal
 * (wrong password, wrong service, unsupported protocol version).
 */
class RemoteScreenClient(
    private val config: ClientConfig,
    private val listener: ClientListener,
    private val jpeg: JpegDecoder?,
    private val clock: () -> Long = System::nanoTime,
) {
    val stats = ClientStats()

    @Volatile private var stopped = false
    @Volatile private var socket: Socket? = null
    @Volatile private var outQueue: ArrayBlockingQueue<ByteArray>? = null
    @Volatile private var currentInit: ServerInit? = null
    @Volatile var audioEnabled: Boolean = config.audioWanted
        private set
    private var worker: Thread? = null
    private var generation = 0
    private var audioEpoch = 0
    private var expectedNextIndex = Long.MIN_VALUE

    fun start() {
        check(worker == null) { "already started" }
        worker = Thread({ runLoop() }, "rscr-reader").apply { isDaemon = true; priority = Thread.MAX_PRIORITY - 1; start() }
    }

    fun stop() {
        stopped = true
        outQueue?.offer(ClientMessages.bye("viewer closed"))
        try { Thread.sleep(30) } catch (_: InterruptedException) {}
        closeSocket()
        worker?.interrupt()
    }

    fun join(timeoutMs: Long) { worker?.join(timeoutMs) }

    fun requestFullRefresh() { enqueue(ClientMessages.fullRefresh()) }

    fun setFpsLimit(fps: Int) { enqueue(ClientMessages.setOptions(fps, config.screenCodecMask)) }

    fun setAudioEnabled(enabled: Boolean) {
        audioEnabled = enabled
        if (currentInit?.audioAvailable == true) enqueue(ClientMessages.audioControl(enabled, config.audioCodecMask))
    }

    /** Remote control (touch/mouse). Ignored unless allowed in config AND advertised by the MPC. */
    fun sendPointer(phase: Int, x: Int, y: Int) {
        if (!config.allowControl) return
        val init = currentInit ?: return
        val caps = init.inputCapabilities
        val events = when {
            caps and ProtocolConstants.INPUT_TOUCH != 0 -> listOf(intArrayOf(phase.coerceIn(0, 2), 0, x, y))
            caps and ProtocolConstants.INPUT_MOUSE != 0 -> when (phase) {
                0 -> listOf(intArrayOf(3, 0, x, y), intArrayOf(4, 0, x, y))
                1 -> listOf(intArrayOf(3, 0, x, y))
                else -> listOf(intArrayOf(3, 0, x, y), intArrayOf(5, 0, x, y))
            }
            else -> return
        }
        val w = LeWriter(1 + 8 * events.size).u8(events.size)
        for (e in events) w.u8(e[0]).u8(e[1]).u16(e[2]).u16(e[3]).u16(0)
        enqueue(envelope(MsgType.INPUT, w.toByteArray()))
    }

    fun releaseAllInput() {
        if (!config.allowControl || currentInit == null) return
        enqueue(envelope(MsgType.INPUT, LeWriter(9).u8(1).u8(7).u8(0).u16(0).u16(0).u16(0).toByteArray()))
    }

    private fun enqueue(msg: ByteArray) {
        val q = outQueue ?: return
        if (!q.offer(msg)) {
            listener.onLog("Coda di invio piena: connessione troppo lenta, riconnessione")
            closeSocket()
        }
    }

    private fun closeSocket() {
        try { socket?.close() } catch (_: IOException) {}
    }

    private fun publish(s: ConnState) = listener.onState(s)

    private fun runLoop() {
        var attempt = 0
        var backoffMs = 2_000L
        while (!stopped) {
            attempt++
            publish(ConnState.Connecting(attempt))
            val started = clock()
            val outcome = try {
                session()
                null
            } catch (e: ProtocolException) {
                e
            } catch (e: Exception) {
                ProtocolException(describe(e))
            } finally {
                outQueue = null
                closeSocket()
                currentInit = null
            }
            if (stopped) break
            val reason = outcome?.message ?: "Connessione chiusa dalla MPC"
            if (outcome?.terminal == true || !config.autoReconnect) {
                publish(ConnState.Failed(reason))
                break
            }
            val stableMs = (clock() - started) / 1_000_000
            if (stableMs >= 30_000) backoffMs = 2_000L
            val jitter = 1.0 + (Random.nextDouble() - 0.5) * 0.5
            val wait = (backoffMs * jitter).toLong()
            publish(ConnState.RetryWait(reason, wait, attempt))
            stats.reconnects.incrementAndGet()
            sleepInterruptibly(wait)
            backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
        }
        if (stopped) publish(ConnState.Idle)
    }

    private fun sleepInterruptibly(ms: Long) {
        val end = clock() + ms * 1_000_000
        while (!stopped && clock() < end) {
            try { Thread.sleep(50) } catch (_: InterruptedException) { if (stopped) return }
        }
    }

    private fun describe(e: Exception): String = when (e) {
        is UnknownHostException -> "Indirizzo non risolto: ${config.host}"
        is NoRouteToHostException -> "Nessun percorso verso ${config.host} (rete diversa o Wi-Fi isolato?)"
        is ConnectException -> "Connessione rifiutata: Remote Screen è attivo sulla MPC? Porta ${config.port}"
        is SocketTimeoutException -> "Timeout: la MPC non risponde"
        is SocketException -> if (stopped) "Disconnesso" else "Connessione interrotta: ${e.message}"
        else -> "${e.javaClass.simpleName}: ${e.message}"
    }

    // ---- one connection ---------------------------------------------------------------------------

    private var buf = ByteArray(256 * 1024)
    private val header = ByteArray(ProtocolConstants.ENVELOPE_SIZE)

    private fun session() {
        val s = config.socketFactory?.invoke() ?: Socket()
        socket = s
        if (stopped) return
        s.tcpNoDelay = true
        s.receiveBufferSize = 1 shl 20
        s.connect(InetSocketAddress(config.host, config.port), config.connectTimeoutMs)
        s.soTimeout = 250
        val input = s.getInputStream()
        val output = s.getOutputStream()
        publish(ConnState.Authenticating)

        // --- Hello
        val deadline = { clock() + config.handshakeTimeoutMs * 1_000_000L }
        var len = expect(input, MsgType.HELLO, deadline())
        val hello = Hello.parse(buf, len)
        listener.onHello(hello)
        if (hello.version != ProtocolConstants.PROTOCOL_VERSION) {
            throw ProtocolException("Versione protocollo ${hello.version} non supportata (attesa 2): aggiorna l'app", terminal = true)
        }

        // --- Auth
        val key = RemoteScreenAuth.deriveKey(config.password)
        try {
            val clientNonce = RemoteScreenAuth.newNonce()
            val proof = RemoteScreenAuth.clientProof(key, hello.serverNonce, clientNonce)
            output.write(ClientMessages.auth(clientNonce, proof, config.screenCodecMask))
            output.flush()
            len = expect(input, MsgType.AUTH_RESULT, deadline())
            if (len < 1) throw ProtocolException("AuthResult vuoto", terminal = true)
            if (buf[0].toInt() == 0) {
                val why = runCatching { LeReader(buf, 1, len).shortString() }.getOrDefault("")
                throw ProtocolException("Password Remote Screen rifiutata" + if (why.isNotBlank()) " ($why)" else "", terminal = true)
            }
            if (len < 33) throw ProtocolException("AuthResult senza prova del server", terminal = true)
            if (hello.requiresServerProof) {
                val expected = RemoteScreenAuth.serverProof(key, hello.serverNonce, clientNonce)
                if (!RemoteScreenAuth.constantTimeEquals(buf.copyOfRange(1, 33), expected)) {
                    throw ProtocolException("La MPC non ha dimostrato di conoscere la password: connessione interrotta", terminal = true)
                }
            }
        } finally {
            key.fill(0)
        }

        // --- writer
        val q = ArrayBlockingQueue<ByteArray>(512)
        outQueue = q
        val writer = Thread({ writeLoop(output, q) }, "rscr-writer").apply { isDaemon = true; start() }
        try {
            publish(ConnState.WaitingForScreen)
            var lastMessageNs = clock()
            var streaming = false
            val handshakeEnd = deadline()
            val dirty = ArrayList<DirtyRect>(32)
            var decoder: ScreenDecoder? = null
            var audioDecoder: AudioDecoder? = null
            var pcm = ShortArray(8192 * 2)
            while (!stopped) {
                val type = readEnvelope(input, if (streaming) Long.MAX_VALUE else handshakeEnd, lastMessageNs) ?: continue
                val arrival = clock()
                lastMessageNs = arrival
                len = currentLength
                stats.messages.incrementAndGet()
                stats.bytes.addAndGet(len + 5L)
                listener.onRawMessage(type, len, arrival)
                when (type) {
                    MsgType.SERVER_INIT -> {
                        val init = ServerInit.parse(buf, len)
                        currentInit = init
                        generation++
                        decoder = ScreenDecoder(init, jpeg)
                        audioDecoder = null
                        expectedNextIndex = Long.MIN_VALUE
                        listener.onLog("ServerInit: ${init.nativeWidth}x${init.nativeHeight} rot=${init.rotation} ${init.pixelFormat} input=0x${init.inputCapabilities.toString(16)} audio=${init.audioAvailable} name='${init.screenName}'")
                        listener.onServerInit(init, decoder, generation)
                        q.offer(ClientMessages.setOptions(config.fpsLimit, config.screenCodecMask))
                        if (init.audioAvailable && audioEnabled) q.offer(ClientMessages.audioControl(true, config.audioCodecMask))
                        if (!streaming) {
                            streaming = true
                            publish(ConnState.Streaming(arrival))
                        }
                    }
                    MsgType.FRAME_UPDATE -> {
                        val d = decoder ?: throw ProtocolException("FrameUpdate prima di ServerInit")
                        dirty.clear()
                        val h = d.apply(buf, len, dirty)
                        stats.frames.incrementAndGet()
                        listener.onFrame(d, h, dirty, arrival, generation)
                        q.offer(ClientMessages.ack(h.frameId))
                    }
                    MsgType.PING -> if (len == 8) q.offer(ClientMessages.pong(buf, len))
                    MsgType.PONG -> if (len == 8) {
                        val token = LeReader(buf, 0, 8).u64()
                        val rtt = arrival - token
                        if (rtt in 0..10_000_000_000L) {
                            stats.lastRttNs = rtt
                            if (rtt < stats.minRttNs) stats.minRttNs = rtt
                            listener.onRtt(rtt)
                        }
                    }
                    MsgType.BYE -> {
                        val why = runCatching { LeReader(buf, 0, len).shortString() }.getOrDefault("")
                        listener.onBye(why)
                        throw ProtocolException("La MPC ha chiuso la sessione" + if (why.isNotBlank()) ": $why" else "")
                    }
                    MsgType.DEVICE_INFO -> runCatching { DeviceInfo.parse(buf, len) }.onSuccess { listener.onDeviceInfo(it) }
                    MsgType.AUDIO_FORMAT -> {
                        val f = runCatching { AudioFormat.parse(buf, len) }.getOrElse {
                            listener.onAudioError(it.message ?: "AudioFormat non valido"); null
                        }
                        if (f != null) {
                            audioDecoder = AudioDecoder(f)
                            audioEpoch++
                            expectedNextIndex = Long.MIN_VALUE
                            if (pcm.size < 8192 * f.channels) pcm = ShortArray(8192 * f.channels)
                            listener.onLog("AudioFormat: ${f.sampleRate} Hz, ${f.channels} canali, ${f.codecName}")
                            listener.onAudioFormat(f, audioEpoch)
                        }
                    }
                    MsgType.AUDIO_PACKET -> {
                        val ad = audioDecoder
                        if (ad != null && audioEnabled && len >= 10) {
                            val r = LeReader(buf, 0, len)
                            val first = r.u64()
                            val frames = r.u16()
                            val n = ad.decode(buf, 10, len - 10, frames, pcm)
                            if (n < 0) {
                                stats.audioBadPackets.incrementAndGet()
                            } else {
                                stats.audioPackets.incrementAndGet()
                                stats.audioFrames.addAndGet(n.toLong())
                                stats.lastAudioPacketFrames = n
                                if (expectedNextIndex != Long.MIN_VALUE) {
                                    val gap = first - expectedNextIndex
                                    if (gap > 0) { stats.audioGaps.incrementAndGet(); stats.audioGapFrames.addAndGet(gap) }
                                    else if (gap < 0) stats.audioOverlapFrames.addAndGet(-gap)
                                }
                                expectedNextIndex = maxOf(expectedNextIndex, first + n)
                                listener.onAudio(pcm, n, ad.format, first, arrival, audioEpoch)
                            }
                        }
                    }
                    else -> Unit // ACK/Input/etc. are client→server; ignore anything else
                }
            }
        } finally {
            outQueue = null
            writer.interrupt()
        }
    }

    private fun writeLoop(out: OutputStream, q: ArrayBlockingQueue<ByteArray>) {
        var nextPing = clock()
        try {
            while (!stopped) {
                val now = clock()
                if (now >= nextPing) {
                    out.write(ClientMessages.ping(now))
                    out.flush()
                    nextPing = now + config.pingIntervalMs * 1_000_000L
                }
                val msg = q.poll(100, TimeUnit.MILLISECONDS) ?: continue
                out.write(msg)
                var more = q.poll()
                while (more != null) { out.write(more); more = q.poll() }
                out.flush()
            }
            // drain a final Bye if present
            q.poll()?.let { out.write(it); out.flush() }
        } catch (_: InterruptedException) {
        } catch (_: IOException) {
            closeSocket()
        }
    }

    private var currentLength = 0

    private fun expect(input: InputStream, type: Int, deadlineNs: Long): Int {
        while (true) {
            val t = readEnvelope(input, deadlineNs, clock()) ?: continue
            if (t == MsgType.BYE) {
                val why = runCatching { LeReader(buf, 0, currentLength).shortString() }.getOrDefault("")
                throw ProtocolException("La MPC ha rifiutato la connessione" + if (why.isNotBlank()) ": $why" else "", terminal = why.contains("password", true))
            }
            if (t != type) throw ProtocolException("Messaggio inatteso ${MsgType.name(t)} (atteso ${MsgType.name(type)})")
            return currentLength
        }
    }

    /**
     * Reads one complete message into [buf]; returns its type, or null when nothing arrived in this
     * poll interval. Enforces handshake deadline and the no-message timeout.
     */
    private fun readEnvelope(input: InputStream, deadlineNs: Long, lastMessageNs: Long): Int? {
        if (!readFully(input, header, 0, 5, deadlineNs, lastMessageNs, allowIdleReturn = true)) return null
        val type = header[0].toInt() and 0xff
        val len = ((header[1].toLong() and 0xff) or ((header[2].toLong() and 0xff) shl 8) or
            ((header[3].toLong() and 0xff) shl 16) or ((header[4].toLong() and 0xff) shl 24))
        val max = if (type == MsgType.FRAME_UPDATE) ProtocolConstants.MAX_FRAME_PAYLOAD else ProtocolConstants.MAX_OTHER_PAYLOAD
        if (type !in 1..16 || len > max) {
            throw ProtocolException("Messaggio non valido dal servizio (tipo $type, $len byte): flusso desincronizzato")
        }
        val n = len.toInt()
        // Grow in proportion to what actually arrives, never blindly to an advertised length.
        var got = 0
        while (got < n) {
            val chunkEnd = minOf(n, got + (1 shl 20))
            if (buf.size < chunkEnd) buf = buf.copyOf(maxOf(chunkEnd, minOf(n, buf.size * 2)))
            readFully(input, buf, got, chunkEnd - got, deadlineNs, clock(), allowIdleReturn = false)
            got = chunkEnd
        }
        currentLength = n
        return type
    }

    /** Reads exactly [n] bytes. With [allowIdleReturn], returns false if no byte arrived in a poll interval. */
    private fun readFully(input: InputStream, dst: ByteArray, off: Int, n: Int, deadlineNs: Long, lastMessageNs: Long, allowIdleReturn: Boolean): Boolean {
        var got = 0
        while (got < n) {
            if (stopped) throw SocketException("stopped")
            val r = try {
                input.read(dst, off + got, n - got)
            } catch (e: SocketTimeoutException) {
                val now = clock()
                if (now > deadlineNs) throw ProtocolException("Timeout durante l'handshake con la MPC")
                if ((now - lastMessageNs) / 1_000_000 > config.idleTimeoutMs) throw ProtocolException("Nessun dato dalla MPC da ${config.idleTimeoutMs / 1000} s")
                if (got == 0 && allowIdleReturn) return false
                continue
            }
            if (r < 0) throw ProtocolException("La MPC ha chiuso la connessione")
            got += r
        }
        return true
    }
}
