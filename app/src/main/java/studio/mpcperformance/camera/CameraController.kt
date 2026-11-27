package studio.mpcperformance.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executor
import kotlin.math.abs

data class CameraInfo(
    val id: String,
    val facingFront: Boolean,
    val sensorOrientation: Int,
    val size: Size,
    val fps: Int,
    val realtimeTimestamps: Boolean,
    val zoomRange: Range<Float>?,
)

data class CameraRequest(
    val front: Boolean,
    /** Longest side wanted for the stream (1920 for 1080p output, 3840 for 4K). */
    val longSide: Int,
    /** Wanted stream aspect (w/h in sensor orientation), e.g. 16/9 or 4/3. */
    val aspect: Float,
    val fps: Int,
    val stabilization: Boolean = false,
    val zoom: Float = 1f,
    val lockExposure: Boolean = false,
)

/**
 * Camera2 controller. Uses TEMPLATE_RECORD with a fixed AE frame-rate range so the cadence is steady,
 * electronic stabilization OFF by default (it crops and adds latency), and reports whether sensor
 * timestamps are on the CLOCK_BOOTTIME base (SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME).
 */
class CameraController(context: Context, private val onEvent: (String) -> Unit) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surface: Surface? = null
    private var current: CameraRequest? = null
    private var info: CameraInfo? = null
    @Volatile var isOpen = false; private set

    fun hasFrontAndBack(): Pair<Boolean, Boolean> {
        var f = false; var b = false
        for (id in manager.cameraIdList) {
            when (manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)) {
                CameraMetadata.LENS_FACING_FRONT -> f = true
                CameraMetadata.LENS_FACING_BACK -> b = true
            }
        }
        return f to b
    }

    /** Picks camera, size and fps without opening anything. */
    fun resolve(req: CameraRequest): CameraInfo? {
        val want = if (req.front) CameraMetadata.LENS_FACING_FRONT else CameraMetadata.LENS_FACING_BACK
        val id = manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want }
            ?: manager.cameraIdList.firstOrNull() ?: return null
        val ch = manager.getCameraCharacteristics(id)
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val maxFps = ranges.maxOfOrNull { it.upper } ?: 30
        val fps = if (ranges.any { it.lower == req.fps && it.upper == req.fps } || ranges.any { it.upper == req.fps }) req.fps else minOf(req.fps, maxFps)
        fun okForFps(s: Size): Boolean {
            val d = map.getOutputMinFrameDuration(SurfaceTexture::class.java, s)
            return d == 0L || d <= 1_000_000_000L / fps + 100_000
        }
        val candidates = sizes.filter { it.width <= req.longSide && okForFps(it) }
        val best = candidates.minWithOrNull(compareBy<Size>({ abs(it.width.toFloat() / it.height - req.aspect) > 0.02f }, { -it.width.toLong() * it.height }))
            ?: sizes.minByOrNull { abs(it.width - 1920) } ?: return null
        val tsSource = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
        val zoom = if (Build.VERSION.SDK_INT >= 30) ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
        return CameraInfo(
            id, want == CameraMetadata.LENS_FACING_FRONT, ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90, best, fps,
            tsSource == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME, zoom,
        )
    }

    @SuppressLint("MissingPermission")
    fun open(req: CameraRequest, target: Surface, onReady: (CameraInfo) -> Unit) = handler.post {
        closeInternal()
        val ci = resolve(req)
        if (ci == null) { onEvent("Nessuna fotocamera disponibile"); return@post }
        current = req; info = ci; surface = target
        try {
            manager.openCamera(ci.id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    device = cam
                    onReady(ci)
                    startSession(cam, target, req, ci)
                }
                override fun onDisconnected(cam: CameraDevice) { cam.close(); device = null; isOpen = false; onEvent("Fotocamera scollegata (usata da un'altra app?)") }
                override fun onError(cam: CameraDevice, error: Int) { cam.close(); device = null; isOpen = false; onEvent("Errore fotocamera $error") }
            })
        } catch (e: Exception) {
            onEvent("Impossibile aprire la fotocamera: ${e.message}")
        }
    }

    private fun startSession(cam: CameraDevice, target: Surface, req: CameraRequest, ci: CameraInfo) {
        val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(target)), executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    isOpen = true
                    applyRequest(req, ci)
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { onEvent("Configurazione fotocamera non riuscita (${ci.size} @ ${ci.fps} fps)") }
            })
        try { cam.createCaptureSession(cfg) } catch (e: Exception) { onEvent("Sessione fotocamera: ${e.message}") }
    }

    private fun applyRequest(req: CameraRequest, ci: CameraInfo) {
        val cam = device ?: return
        val s = session ?: return
        val target = surface ?: return
        try {
            val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            b.addTarget(target)
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(ci.fps, ci.fps))
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (req.stabilization) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            b.set(CaptureRequest.CONTROL_AE_LOCK, req.lockExposure)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, req.lockExposure)
            if (Build.VERSION.SDK_INT >= 30 && ci.zoomRange != null) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, req.zoom.coerceIn(ci.zoomRange.lower, ci.zoomRange.upper))
            }
            s.setRepeatingRequest(b.build(), null, handler)
            current = req
        } catch (e: Exception) {
            Log.w(TAG, "repeating request", e)
            onEvent("Richiesta fotocamera: ${e.message}")
        }
    }

    /** Changes zoom / exposure lock / stabilization without reopening. */
    fun update(req: CameraRequest) = handler.post {
        val ci = info ?: return@post
        applyRequest(req, ci)
    }

    fun close() = handler.post { closeInternal() }

    private fun closeInternal() {
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        session = null; device = null; isOpen = false
    }

    fun release() { close(); thread.quitSafely() }

    companion object { private const val TAG = "CameraController" }
}
