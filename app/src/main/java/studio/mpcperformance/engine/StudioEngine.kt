package studio.mpcperformance.engine

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.net.Uri
import android.os.SystemClock
import android.view.Surface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import studio.mpcperformance.BuildConfig
import studio.mpcperformance.audio.MicCapture
import studio.mpcperformance.audio.MonitorPlayer
import studio.mpcperformance.camera.CameraController
import studio.mpcperformance.collab.BaseTrack
import studio.mpcperformance.collab.BaseTrackLoader
import studio.mpcperformance.collab.CollabPlayer
import studio.mpcperformance.camera.CameraInfo
import studio.mpcperformance.camera.CameraRequest
import studio.mpcperformance.core.audio.MeterSnapshot
import studio.mpcperformance.core.layout.Composition
import studio.mpcperformance.core.layout.OutputAspect
import studio.mpcperformance.core.layout.Source
import studio.mpcperformance.core.protocol.AudioFormat
import studio.mpcperformance.core.protocol.ClientConfig
import studio.mpcperformance.core.protocol.ConnState
import studio.mpcperformance.core.protocol.ProtocolConstants
import studio.mpcperformance.core.screen.BytePool
import studio.mpcperformance.core.screen.ScreenDeltaQueue
import studio.mpcperformance.core.sync.AudioClockMapper
import studio.mpcperformance.core.sync.CalibrationResult
import studio.mpcperformance.core.sync.OnsetDetector
import studio.mpcperformance.core.sync.PadCalibrator
import studio.mpcperformance.core.sync.SyncParams
import studio.mpcperformance.gl.StudioRenderer
import studio.mpcperformance.net.AudioConsumer
import studio.mpcperformance.net.LanScanner
import studio.mpcperformance.net.MpcConnection
import studio.mpcperformance.net.StreamInfo
import studio.mpcperformance.record.AacDelayProbe
import studio.mpcperformance.record.CodecCaps
import studio.mpcperformance.record.MicMode
import studio.mpcperformance.record.Outputs
import studio.mpcperformance.record.Recovery
import studio.mpcperformance.record.RecordingConfig
import studio.mpcperformance.record.RecordingResult
import studio.mpcperformance.record.RecordingSession
import studio.mpcperformance.util.Resolution
import studio.mpcperformance.util.SettingsStore
import studio.mpcperformance.util.StudioSettings
import kotlin.math.max
import kotlin.math.roundToInt

enum class ConnPhase { IDLE, CONNECTING, STREAMING, RETRYING, FAILED }

data class ConnUi(
    val phase: ConnPhase = ConnPhase.IDLE,
    val text: String = "Non connesso",
    val host: String = "",
    val model: String? = null,
    val firmware: String? = null,
    val screen: String? = null,
    val audio: String? = null,
    val audioAvailable: Boolean = false,
    val controlAvailable: Boolean = false,
    val rttMs: Float? = null,
    val screenFps: Float = 0f,
    val mbps: Float = 0f,
    val audioGaps: Long = 0,
    val audioBad: Long = 0,
    val reconnects: Long = 0,
    val audioActive: Boolean = false,
    val driftPpm: Double? = null,
    val jitterMs: Float? = null,
)

data class RecUi(
    val recording: Boolean = false,
    val finishing: Boolean = false,
    val elapsedMs: Long = 0,
    val bytes: Long = 0,
    val freeBytes: Long = 0,
    val videoFrames: Long = 0,
    val audioGaps: Long = 0,
    val error: String? = null,
    val last: RecordingResult? = null,
)

data class CamUi(val open: Boolean = false, val desc: String = "", val fps: Float = 0f, val drops: Long = 0, val latencyMs: Float = 0f, val error: String? = null, val zoomMax: Float = 1f)

data class SyncUi(
    val audioLatencyMs: Float = 0f, val audioCalibrated: Boolean = false,
    val screenLatencyMs: Float = 0f, val screenCalibrated: Boolean = false,
    val audioTrimMs: Float = 0f, val screenTrimMs: Float = 0f,
    val ringDepth: Int = 0, val ringCapacity: Int = 0, val forcedEarly: Long = 0,
)

data class CalibUi(val running: Boolean, val remainingS: Int, val micHits: Int, val mpcHits: Int, val screenUpdates: Int, val result: CalibrationResult? = null, val error: String? = null)

data class ScanUi(val scanning: Boolean = false, val found: List<String> = emptyList(), val networks: List<String> = emptyList())

data class CollabUi(
    val loadingProgress: Float? = null,
    val name: String? = null,
    val durationMs: Long = 0,
    val notes: List<String> = emptyList(),
    /** The collaboration is playing (practice or recording, including the countdown). */
    val playing: Boolean = false,
    val practice: Boolean = false,
    val positionMs: Long? = null,
    val aspect: Float = 9f / 16f,
    val error: String? = null,
    /** Estimated delay with which the MPC is heard in the phone headphones (ms). */
    val mpcEarMs: Float? = null,
) { val loaded: Boolean get() = name != null && loadingProgress == null }

data class UiState(
    val collab: CollabUi = CollabUi(),
    val conn: ConnUi = ConnUi(),
    val rec: RecUi = RecUi(),
    val cam: CamUi = CamUi(),
    val sync: SyncUi = SyncUi(),
    val scan: ScanUi = ScanUi(),
    val calib: CalibUi? = null,
    val thermal: Int = 0,
    val message: String? = null,
    val outputLabel: String = "",
)

