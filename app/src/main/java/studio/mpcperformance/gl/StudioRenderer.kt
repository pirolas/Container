package studio.mpcperformance.gl

import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import studio.mpcperformance.core.layout.Composition
import studio.mpcperformance.core.layout.Layer
import studio.mpcperformance.core.layout.Source
import studio.mpcperformance.core.screen.ScreenDecoder
import studio.mpcperformance.core.screen.ScreenDelta
import studio.mpcperformance.core.screen.ScreenDeltaQueue
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class TargetKind { COMPOSITE, CAMERA_ONLY, SCREEN_ONLY }

/** What the renderer needs from the recording session for each composited frame. */
interface FrameSink {
    /** Presentation time (µs, recording timeline) for a frame captured at [realNs], or null to skip. */
    fun videoPtsUs(realNs: Long): Long?
}

class RendererStats {
    val cameraFrames = AtomicLong()
    val cameraDrops = AtomicLong()
    val composited = AtomicLong()
    val forcedEarly = AtomicLong()
    val screenDeltas = AtomicLong()
    @Volatile var cameraLatencyMs = 0f
    @Volatile var ringDepth = 0
    @Volatile var ringCapacity = 0
    @Volatile var syncDelayMs = 0f
    @Volatile var cameraFps = 0f
}

/**
 * GL thread. Camera frames are copied (rotated/mirrored, upright) into a ring of textures and composited
 * only when every MPC screen update that belongs to their exposure time has arrived. Then the
 * composition is drawn into the preview window and, while recording, into the encoder surfaces with
 * presentation times from the recording timeline.
 */