/**
 * Application-wide engine: owns the connection, camera, GL renderer, monitor, microphone and recording,
 * and exposes UI state. Lives as long as the process (the UI attaches/detaches its preview surface).
 */
class StudioEngine(private val ctx: Context) : AudioConsumer {
    private val store = SettingsStore(ctx)
    private val _settings = MutableStateFlow(store.load())
    val settings: StateFlow<StudioSettings> = _settings.asStateFlow()
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()
    private val _meter = MutableStateFlow<MeterSnapshot?>(null)
    val meter: StateFlow<MeterSnapshot?> = _meter.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val pool = BytePool()
    private val deltas = ScreenDeltaQueue(pool)
    @Volatile private var connection: MpcConnection? = null
    @Volatile private var recording: RecordingSession? = null
    @Volatile private var monitor: MonitorPlayer? = null
    @Volatile private var calibration: CalibrationRun? = null
    @Volatile private var mic: MicCapture? = null
    private var camInfo: CameraInfo? = null
    private val camera = CameraController(ctx) { msg -> _ui.update { it.copy(cam = it.cam.copy(error = msg, open = false)) } }
    @Volatile private var cameraSurface: Surface? = null
    @Volatile private var uiVisible = false
    @Volatile private var password: String = store.loadPassword()
    private var scanJob: Job? = null

    val renderer: StudioRenderer by lazy {
        StudioRenderer(
            deltas = deltas,
            currentDecoder = { connection?.decoder },
            composition = { _settings.value.composition },
            screenLatencyNs = { recording?.config?.sync?.effectiveScreenLatencyNs ?: currentSync().effectiveScreenLatencyNs },
            onCameraSurface = { s -> cameraSurface = s; scope.launch { reopenCamera() } },
        ).also { r ->
            r.setOutputSize(outputSize().first, outputSize().second)
        }
    }

    init {
        scope.launch(Dispatchers.IO) {
            val rec = runCatching { Recovery.run(ctx) }.getOrDefault(emptyList())
            if (rec.isNotEmpty()) message("Recuperate ${rec.size} registrazioni interrotte: " + rec.joinToString("; ") { "${it.name} (${it.details})" })
        }
        val pm = ctx.getSystemService(PowerManager::class.java)
        pm.addThermalStatusListener(ctx.mainExecutor) { status ->
            _ui.update { it.copy(thermal = status) }
            if (status >= PowerManager.THERMAL_STATUS_SEVERE && !_settings.value.lowPower) {
                updateSettings { it.copy(lowPower = true) }
                message("Temperatura elevata: attivata la modalità a basso consumo (schermo MPC a frequenza ridotta)")
            }
        }
        scope.launch { statsLoop() }
        scope.launch { meterLoop() }
        _ui.update { it.copy(outputLabel = outputLabel()) }
    }

    // ---- settings --------------------------------------------------------------------------------

    fun updateSettings(f: (StudioSettings) -> StudioSettings) {
        val old = _settings.value
        val s = f(old)
        _settings.value = s
        store.save(s)
        if (s.composition.aspect != old.composition.aspect || s.resolution != old.resolution) {
            renderer.setOutputSize(outputSize().first, outputSize().second)
            _ui.update { it.copy(outputLabel = outputLabel()) }
        }
        if (s.frontCamera != old.frontCamera || s.fps != old.fps || s.resolution != old.resolution || s.composition.aspect != old.composition.aspect || s.lowPower != old.lowPower) {
            scope.launch { reopenCamera() }
        } else if (s.zoom != old.zoom || s.lockExposure != old.lockExposure || s.stabilization != old.stabilization) {
            camera.update(cameraRequest(s))
        }
        if (s.mirrorCamera != old.mirrorCamera) renderer.setMirror(s.mirrorCamera)
        if (s.rotationFix != old.rotationFix) renderer.setRotationFix(s.rotationFix)
        if (s.composition.usesCamera != old.composition.usesCamera) scope.launch { reopenCamera() }
        if (s.lowPower != old.lowPower) connection?.setFps(if (s.lowPower) 10 else 0)
        if (s.monitor != old.monitor || s.collabMonitorMpc != old.collabMonitorMpc) updateMonitor()
        monitor?.volume = monitorVolume(s)
        if (s.shareAudio != old.shareAudio) connection?.setAudioEnabled(s.shareAudio || s.monitor)
    }

    fun setComposition(c: Composition) = updateSettings { it.copy(composition = normalize(c)) }

    /** During a gesture: update what is drawn without persisting every intermediate step. */
    fun setCompositionLive(c: Composition) { _settings.value = _settings.value.copy(composition = normalize(c)) }

    private fun normalize(c: Composition) = c.copy(
        mpcPip = c.mpcPip.copy(cx = c.mpcPip.cx.coerceIn(0f, 1f), cy = c.mpcPip.cy.coerceIn(0f, 1f)),
        cameraPip = c.cameraPip.copy(cx = c.cameraPip.cx.coerceIn(0f, 1f), cy = c.cameraPip.cy.coerceIn(0f, 1f)),
    )

    /** Upright sizes of (camera, MPC screen) as drawn, for hit-testing gestures. */
    fun sourceSizes(): Pair<Pair<Int, Int>, Pair<Int, Int>> {
        val cam = if (_ui.value.cam.open) renderer.uprightCameraSize() else (0 to 0)
        val mpc = connection?.info?.init?.let { it.uprightWidth to it.uprightHeight } ?: (0 to 0)
        return cam to mpc
    }

    fun outputSize(s: StudioSettings = _settings.value): Pair<Int, Int> {
        val short = if (s.resolution == Resolution.UHD && CodecCaps.supports(3840, 2160, s.fps)) 2160 else 1080
        val long = short * 16 / 9
        return when (s.composition.aspect) {
            OutputAspect.PORTRAIT_9_16 -> short to long
            OutputAspect.LANDSCAPE_16_9 -> long to short
            OutputAspect.SQUARE_1_1 -> short to short
        }
    }

    private fun outputLabel(): String {
        val (w, h) = outputSize()
        val s = _settings.value
        val fps = if (CodecCaps.supports(w, h, s.fps)) s.fps else 30
        return "${w}×$h · $fps fps"
    }

    private fun effectiveFps(): Int {
        val s = _settings.value
        val (w, h) = outputSize()
        val wanted = if (s.lowPower) 30 else s.fps
        return if (CodecCaps.supports(w, h, wanted)) wanted else 30
    }

    // ---- connection ------------------------------------------------------------------------------

    fun connect(host: String, port: Int, pw: String) {
        disconnect()
        password = pw
        updateSettings { it.copy(host = host.trim(), port = port) }
        if (_settings.value.rememberPassword) store.savePassword(pw) else store.savePassword(null)
        val s = _settings.value
        val cfg = ClientConfig(
            host = host.trim(), port = port, password = pw,
            audioWanted = s.shareAudio || s.monitor,
            audioCodecMask = if (s.allowCompressedAudio) ProtocolConstants.AUDIO_CODEC_PCM16 or ProtocolConstants.AUDIO_CODEC_ADPCM or ProtocolConstants.AUDIO_CODEC_RICE else ProtocolConstants.AUDIO_CODEC_PCM16,
            screenCodecMask = if (s.losslessScreen) ProtocolConstants.SCREEN_MASK_LOSSLESS else ProtocolConstants.SCREEN_MASK_DEFAULT,
            fpsLimit = if (s.lowPower) 10 else 0,
            autoReconnect = s.autoReconnect,
            allowControl = s.allowRemoteControl,
            socketFactory = studio.mpcperformance.net.NetworkBinder.socketFactory(ctx, host.trim()),
        )
        val c = MpcConnection(cfg, deltas, pool, this,
            onInfo = { info -> onStreamInfo(info) },
            onLog = { },
            onScreenChange = { ns -> calibration?.calibrator?.addScreenUpdate(ns) })
        connection = c
        _ui.update { it.copy(conn = ConnUi(phase = ConnPhase.CONNECTING, text = "Connessione a ${host.trim()}…", host = host.trim())) }
        c.start()
    }

    fun savedPassword(): String = password

    fun disconnect() {
        val c = connection ?: return
        connection = null
        scope.launch(Dispatchers.IO) { c.stop() }
        monitor?.stop(); monitor = null
        _ui.update { it.copy(conn = ConnUi()) }
    }

    private fun onStreamInfo(info: StreamInfo) {
        val st = info.state
        val (phase, text) = when (st) {
            is ConnState.Idle -> ConnPhase.IDLE to "Non connesso"
            is ConnState.Connecting -> ConnPhase.CONNECTING to if (st.attempt > 1) "Riconnessione (tentativo ${st.attempt})…" else "Connessione…"
            is ConnState.Authenticating -> ConnPhase.CONNECTING to "Autenticazione…"
            is ConnState.WaitingForScreen -> ConnPhase.CONNECTING to "Attesa dello schermo…"
            is ConnState.Streaming -> ConnPhase.STREAMING to "Connesso"
            is ConnState.RetryWait -> ConnPhase.RETRYING to "${st.reason} — nuovo tentativo tra ${(st.retryInMs / 1000.0).roundToInt()} s"
            is ConnState.Failed -> ConnPhase.FAILED to st.reason
        }
        val init = info.init
        _ui.update {
            it.copy(conn = it.conn.copy(
                phase = phase, text = text,
                model = info.device?.model ?: init?.screenName?.takeIf { n -> n.isNotBlank() },
                firmware = info.device?.firmware,
                screen = init?.let { i -> "${i.uprightWidth}×${i.uprightHeight}" },
                audio = info.audio?.let { a -> "${a.sampleRate} Hz · ${if (a.channels == 2) "stereo" else "${a.channels} canali"} · ${a.codecName}" },
                audioAvailable = init?.audioAvailable == true,
                controlAvailable = (init?.inputCapabilities ?: 0) and 3 != 0,
            ))
        }
        if (st is ConnState.Streaming) updateMonitor()
    }

    fun scanLan() {
        scanJob?.cancel()
        val nets = LanScanner.localNetworks()
        _ui.update { it.copy(scan = ScanUi(true, emptyList(), nets.map { n -> "${n.kind}: ${n.address}" })) }
        scanJob = scope.launch(Dispatchers.IO) {
            val found = LanScanner.scan(_settings.value.port, { r -> _ui.update { u -> u.copy(scan = u.scan.copy(found = (u.scan.found + r.host).distinct())) } }, { !isActive })
            _ui.update { it.copy(scan = it.scan.copy(scanning = false, found = found.map { f -> f.host }.distinct())) }
            if (found.isEmpty()) message(if (nets.isEmpty()) "Nessuna rete locale attiva (Wi-Fi o hotspot)" else "Nessuna MPC trovata. Remote Screen è attivo? Prova a inserire l'indirizzo IP mostrato sulla MPC.")
        }
    }