class StudioRenderer(
    private val deltas: ScreenDeltaQueue,
    private val currentDecoder: () -> ScreenDecoder?,
    private val composition: () -> Composition,
    /** Effective screen latency (ns): screen update arrival − real event time. */
    private val screenLatencyNs: () -> Long,
    private val onCameraSurface: (Surface) -> Unit,
) {
    val stats = RendererStats()
    private val thread = HandlerThread("studio-gl", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val h = Handler(thread.looper)
    private lateinit var egl: EglCore
    private lateinit var kit: GlKit

    // camera
    private var oesTex = 0
    private var st: SurfaceTexture? = null
    private var camSurface: Surface? = null
    private var bufW = 1920
    private var bufH = 1080
    private var sensorOrientation = 90
    private var timestampIsRealtime = true
    private var mirror = false
    private var rotationFix = 0
    @Volatile private var displayRotation = 0
    private val stMatrix = FloatArray(16)
    private var lastCamTs = 0L
    private var lastCamFrameWallNs = 0L
    private var cameraActive = false
    private var nominalFps = 30

    // ring
    private class Slot(val tex: Int, val fbo: Int, val w: Int, val h: Int) { var ts = 0L }
    private val free = ArrayDeque<Slot>()
    private val pending = ArrayDeque<Slot>()
    private var slotW = 0
    private var slotH = 0
    private var ringBudgetBytes = 320L * 1024 * 1024

    // MPC screen texture (native orientation)
    private var screenTex = 0
    private var screenW = 0
    private var screenH = 0
    private var screenRot = 0
    private var screenDirty = false

    // outputs
    private var preview: EGLSurface? = null
    private var previewW = 0
    private var previewH = 0
    private var outW = 1080
    private var outH = 1920
    private class Target(val id: Int, val surface: EGLSurface, val kind: TargetKind, val w: Int, val h: Int)
    private val targets = ArrayList<Target>()
    private var nextTargetId = 1
    @Volatile private var sink: FrameSink? = null
    private var lastRecordedPts = Long.MIN_VALUE

    private val border = floatArrayOf(0.08f, 0.08f, 0.09f, 1f)
    private val bg = floatArrayOf(0f, 0f, 0f)
    private var lastTickNs = 0L
    private var fpsWindowStart = 0L
    private var fpsWindowFrames = 0

    init {
        val done = CountDownLatch(1)
        h.post {
            egl = EglCore()
            kit = GlKit()
            oesTex = GlKit.createOesTexture()
            val texture = SurfaceTexture(oesTex)
            texture.setOnFrameAvailableListener({ onCameraFrame() }, h)
            st = texture
            camSurface = Surface(texture)
            done.countDown()
            onCameraSurface(camSurface!!)
            scheduleTick()
        }
        done.await()
    }

    fun post(r: () -> Unit) { h.post(r) }

    /** Camera stream geometry (sensor-oriented buffer size). */
    fun configureCamera(width: Int, height: Int, sensorOrientationDeg: Int, realtimeTimestamps: Boolean, mirrorImage: Boolean, rotationFixQuarter: Int, fps: Int) {
        // Must happen before the capture session is created: Camera2 picks the stream size from the
        // surface's default buffer size. SurfaceTexture allows this call from any thread.
        st?.setDefaultBufferSize(width, height)
        h.post {
            bufW = width; bufH = height; sensorOrientation = sensorOrientationDeg; timestampIsRealtime = realtimeTimestamps
            mirror = mirrorImage; rotationFix = rotationFixQuarter; nominalFps = fps
            lastCamTs = 0L
            reallocRing()
        }
    }

    fun setMirror(m: Boolean) = h.post { mirror = m }
    fun setRotationFix(q: Int) = h.post { rotationFix = q; reallocRing() }
    fun setCameraActive(active: Boolean) = h.post { cameraActive = active; if (!active) recycleAll() }
    fun setDisplayRotation(quarterTurns: Int) = h.post { if (displayRotation != quarterTurns) { displayRotation = quarterTurns; reallocRing() } }
    fun setOutputSize(w: Int, h0: Int) = h.post { outW = w; outH = h0; reallocRing() }
    fun setRingBudget(bytes: Long) = h.post { ringBudgetBytes = bytes; reallocRing() }
    fun setFrameSink(s: FrameSink?) = h.post { sink = s; lastRecordedPts = Long.MIN_VALUE }

    fun setPreviewSurface(surface: Surface?, w: Int, h0: Int) {
        val done = CountDownLatch(1)
        h.post {
            preview?.let { egl.releaseSurface(it) }
            preview = null
            if (surface != null && surface.isValid) {
                runCatching { preview = egl.createWindowSurface(surface) }.onFailure { Log.e(TAG, "preview surface", it) }
                previewW = w; previewH = h0
            }
            egl.makeOffscreenCurrent()
            done.countDown()
        }
        done.await()
    }

    fun addTarget(surface: Surface, kind: TargetKind, w: Int, h0: Int): Int {
        val done = CountDownLatch(1)
        var id = 0
        h.post {
            val s = egl.createWindowSurface(surface)
            id = nextTargetId++
            targets += Target(id, s, kind, w, h0)
            done.countDown()
        }
        done.await()
        return id
    }

    fun removeTarget(id: Int) {
        val done = CountDownLatch(1)
        h.post {
            targets.firstOrNull { it.id == id }?.let { egl.releaseSurface(it.surface); targets.remove(it) }
            done.countDown()
        }
        done.await()
    }

    /** Upright size of the camera image as stored in the ring. */
    fun uprightCameraSize(): Pair<Int, Int> = slotW to slotH

    fun release() {
        val done = CountDownLatch(1)
        h.post {
            runCatching {
                targets.forEach { egl.releaseSurface(it.surface) }; targets.clear()
                preview?.let { egl.releaseSurface(it) }; preview = null
                recycleAll()
                (free).forEach { GlKit.deleteFramebuffer(it.fbo); GlKit.deleteTexture(it.tex) }; free.clear()
                GlKit.deleteTexture(screenTex)
                camSurface?.release(); st?.release()
                egl.release()
            }
            done.countDown()
        }
        done.await()
        thread.quitSafely()
    }

    // ------------------------------------------------------------------------------------------------

    private fun totalTurns(): Int = ((4 - displayRotation) % 4 + sensorOrientation / 90 + rotationFix) % 4

    private fun reallocRing() {
        recycleAll()
        free.forEach { GlKit.deleteFramebuffer(it.fbo); GlKit.deleteTexture(it.tex) }
        free.clear()
        val odd = totalTurns() % 2 == 1
        var uw = if (odd) bufH else bufW
        var uh = if (odd) bufW else bufH
        // Never store more pixels than the output can show.
        val limit = max(outW, outH).toFloat()
        val s = min(1f, limit / max(uw, uh))
        uw = (uw * s).toInt() and 1.inv(); uh = (uh * s).toInt() and 1.inv()
        slotW = uw; slotH = uh
        val bytes = uw.toLong() * uh * 4
        val n = (ringBudgetBytes / bytes).toInt().coerceIn(3, 30)
        repeat(n) {
            val t = GlKit.createTexture2D(uw, uh)
            free += Slot(t, GlKit.createFramebuffer(t), uw, uh)
        }
        stats.ringCapacity = n
    }

    private fun recycleAll() { while (pending.isNotEmpty()) free += pending.pollFirst()!! }

    private fun now(): Long = SystemClock.elapsedRealtimeNanos()

    private fun onCameraFrame() {
        val texture = st ?: return
        try { texture.updateTexImage() } catch (e: RuntimeException) { Log.w(TAG, "updateTexImage", e); return }
        if (!cameraActive || !composition().usesCamera) return
        var ts = texture.timestamp
        if (!timestampIsRealtime) ts += SystemClock.elapsedRealtimeNanos() - System.nanoTime()
        val nowNs = now()
        stats.cameraFrames.incrementAndGet()
        stats.cameraLatencyMs = stats.cameraLatencyMs * 0.95f + 0.05f * ((nowNs - ts) / 1e6f)
        if (lastCamTs != 0L) {
            val interval = 1e9 / nominalFps
            val gap = (ts - lastCamTs) / interval
            if (gap > 1.6) stats.cameraDrops.addAndGet((gap - 0.5).toLong())
        }
        lastCamTs = ts
        lastCamFrameWallNs = nowNs
        fpsWindowFrames++
        if (nowNs - fpsWindowStart > 1_000_000_000L) {
            stats.cameraFps = fpsWindowFrames * 1e9f / (nowNs - fpsWindowStart); fpsWindowStart = nowNs; fpsWindowFrames = 0
        }
        if (free.isEmpty()) {
            if (pending.isEmpty()) return
            // Ring full: the sync delay exceeds the memory budget. Composite the oldest now.
            stats.forcedEarly.incrementAndGet()
            val s = pending.pollFirst()!!
            composite(s.ts, s)
            free += s
        }
        val slot = free.pollFirst()!!
        texture.getTransformMatrix(stMatrix)
        val stAff = Affine.fromMat4(stMatrix)
        // If the SurfaceTexture transform already contains the 90° sensor rotation (camera service sets the
        // buffer transform for the natural orientation), do not apply it again.
        val stRotates = abs(stAff.a) < abs(stAff.b)
        val turns = ((4 - displayRotation) % 4 + (if (stRotates) 0 else sensorOrientation / 90) + rotationFix) % 4
        var m = stAff * Affine.GL_TO_IMAGE * Affine.uprightToRotated(turns)
        if (mirror) m = m * Affine.MIRROR_U
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, slot.fbo)
        GLES30.glViewport(0, 0, slot.w, slot.h)
        GLES30.glDisable(GLES30.GL_BLEND)
        kit.drawOes(oesTex, m) // slot row 0 = image top (same convention as uploaded textures)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        slot.ts = ts
        pending.addLast(slot)
        process()
    }

    private fun marginNs(): Long = 12_000_000L

    /** Composites every pending camera frame whose screen data is complete. */
    private fun process() {
        val ls = screenLatencyNs()
        val nowNs = now()
        stats.syncDelayMs = (ls + marginNs()) / 1e6f
        while (pending.isNotEmpty()) {
            val s = pending.peekFirst()!!
            if (nowNs - s.ts >= ls + marginNs()) {
                pending.pollFirst()
                composite(s.ts, s)
                free += s
            } else {
                val waitMs = ((s.ts + ls + marginNs() - nowNs) / 1_000_000L).coerceIn(1, 500)
                h.removeCallbacks(processRunnable)
                h.postDelayed(processRunnable, waitMs)
                break
            }
        }
        stats.ringDepth = pending.size
    }

    private val processRunnable = Runnable { process() }

    private fun scheduleTick() {
        h.postDelayed(tickRunnable, 1000L / max(1, nominalFps))
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val nowNs = now()
            val cameraLive = cameraActive && composition().usesCamera && nowNs - lastCamFrameWallNs < 250_000_000L
            if (!cameraLive) {
                // No camera frames to drive the composition (MPC-only layout or camera unavailable).
                composite(nowNs - screenLatencyNs() - marginNs(), null)
            }
            lastTickNs = nowNs
            h.postDelayed(this, 1000L / max(1, nominalFps))
        }
    }

    private fun applyScreenUpdates(untilArrivalNs: Long) {
        if (deltas.resyncRequested) {
            deltas.acknowledgeResync()
            currentDecoder()?.let { d ->
                ensureScreenTexture(d.width, d.height, d.init.rotation)
                val px = d.snapshot()
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, screenTex)
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
                GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, d.width, d.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, ByteBuffer.wrap(px))
                screenDirty = true
            }
        }
        deltas.drain({ it.arrivalNs <= untilArrivalNs }) { d -> applyDelta(d) }
        if (screenDirty && screenTex != 0) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, screenTex)
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            screenDirty = false
        }
    }

    private fun ensureScreenTexture(w: Int, h0: Int, rot: Int) {
        if (screenTex != 0 && w == screenW && h0 == screenH) { screenRot = rot; return }
        GlKit.deleteTexture(screenTex)
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        screenTex = t[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, screenTex)
        val levels = 1 + (Math.log(max(w, h0).toDouble()) / Math.log(2.0)).toInt()
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, levels, GLES30.GL_RGBA8, w, h0)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        // start black
        val black = ByteBuffer.allocate(w * h0 * 4)
        var i = 3; while (i < w * h0 * 4) { black.put(i, -1); i += 4 }
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, w, h0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, black)
        screenW = w; screenH = h0; screenRot = rot
        screenDirty = true
    }

    private fun applyDelta(d: ScreenDelta) {
        if (d.reset || d.fbWidth != screenW || d.fbHeight != screenH || screenTex == 0) ensureScreenTexture(d.fbWidth, d.fbHeight, d.rotation)
        if (d.w <= 0 || d.h <= 0) return
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, screenTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, d.x, d.y, d.w, d.h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, ByteBuffer.wrap(d.pixels, 0, d.w * d.h * 4))
        stats.screenDeltas.incrementAndGet()
        screenDirty = true
    }

    private fun composite(frameTs: Long, cam: Slot?) {
        applyScreenUpdates(frameTs + screenLatencyNs())
        val comp = composition()
        val mpcUpW = if (screenTex == 0) 0 else if (screenRot % 2 == 1) screenH else screenW
        val mpcUpH = if (screenTex == 0) 0 else if (screenRot % 2 == 1) screenW else screenH
        val camW = cam?.w ?: 0
        val camH = cam?.h ?: 0
        stats.composited.incrementAndGet()

        // Recording targets first (timestamps matter), then the preview.
        val s = sink
        val pts = s?.videoPtsUs(frameTs)
        if (pts != null && targets.isNotEmpty() && pts > lastRecordedPts) {
            lastRecordedPts = pts
            for (t in targets) {
                egl.makeCurrent(t.surface)
                when (t.kind) {
                    TargetKind.COMPOSITE -> drawComposition(comp, t.w, t.h, 0, 0, t.w, t.h, cam, camW, camH, mpcUpW, mpcUpH)
                    TargetKind.CAMERA_ONLY -> drawSingle(cam?.tex ?: 0, null, t.w, t.h)
                    TargetKind.SCREEN_ONLY -> drawSingle(screenTex, screenRot, t.w, t.h)
                }
                egl.setPresentationTime(t.surface, pts * 1000)
                egl.swap(t.surface)
            }
        }
        val p = preview
        if (p != null) {
            egl.makeCurrent(p)
            val pw = previewW; val ph = previewH
            val a = outW.toFloat() / outH
            var rw = pw; var rh = (pw / a).toInt()
            if (rh > ph) { rh = ph; rw = (ph * a).toInt() }
            val rx = (pw - rw) / 2; val ryTop = (ph - rh) / 2
            GLES30.glViewport(0, 0, pw, ph)
            GLES30.glClearColor(0.016f, 0.031f, 0.047f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            drawComposition(comp, pw, ph, rx, ryTop, rw, rh, cam, camW, camH, mpcUpW, mpcUpH)
            egl.swap(p)
        }
        egl.makeOffscreenCurrent()
    }

    /** Draws the composition into the target rectangle (x, yTop, w, h) of a surface of tw×th px. */
    private fun drawComposition(comp: Composition, tw: Int, th: Int, x: Int, yTop: Int, w: Int, h0: Int, cam: Slot?, camW: Int, camH: Int, mpcW: Int, mpcH: Int) {
        GLES30.glViewport(x, th - yTop - h0, w, h0)
        GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
        GLES30.glScissor(x, th - yTop - h0, w, h0)
        GLES30.glClearColor(bg[0], bg[1], bg[2], 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        val layers: List<Layer> = comp.layers(w, h0, camW, camH, mpcW, mpcH)
        val shortSide = min(w, h0).toFloat()
        for (l in layers) {
            val tex = if (l.source == Source.CAMERA) cam?.tex ?: continue else screenTex
            if (tex == 0) continue
            val lx = x + (l.dest.l * w).toInt()
            val lw = (l.dest.w * w).toInt()
            val lh = (l.dest.h * h0).toInt()
            val lyTop = yTop + (l.dest.t * h0).toInt()
            val gly = th - lyTop - lh
            val srcMap = Affine(a = l.src.w, d = l.src.h, tx = l.src.l, ty = l.src.t)
            val rot = if (l.source == Source.MPC) Affine.uprightToRotated(screenRot) else Affine.IDENTITY
            val m = rot * srcMap * Affine.GL_TO_IMAGE
            val radius = if (l.isPip) comp.pipCornerFraction * shortSide else 0f
            val bw = if (l.isPip) max(1f, comp.pipBorderFraction * shortSide) else 0f
            kit.drawLayer(tex, m, lx, gly, lw, lh, radius, bw, border)
        }
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun drawSingle(tex: Int, rot: Int?, w: Int, h0: Int) {
        GLES30.glViewport(0, 0, w, h0)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (tex == 0) return
        GLES30.glDisable(GLES30.GL_BLEND)
        val m = (if (rot != null) Affine.uprightToRotated(rot) else Affine.IDENTITY) * Affine.GL_TO_IMAGE
        kit.drawLayer(tex, m, 0, 0, w, h0, 0f, 0f, border)
    }

    /** Upright MPC screen size known to the GL thread (for the screen-only encoder). */
    fun screenUprightSize(): Pair<Int, Int> = if (screenRot % 2 == 1) screenH to screenW else screenW to screenH

    companion object { private const val TAG = "StudioRenderer" }
}