    // ---- audio ------------------------------------------------------------------------------------

    override fun onAudioFormat(format: AudioFormat, epoch: Int) { updateMonitor(format) }

    override fun onMpcAudio(pcm: ShortArray, frames: Int, format: AudioFormat, firstIndex: Long, arrivalNs: Long, epoch: Int, mapper: AudioClockMapper) {
        monitor?.buffer?.write(pcm, frames, firstIndex)
        recording?.onMpcAudio(pcm, frames, format, firstIndex, epoch, mapper)
        calibration?.onMpc(pcm, frames, firstIndex, mapper)
    }

    /** True while the collaboration is heard (practice, countdown, recording). */
    @Volatile private var collabListening = false

    private fun monitorWanted(s: StudioSettings) = s.monitor || (collabListening && s.collabMonitorMpc)
    private fun monitorVolume(s: StudioSettings) = if (collabListening && s.collabMonitorMpc) s.collabMpcVolume else s.monitorVolume

    /** Starts/stops/adapts the live MPC monitor on the phone (recording is never affected). */
    @Synchronized
    private fun updateMonitor(fmt: AudioFormat? = connection?.info?.audio) {
        val s = _settings.value
        if (!monitorWanted(s) || fmt == null) { monitor?.stop(); monitor = null; return }
        val m = monitor
        if (m != null && m.sampleRate == fmt.sampleRate && m.channels == fmt.channels) { m.volume = monitorVolume(s); return }
        m?.stop()
        monitor = MonitorPlayer(fmt.sampleRate, fmt.channels).also { it.volume = monitorVolume(s); it.start() }
        connection?.setAudioEnabled(true)
    }

    private fun setCollabListening(on: Boolean) {
        if (collabListening == on) return
        collabListening = on
        updateMonitor()
    }

    // ---- sync -------------------------------------------------------------------------------------

    /** Latencies: calibrated values if present, otherwise estimated from the stream itself. */
    fun currentSync(): SyncParams {
        val s = _settings.value
        val c = connection
        val rttMin = c?.stats?.minRttNs?.takeIf { it != Long.MAX_VALUE } ?: 10_000_000L
        val rate = c?.info?.audio?.sampleRate ?: 48000
        val packetNs = (c?.stats?.lastAudioPacketFrames ?: 240).toLong() * 1_000_000_000L / rate
        val estAudio = packetNs + rttMin / 2 + 10_000_000L
        val estScreen = rttMin / 2 + 30_000_000L
        return SyncParams(
            audioLatencyNs = s.audioLatencyMs?.let { (it * 1e6).toLong() } ?: estAudio,
            screenLatencyNs = s.screenLatencyMs?.let { (it * 1e6).toLong() } ?: estScreen,
            audioTrimNs = (s.audioTrimMs * 1e6).toLong(),
            screenTrimNs = (s.screenTrimMs * 1e6).toLong(),
        )
    }

    fun startCalibration() {
        val c = connection
        if (c?.info?.audio == null) { message("Per calibrare serve l'audio della MPC: attiva Share Audio sulla MPC e connettiti"); return }
        if (calibration != null) return
        val fmt = c.info.audio!!
        val run = CalibrationRun(fmt.sampleRate, fmt.channels)
        calibration = run
        val m = MicCapture(48000) { pcm, frames, firstNs -> run.onMic(pcm, frames, firstNs) }
        run.mic = m
        m.start(unprocessed = true)
        scope.launch {
            val dur = 12
            for (i in dur downTo 1) {
                val (mi, mp, sc) = run.calibrator.counts()
                _ui.update { it.copy(calib = CalibUi(true, i, mi, mp, sc, error = m.error)) }
                delay(1000)
            }
            m.stop()
            calibration = null
            val res = run.calibrator.compute(currentSync().audioLatencyNs)
            val (mi, mp, sc) = run.calibrator.counts()
            _ui.update { it.copy(calib = CalibUi(false, 0, mi, mp, sc, res, m.error)) }
        }
    }

    fun applyCalibration(r: CalibrationResult) {
        updateSettings { s ->
            s.copy(
                audioLatencyMs = r.audioLatencyNs?.let { it / 1e6f } ?: s.audioLatencyMs,
                screenLatencyMs = r.screenLatencyNs?.let { it / 1e6f } ?: s.screenLatencyMs,
            )
        }
        dismissCalibration()
        message("Calibrazione applicata")
    }

    fun dismissCalibration() = _ui.update { it.copy(calib = null) }

    fun resetCalibration() = updateSettings { it.copy(audioLatencyMs = null, screenLatencyMs = null) }

    // ---- camera -----------------------------------------------------------------------------------

    fun onUiVisible(visible: Boolean) {
        uiVisible = visible
        scope.launch { reopenCamera() }
    }

    fun setDisplayRotation(quarter: Int) { renderer.setDisplayRotation(quarter) }

    fun setPreviewSurface(surface: Surface?, w: Int, h: Int) = renderer.setPreviewSurface(surface, w, h)

    private fun cameraRequest(s: StudioSettings): CameraRequest {
        val uhd = outputSize(s).let { max(it.first, it.second) } >= 3840
        val aspect = if (s.composition.aspect == OutputAspect.SQUARE_1_1) 4f / 3f else 16f / 9f
        return CameraRequest(s.frontCamera, if (uhd) 3840 else 1920, aspect, effectiveFps(), s.stabilization, s.zoom, s.lockExposure)
    }

    @Synchronized
    private fun reopenCamera() {
        val surface = cameraSurface ?: return
        val s = _settings.value
        val want = (uiVisible || recording != null) && s.composition.usesCamera
        if (!want) {
            camera.close(); renderer.setCameraActive(false)
            _ui.update { it.copy(cam = it.cam.copy(open = false)) }
            return
        }
        if (ctx.checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            _ui.update { it.copy(cam = it.cam.copy(open = false, error = "Permesso fotocamera non concesso")) }
            return
        }
        val req = cameraRequest(s)
        camera.open(req, surface) { info ->
            camInfo = info
            renderer.configureCamera(info.size.width, info.size.height, info.sensorOrientation, info.realtimeTimestamps, s.mirrorCamera, s.rotationFix, info.fps)
            renderer.setCameraActive(true)
            _ui.update { it.copy(cam = CamUi(true, "${if (info.facingFront) "Anteriore" else "Posteriore"} ${info.size.width}×${info.size.height} @ ${info.fps} fps", zoomMax = info.zoomRange?.upper ?: 1f)) }
        }
    }

    fun switchCamera() = updateSettings { it.copy(frontCamera = !it.frontCamera) }

    // ---- recording --------------------------------------------------------------------------------

    @Volatile private var starting = false

    fun toggleRecording() {
        if (starting) return // a second tap while the session is being set up is ignored
        if (recording != null) stopRecording()
        else if (baseTrack != null) startCollabRecording()
        else startRecording()
    }

    val isRecording: Boolean get() = recording != null

    private fun startRecording() {
        starting = true
        _ui.update { it.copy(rec = it.rec.copy(finishing = true)) }
        scope.launch(Dispatchers.IO) {
            try { startRecordingInternal(null, "MPC_", emptyMap()) } finally {
                starting = false
                if (recording == null) _ui.update { it.copy(rec = it.rec.copy(finishing = false)) }
            }
        }
    }

    /** Sets up and starts a session. [originNs] = timeline t = 0 (null: now). Returns true on success. */
    private suspend fun startRecordingInternal(originNs: Long?, prefix: String, extra: Map<String, Any>): Boolean {
            val s = _settings.value
            val c = connection
            if (Outputs.freeBytes() < 600L * 1024 * 1024) { message("Spazio insufficiente (meno di 600 MB liberi)"); return false }
            // Wait briefly for the MPC audio format if audio is expected.
            var fmt = c?.info?.audio
            if (fmt == null && c != null && c.info.init?.audioAvailable == true && (s.shareAudio || s.monitor)) {
                repeat(15) { if (fmt == null) { delay(100); fmt = c.info.audio } }
                if (fmt == null) message("Audio MPC non ancora disponibile: la registrazione parte senza audio MPC")
            }
            if (c != null && c.info.init == null) message("MPC non ancora connessa: questa registrazione non conterrà l'audio della MPC")
            if (fmt != null && c?.audioActive != true) {
                // Format known but no packets: the MPC sends audio only while someone listens.
                c?.setAudioEnabled(true)
            }
            val aacBitrate = if ((fmt?.channels ?: 2) >= 2) 320_000 else 160_000
            val rate = fmt?.sampleRate ?: 48000
            val ch = (fmt?.channels ?: 2).coerceAtMost(2)
            val aacDelay = aacDelayFor(rate, ch, aacBitrate)
            val (w, h) = outputSize()
            val fps = effectiveFps()
            val bitrate = videoBitrate(w, h, fps)
            val mpcUp = connection?.info?.init?.let { it.uprightWidth to it.uprightHeight } ?: (0 to 0)
            val cfg = RecordingConfig(
                outW = w, outH = h, fps = fps, videoBitrate = bitrate,
                separateCamera = s.separateCamera && s.composition.usesCamera, separateScreen = s.separateScreen && mpcUp.first > 0,
                saveMpcWav = s.saveWav, micMode = s.micMode, micGain = s.micGain,
                mpcAudio = fmt,
                aacBitrate = aacBitrate, sync = currentSync(), aacDelaySamples = aacDelay,
                cameraSize = renderer.uprightCameraSize(), screenSize = mpcUp,
            )
            val session = RecordingSession(ctx, cfg, renderer, { result -> onRecordingFinished(result) }, originNs, prefix, extra)
            try {
                session.start()
            } catch (e: Exception) {
                message("Impossibile avviare la registrazione: ${e.message}")
                return false
            }
            recording = session
            if (s.micMode != MicMode.OFF) {
                val m = MicCapture(session.rate) { pcm, frames, firstNs -> recording?.onMicAudio(pcm, frames, firstNs) }
                mic = m
                m.start(unprocessed = false)
            }
            RecordingService.start(ctx, s.micMode != MicMode.OFF)
            _ui.update { it.copy(rec = RecUi(recording = true)) }
            return true
    }

    /** AAC priming measured once per format on this phone, then cached. */
    private fun aacDelayFor(rate: Int, ch: Int, bitrate: Int): Int {
        val key = "aacDelay_${rate}_${ch}_$bitrate"
        var d = store.getInt(key, -1)
        if (d < 0) { d = AacDelayProbe.measure(rate, ch, bitrate); store.putInt(key, d) }
        return d
    }

    // ---- collab: play along with someone else's video ------------------------------------------------

    @Volatile private var baseTrack: BaseTrack? = null
    @Volatile private var collabPlayer: CollabPlayer? = null
    @Volatile private var collabSurface: Surface? = null

    fun loadCollab(uri: Uri) {
        stopCollabPlayback()
        baseTrack = null
        _ui.update { it.copy(collab = CollabUi(loadingProgress = 0f)) }
        scope.launch(Dispatchers.IO) {
            try {
                val t = BaseTrackLoader.load(ctx, uri) { p -> _ui.update { u -> u.copy(collab = u.collab.copy(loadingProgress = p)) } }
                baseTrack = t
                _ui.update { it.copy(collab = CollabUi(name = t.name, durationMs = t.durationMs, notes = t.notes, aspect = t.displayAspect)) }
                // Warm-up: the first recording must not spend its countdown measuring the AAC encoder.
                val f = connection?.info?.audio
                val ch = (f?.channels ?: 2).coerceAtMost(2)
                aacDelayFor(f?.sampleRate ?: 48000, ch, if (ch >= 2) 320_000 else 160_000)
            } catch (e: Exception) {
                _ui.update { it.copy(collab = CollabUi(error = "Impossibile leggere il video: ${e.message}")) }
            }
        }
    }

    fun clearCollab() {
        if (recording != null) return
        stopCollabPlayback()
        baseTrack = null
        _ui.update { it.copy(collab = CollabUi()) }
    }

    fun setCollabSurface(s: Surface?) { collabSurface = s }

    /** Listen to the collaboration without recording (to rehearse or check the headphones). */
    fun toggleCollabPractice() {
        if (recording != null || starting) return
        if (collabPlayer != null) { stopCollabPlayback(); return }
        val t = baseTrack ?: return
        val s = _settings.value
        _ui.update { it.copy(collab = it.collab.copy(playing = true, practice = true, error = null)) }
        setCollabListening(true)
        scope.launch(Dispatchers.IO) {
            val p = CollabPlayer(ctx, t).apply { volume = s.collabVolume }
            collabPlayer = p
            val started = p.start(SystemClock.elapsedRealtimeNanos() + 400_000_000L, if (s.collabShowVideo) ({ collabSurface }) else null, { scope.launch { stopCollabPlayback() } })
            if (started == 0L) { message("La collab non è partita: ${p.error ?: "uscita audio non disponibile"}"); stopCollabPlayback() }
        }
    }

    private fun stopCollabPlayback() {
        val p = collabPlayer
        collabPlayer = null
        p?.stop()
        setCollabListening(false)
        _ui.update { it.copy(collab = it.collab.copy(playing = false, practice = false, positionMs = null, mpcEarMs = null)) }
    }

    /**
     * REC with a collaboration loaded: after the countdown the collaboration is heard in the headphones,
     * and the recording's t = 0 is the measured instant its first sample is heard. The saved video
     * contains only your part (camera, MPC display, clean MPC audio): the app showing the collaboration
     * side by side starts both videos together, so they line up.
     */
    private fun startCollabRecording() {
        val t = baseTrack ?: return
        starting = true
        stopCollabPlayback()
        _ui.update { it.copy(rec = it.rec.copy(finishing = true), collab = it.collab.copy(playing = true, practice = false, error = null)) }
        setCollabListening(true) // the MPC is heard in the headphones from the countdown on
        scope.launch(Dispatchers.IO) {
            var ok = false
            try {
                val s = _settings.value
                val lead = maxOf(1_500L, s.collabCountdownS * 1000L)
                val target = SystemClock.elapsedRealtimeNanos() + lead * 1_000_000L
                val p = CollabPlayer(ctx, t).apply { volume = s.collabVolume }
                collabPlayer = p
                val h0 = p.start(target, if (s.collabShowVideo) ({ collabSurface }) else null, { scope.launch { onCollabEnded() } })
                if (h0 == 0L) { message("La collab non è partita: ${p.error ?: "uscita audio non disponibile"}"); return@launch }
                val origin = h0 - (s.collabTrimMs * 1_000_000f).toLong()
                val extra = mapOf<String, Any>(
                    "collab" to org.json.JSONObject()
                        .put("video", t.name).put("durationMs", t.durationMs)
                        .put("note", "t = 0 di questo video = istante in cui si sente il primo campione della collab (latenza cuffie compensata)")
                        .put("startErrorMs", (h0 - target) / 1e6).put("trimMs", s.collabTrimMs.toDouble()),
                )
                ok = startRecordingInternal(origin, "COLLAB_", extra)
            } finally {
                starting = false
                if (!ok) { stopCollabPlayback(); _ui.update { it.copy(rec = it.rec.copy(finishing = false)) } }
            }
        }
    }

    private fun onCollabEnded() {
        _ui.update { it.copy(collab = it.collab.copy(playing = false, positionMs = null, mpcEarMs = null)) }
        collabPlayer = null
        setCollabListening(false)
        if (recording != null && _settings.value.collabAutoStop) stopRecording()
    }

    private fun videoBitrate(w: Int, h: Int, fps: Int): Int {
        val px = w.toLong() * h
        val base = if (px >= 3840L * 2160 * 0.9) 50_000_000 else if (px >= 1920L * 1080 * 0.9) 18_000_000 else 14_000_000
        return if (fps >= 50) (base * 1.4).toInt() else base
    }

    private fun stopRecording() {
        val r = recording ?: return
        if (r.finishing) return
        if (collabPlayer != null) scope.launch(Dispatchers.IO) { stopCollabPlayback() }
        _ui.update { it.copy(rec = it.rec.copy(finishing = true)) }
        scope.launch(Dispatchers.IO) {
            val sp = r.config.sync
            val wait = (max(sp.effectiveAudioLatencyNs, sp.effectiveScreenLatencyNs) / 1_000_000L + 450L).coerceIn(300L, 2000L)
            runCatching { r.stopAndFinalize(wait) }.onFailure { message("Errore in chiusura: ${it.message}") }
        }
    }

    private fun onRecordingFinished(result: RecordingResult) {
        recording = null
        mic?.stop(); mic = null
        RecordingService.stop(ctx)
        _ui.update { it.copy(rec = RecUi(last = result, error = result.error)) }
        message(if (result.error == null) "Salvato nella galleria: ${result.name} (${result.durationMs / 1000} s)" else "Registrazione salvata con avvisi: ${result.error}")
        scope.launch { reopenCamera() }
    }

    // ---- remote control ---------------------------------------------------------------------------

    /** Forwards a touch on the MPC layer (upright normalized coords) when remote control is enabled. */
    fun mpcPointer(phase: Int, u: Float, v: Float) {
        if (!_settings.value.allowRemoteControl) return
        val init = connection?.info?.init ?: return
        val x = (u * init.uprightWidth).toInt().coerceIn(0, init.uprightWidth - 1)
        val y = (v * init.uprightHeight).toInt().coerceIn(0, init.uprightHeight - 1)
        connection?.pointer(phase, x, y)
    }

    fun setRemoteControlAllowed(allowed: Boolean) {
        updateSettings { it.copy(allowRemoteControl = allowed) }
        // The client reads the flag at connect time: reconnect so the change applies.
        val st = _settings.value
        if (connection != null && st.host.isNotBlank()) connect(st.host, st.port, password)
    }

    // ---- loops ------------------------------------------------------------------------------------

    private suspend fun statsLoop() {
        var lastBytes = 0L
        var lastT = SystemClock.elapsedRealtimeNanos()
        while (true) {
            delay(500)
            val now = SystemClock.elapsedRealtimeNanos()
            val c = connection
            val bytes = c?.stats?.bytes?.get() ?: 0L
            val mbps = ((bytes - lastBytes).coerceAtLeast(0) * 8 / 1e6 / ((now - lastT) / 1e9)).toFloat()
            lastBytes = bytes; lastT = now
            val mapper = c?.mapper
            monitor?.buffer?.targetFrames = mapper?.let { m -> ((m.jitterP95Ns() + 8_000_000L) * m.sampleRate / 1_000_000_000L).toInt().coerceIn(m.sampleRate / 100, m.sampleRate / 4) } ?: 4800
            val sp = recording?.config?.sync ?: currentSync()
            val s = _settings.value
            val rs = renderer.stats
            val rec = recording
            _ui.update { u ->
                u.copy(
                    conn = if (c == null) u.conn else u.conn.copy(
                        rttMs = c.stats.lastRttNs.takeIf { it > 0 }?.let { it / 1e6f },
                        screenFps = c.screenFps, mbps = mbps,
                        audioGaps = c.stats.audioGaps.get(), audioBad = c.stats.audioBadPackets.get(), reconnects = c.stats.reconnects.get(),
                        audioActive = c.audioActive,
                        driftPpm = mapper?.takeIf { it.isLocked }?.driftPpm,
                        jitterMs = mapper?.jitterP95Ns()?.let { it / 1e6f },
                    ),
                    cam = u.cam.copy(fps = rs.cameraFps, drops = rs.cameraDrops.get(), latencyMs = rs.cameraLatencyMs),
                    sync = SyncUi(
                        sp.audioLatencyNs / 1e6f, s.audioLatencyMs != null, sp.screenLatencyNs / 1e6f, s.screenLatencyMs != null,
                        s.audioTrimMs, s.screenTrimMs, rs.ringDepth, rs.ringCapacity, rs.forcedEarly.get(),
                    ),
                    collab = (collabPlayer?.let { p -> u.collab.copy(positionMs = p.positionMs(now).takeIf { it != Long.MIN_VALUE }) } ?: u.collab).let { cu ->
                        val mon = monitor
                        if (collabListening && mon != null && mon.latencyMs > 0f) cu.copy(mpcEarMs = sp.audioLatencyNs / 1e6f + mon.latencyMs) else cu
                    },
                    rec = if (rec == null) u.rec else u.rec.copy(
                        recording = true, finishing = rec.finishing,
                        elapsedMs = (now - rec.originNs) / 1_000_000, bytes = rec.stats.bytes.get(), freeBytes = Outputs.freeBytes(),
                        videoFrames = rec.stats.videoFrames.get(), audioGaps = rec.stats.audioGaps.get(), error = rec.stats.error,
                    ),
                )
            }
            if (rec != null && !rec.finishing) {
                val free = Outputs.freeBytes()
                if (free < 250L * 1024 * 1024) { message("Spazio quasi esaurito: registrazione fermata"); stopRecording() }
            }
        }
    }

    private suspend fun meterLoop() {
        while (true) {
            delay(33)
            val m = connection?.meter ?: continue
            _meter.value = m.snapshot(SystemClock.elapsedRealtimeNanos())
        }
    }

    fun message(m: String) = _ui.update { it.copy(message = m) }
    fun clearMessage() = _ui.update { it.copy(message = null) }

    // ---- diagnostics ------------------------------------------------------------------------------

    fun diagnostics(): String {
        val c = connection
        val sb = StringBuilder()
        sb.appendLine("MPC Performance Studio ${BuildConfig.VERSION_NAME} — rapporto diagnostico")
        sb.appendLine("Telefono: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("Encoder: ${CodecCaps.describe()}; 1080p60=${CodecCaps.supports(1920, 1080, 60)} 4K30=${CodecCaps.supports(3840, 2160, 30)} 4K60=${CodecCaps.supports(3840, 2160, 60)}")
        sb.appendLine("Reti locali: " + LanScanner.localNetworks().joinToString { "${it.iface}=${it.address}" })
        if (c == null) { sb.appendLine("Nessuna connessione attiva"); return sb.toString() }
        val i = c.info
        sb.appendLine("Stato: ${i.state}")
        i.hello?.let { sb.appendLine("Hello: versione ${it.version}, flag 0x${it.flags.toString(16)}, byte extra ${it.extraBytes}") }
        i.init?.let { sb.appendLine("ServerInit: ${it.nativeWidth}x${it.nativeHeight}, ${it.pixelFormat}, rotazione ${it.rotation}, nome '${it.screenName}', input 0x${it.inputCapabilities.toString(16)}, audio=${it.audioAvailable}") }
        i.device?.let { sb.appendLine("DeviceInfo: modello '${it.model}', seriale '${it.serial.take(4)}…', firmware '${it.firmware}'") }
        i.audio?.let { sb.appendLine("AudioFormat: ${it.sampleRate} Hz, ${it.channels} canali, codec ${it.codec} (${it.codecName})") }
        val st = c.stats
        sb.appendLine("RTT ultimo/minimo: ${st.lastRttNs / 1e6} / ${if (st.minRttNs == Long.MAX_VALUE) "-" else (st.minRttNs / 1e6).toString()} ms")
        sb.appendLine("Messaggi ${st.messages.get()}, byte ${st.bytes.get()}, frame schermo ${st.frames.get()} (${"%.1f".format(c.screenFps)} fps), riconnessioni ${st.reconnects.get()}")
        sb.appendLine("Audio: pacchetti ${st.audioPackets.get()}, frame ${st.audioFrames.get()}, frame/pacchetto ${st.lastAudioPacketFrames}, buchi ${st.audioGaps.get()} (${st.audioGapFrames.get()} frame), sovrapposizioni ${st.audioOverlapFrames.get()}, pacchetti non validi ${st.audioBadPackets.get()}")
        c.mapper?.let { sb.appendLine("Clock audio: ${it.describe()}") }
        c.decoder?.stats?.let { s -> sb.appendLine("Codec schermo usati: raw=${s.codecCounts[0]} lz4=${s.codecCounts[1]} zstd=${s.codecCounts[2]} solid=${s.codecCounts[3]} jpeg=${s.codecCounts[4]}, rettangoli scartati ${s.skippedRects}, qualità ${s.lastQuality}") }
        val rs = renderer.stats
        sb.appendLine("Camera: ${_ui.value.cam.desc}, fps ${"%.1f".format(rs.cameraFps)}, latenza pipeline ${"%.1f".format(rs.cameraLatencyMs)} ms, frame persi ${rs.cameraDrops.get()}, anello ${rs.ringDepth}/${rs.ringCapacity}, composizioni forzate ${rs.forcedEarly.get()}")
        val sp = currentSync()
        sb.appendLine("Sync: latenza audio ${sp.audioLatencyNs / 1e6} ms, latenza schermo ${sp.screenLatencyNs / 1e6} ms, trim audio ${sp.audioTrimNs / 1e6} ms, trim schermo ${sp.screenTrimNs / 1e6} ms")
        sb.appendLine("--- Registro connessione ---")
        c.logSnapshot().forEach { sb.appendLine(it) }
        return sb.toString()
    }

    fun stopAll() {
        recording?.let { stopRecording() }
        disconnect()
        camera.close()
    }
}

/** State of one pad-hit calibration run (mic + MPC onsets + screen changes on the common clock). */
class CalibrationRun(private val rate: Int, channels: Int) {
    val calibrator = PadCalibrator()
    private val mpcDet = OnsetDetector(rate, channels)
    private val micDet = OnsetDetector(48000, 1).apply { thresholdRatio = 10.0; absoluteThreshold = 0.004 }
    private val found = ArrayList<Double>()
    var mic: MicCapture? = null

    fun onMpc(pcm: ShortArray, frames: Int, firstIndex: Long, mapper: AudioClockMapper) {
        found.clear()
        mpcDet.process(pcm, frames, firstIndex, found)
        for (idx in found) calibrator.addMpcOnset(mapper.timeOf(idx.toLong()))
    }

    private val micFound = ArrayList<Double>()
    private var micIndex = 0L
    fun onMic(pcm: ShortArray, frames: Int, firstNs: Long) {
        micFound.clear()
        micDet.process(pcm, frames, micIndex, micFound)
        for (idx in micFound) calibrator.addMicOnset(firstNs + ((idx - micIndex) * 1e9 / 48000).toLong())
        micIndex += frames
    }
}
