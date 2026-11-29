package studio.mpcperformance.ui

import android.net.Uri
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import studio.mpcperformance.core.layout.Composition
import studio.mpcperformance.core.layout.Layer
import studio.mpcperformance.core.layout.LayoutPreset
import studio.mpcperformance.core.layout.Source
import studio.mpcperformance.engine.ConnPhase
import studio.mpcperformance.engine.StudioEngine
import studio.mpcperformance.engine.UiState

enum class TouchMode { LAYOUT, CROP, CONTROL }
enum class Sheet { NONE, CONNECTION, LAYOUT, SYNC, SETTINGS, DIAGNOSTICS, COLLAB }

@Composable
fun StudioScreen(
    engine: StudioEngine,
    requestMic: ((Boolean) -> Unit) -> Unit,
    share: (Uri) -> Unit,
    shareText: (String) -> Unit,
    lockOrientation: (Boolean) -> Unit,
) {
    val ui by engine.ui.collectAsState()
    val settings by engine.settings.collectAsState()
    var sheet by remember { mutableStateOf(if (settings.host.isBlank()) Sheet.CONNECTION else Sheet.NONE) }
    var mode by remember { mutableStateOf(TouchMode.LAYOUT) }
    val snack = remember { SnackbarHostState() }

    LaunchedEffect(ui.message) {
        val m = ui.message ?: return@LaunchedEffect
        engine.clearMessage()
        val last = ui.rec.last
        val r = snack.showSnackbar(m, actionLabel = if (last?.compositeUri != null && m.startsWith("Salvato")) "Condividi" else null, duration = SnackbarDuration.Long)
        if (r == SnackbarResult.ActionPerformed) last?.compositeUri?.let(share)
    }
    LaunchedEffect(ui.rec.recording) { lockOrientation(ui.rec.recording) }
    LaunchedEffect(settings.host) {
        // Auto-connect at launch to the last MPC if a password is stored.
        if (settings.host.isNotBlank() && ui.conn.phase == ConnPhase.IDLE && engine.savedPassword().isNotEmpty()) {
            engine.connect(settings.host, settings.port, engine.savedPassword())
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Palette.bg)) {
        val landscape = maxWidth > maxHeight
        Box(Modifier.fillMaxSize()) {
            PreviewSurface(engine)
            GestureLayer(engine, settings.composition, mode)
        }
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)) {
            TopBar(
                ui, controlAllowed = settings.allowRemoteControl, mode = mode, setMode = { mode = it },
                onConnection = { sheet = Sheet.CONNECTION }, onCollab = { sheet = Sheet.COLLAB },
                modifier = Modifier.align(Alignment.TopStart).fillMaxWidth(),
            )
            if (ui.collab.loaded && settings.collabShowVideo && ui.collab.playing) {
                CollabVideoOverlay(engine, ui.collab.aspect, Modifier.align(Alignment.TopStart).padding(top = 58.dp))
            }
            if (mode == TouchMode.CROP) {
                Pill(Modifier.align(Alignment.TopCenter).padding(top = 58.dp), onClick = { mode = TouchMode.LAYOUT }) {
                    Icon(Icons.Filled.Crop, null, tint = Palette.aqua, modifier = Modifier.size(16.dp))
                    Text("Fine ritaglio", color = Palette.text, fontSize = 13.sp)
                }
            }
            if (ui.rec.recording && ui.rec.elapsedMs < 0) {
                Text("${(-ui.rec.elapsedMs + 999) / 1000}", fontSize = 132.sp, fontWeight = FontWeight.Light, color = Palette.text.copy(alpha = 0.95f),
                    modifier = Modifier.align(Alignment.Center))
            }
            Dock(
                engine, ui, vertical = landscape,
                onLayout = { sheet = Sheet.LAYOUT }, onCollab = { sheet = Sheet.COLLAB }, onMore = { sheet = Sheet.SETTINGS },
                modifier = Modifier.align(if (landscape) Alignment.CenterEnd else Alignment.BottomCenter),
            )
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).padding(bottom = 150.dp, start = 16.dp, end = 16.dp)) { data ->
            Snackbar(data, shape = RoundedCornerShape(22.dp), containerColor = Color(0xF0101E24), contentColor = Palette.text, actionColor = Palette.aqua)
        }
    }

    when (sheet) {
        Sheet.CONNECTION -> ConnectionSheet(engine, ui, settings) { sheet = Sheet.NONE }
        Sheet.LAYOUT -> LayoutSheet(engine, settings, cropMode = mode == TouchMode.CROP, setCropMode = { on -> mode = if (on) TouchMode.CROP else TouchMode.LAYOUT; if (on) sheet = Sheet.NONE }) { sheet = Sheet.NONE }
        Sheet.SYNC -> SyncSheet(engine, ui, settings, requestMic) { sheet = Sheet.NONE }
        Sheet.SETTINGS -> SettingsSheet(engine, ui, settings, requestMic, openSync = { sheet = Sheet.SYNC }, openDiagnostics = { sheet = Sheet.DIAGNOSTICS }) { sheet = Sheet.NONE }
        Sheet.DIAGNOSTICS -> DiagnosticsSheet(engine, shareText) { sheet = Sheet.NONE }
        Sheet.COLLAB -> CollabSheet(engine, ui, settings) { sheet = Sheet.NONE }
        Sheet.NONE -> Unit
    }
    ui.calib?.let { CalibrationDialog(engine, it) }
}

/** Collects the 30 Hz meter flow locally so only the meter recomposes. */
@Composable
private fun MeterHost(engine: StudioEngine, vertical: Boolean, length: Dp) {
    val meter by engine.meter.collectAsState()
    StereoMeter(meter, vertical = vertical, length = length)
}

/** The only controls on screen: layout, camera flip, REC, collab, more. */
@Composable
private fun Dock(engine: StudioEngine, ui: UiState, vertical: Boolean, onLayout: () -> Unit, onCollab: () -> Unit, onMore: () -> Unit, modifier: Modifier) {
    val collabActive = ui.collab.loaded
    if (vertical) {
        Row(modifier.glass(RoundedCornerShape(40.dp)).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            MeterHost(engine, vertical = true, length = 300.dp)
            Column(Modifier.padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                GlassIcon(Icons.Filled.Dashboard, "Layout", onClick = onLayout)
                GlassIcon(Icons.Filled.Cameraswitch, "Cambia camera") { engine.switchCamera() }
                RecButton(ui.rec.recording, ui.rec.finishing, ui.rec.elapsedMs) { engine.toggleRecording() }
                GlassIcon(Icons.Filled.LibraryMusic, "Collab", active = collabActive, onClick = onCollab)
                GlassIcon(Icons.Filled.MoreHoriz, "Opzioni", onClick = onMore)
            }
        }
    } else {
        Column(modifier.glass(RoundedCornerShape(40.dp)).padding(horizontal = 14.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            MeterHost(engine, vertical = false, length = 250.dp)
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                GlassIcon(Icons.Filled.Dashboard, "Layout", onClick = onLayout)
                GlassIcon(Icons.Filled.Cameraswitch, "Cambia camera") { engine.switchCamera() }
                RecButton(ui.rec.recording, ui.rec.finishing, ui.rec.elapsedMs) { engine.toggleRecording() }
                GlassIcon(Icons.Filled.LibraryMusic, "Collab", active = collabActive, onClick = onCollab)
                GlassIcon(Icons.Filled.MoreHoriz, "Opzioni", onClick = onMore)
            }
        }
    }
}

/** Status (tap = connection), recording time, collab progress, and only the warnings that matter. */
@Composable
private fun TopBar(ui: UiState, controlAllowed: Boolean, mode: TouchMode, setMode: (TouchMode) -> Unit, onConnection: () -> Unit, onCollab: () -> Unit, modifier: Modifier) {
    val c = ui.conn
    Column(modifier) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(onClick = onConnection) {
                Dot(phaseColor(c.phase))
                Text(
                    when (c.phase) {
                        ConnPhase.STREAMING -> c.model ?: "MPC"
                        ConnPhase.IDLE -> "Connetti MPC"
                        ConnPhase.CONNECTING -> "Connessione…"
                        ConnPhase.RETRYING -> "Riconnessione…"
                        ConnPhase.FAILED -> "Non connessa"
                    },
                    fontSize = 14.sp, color = Palette.text, maxLines = 1,
                )
            }
            Box(Modifier.weight(1f))
            if (ui.collab.playing && ui.collab.positionMs != null && ui.collab.positionMs >= 0) {
                Pill(onClick = onCollab) {
                    Icon(Icons.Filled.LibraryMusic, null, tint = Palette.aqua, modifier = Modifier.size(16.dp))
                    Text("${formatShort(ui.collab.positionMs)} / ${formatShort(ui.collab.durationMs)}", fontSize = 13.sp, color = Palette.text, fontFamily = FontFamily.Monospace)
                }
            }
            if (ui.rec.recording && ui.rec.elapsedMs >= 0) {
                Pill {
                    Dot(Palette.red)
                    Text(formatTime(ui.rec.elapsedMs), fontSize = 14.sp, color = Palette.text, fontFamily = FontFamily.Monospace)
                }
            }
            if (controlAllowed && c.controlAvailable) {
                GlassIcon(Icons.Filled.TouchApp, "Controllo MPC", active = mode == TouchMode.CONTROL, size = 40.dp) {
                    setMode(if (mode == TouchMode.CONTROL) TouchMode.LAYOUT else TouchMode.CONTROL)
                }
            }
        }
        val warnings = buildList {
            ui.cam.error?.let { add(it) }
            ui.rec.error?.let { add(it) }
            if (ui.thermal >= 3) add("Telefono caldo")
            if (ui.rec.recording && ui.rec.freeBytes in 1 until 2L * 1024 * 1024 * 1024) add("Spazio: ${ui.rec.freeBytes / (1024 * 1024)} MB")
            if (ui.rec.recording && (c.audioGaps > 0 || ui.cam.drops > 0)) add("Perdite: audio ${c.audioGaps} · frame ${ui.cam.drops}")
        }
        if (warnings.isNotEmpty()) {
            Row(Modifier.padding(top = 8.dp)) { Pill { Dot(Palette.amber, 6.dp); Text(warnings.joinToString(" · "), fontSize = 12.sp, color = Palette.amber, maxLines = 2) } }
        }
    }
}

@Composable
private fun PreviewSurface(engine: StudioEngine) {
    AndroidView(factory = { ctx ->
        SurfaceView(ctx).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) {}
                override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) { engine.setPreviewSurface(h.surface, width, height) }
                override fun surfaceDestroyed(h: SurfaceHolder) { engine.setPreviewSurface(null, 0, 0) }
            })
        }
    }, modifier = Modifier.fillMaxSize())
}

/** Touch editing of the composition directly on the preview (the app's UI is never recorded). */
@Composable
private fun GestureLayer(engine: StudioEngine, comp: Composition, mode: TouchMode) {
    val compState = rememberUpdatedState(comp)
    val modeState = rememberUpdatedState(mode)
    Box(Modifier.fillMaxSize().pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val (ow, oh) = engine.outputSize()
            val vw = size.width.toFloat(); val vh = size.height.toFloat()
            val a = ow.toFloat() / oh
            var rw = vw; var rh = vw / a
            if (rh > vh) { rh = vh; rw = vh * a }
            val rx = (vw - rw) / 2; val ry = (vh - rh) / 2
            fun norm(p: Offset) = Offset((p.x - rx) / rw, (p.y - ry) / rh)
            val (cam, mpc) = engine.sourceSizes()
            val start = compState.value
            val layers = start.layers(ow, oh, cam.first, cam.second, mpc.first, mpc.second)
            val n0 = norm(down.position)
            val hit: Layer? = layers.lastOrNull { n0.x in it.dest.l..it.dest.r && n0.y in it.dest.t..it.dest.b }
            val m = modeState.value
            if (m == TouchMode.CONTROL && hit?.source == Source.MPC) {
                fun upright(p: Offset): Offset {
                    val n = norm(p)
                    val lu = (n.x - hit.dest.l) / hit.dest.w; val lv = (n.y - hit.dest.t) / hit.dest.h
                    return Offset(hit.src.l + lu * hit.src.w, hit.src.t + lv * hit.src.h)
                }
                upright(down.position).let { engine.mpcPointer(0, it.x, it.y) }
                var last = down.position
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull() ?: break
                    if (!ch.pressed) { upright(last).let { engine.mpcPointer(2, it.x, it.y) }; break }
                    if (ch.positionChanged()) { last = ch.position; upright(last).let { engine.mpcPointer(1, it.x, it.y) }; ch.consume() }
                }
                return@awaitEachGesture
            }
            var c = start
            while (true) {
                val ev = awaitPointerEvent()
                if (ev.changes.none { it.pressed }) break
                val zoom = ev.calculateZoom()
                val pan = ev.calculatePan()
                val dx = pan.x / rw; val dy = pan.y / rh
                c = when {
                    hit == null -> c
                    m == TouchMode.CROP -> {
                        val lw = hit.dest.w * rw; val lh = hit.dest.h * rh
                        if (hit.source == Source.MPC) c.copy(mpcCrop = Composition.adjustCrop(c.mpcCrop, zoom, pan.x / lw, pan.y / lh))
                        else c.copy(cameraCrop = Composition.adjustCrop(c.cameraCrop, zoom, pan.x / lw, pan.y / lh))
                    }
                    hit.isPip && hit.source == Source.MPC -> c.copy(mpcPip = c.mpcPip.copy(cx = c.mpcPip.cx + dx, cy = c.mpcPip.cy + dy, width = (c.mpcPip.width * zoom).coerceIn(0.15f, 1f)))
                    hit.isPip && hit.source == Source.CAMERA -> c.copy(cameraPip = c.cameraPip.copy(cx = c.cameraPip.cx + dx, cy = c.cameraPip.cy + dy, width = (c.cameraPip.width * zoom).coerceIn(0.15f, 1f)))
                    c.preset == LayoutPreset.SPLIT_TOP_BOTTOM -> c.copy(splitRatio = (c.splitRatio + dy).coerceIn(0.2f, 0.8f))
                    c.preset == LayoutPreset.SPLIT_LEFT_RIGHT -> c.copy(splitRatio = (c.splitRatio + dx).coerceIn(0.2f, 0.8f))
                    else -> c
                }
                if (c != compState.value) engine.setCompositionLive(c)
                ev.changes.forEach { if (it.positionChanged()) it.consume() }
            }
            engine.setComposition(c)
        }
    })
}

fun formatShort(ms: Long): String { val s = (ms / 1000).coerceAtLeast(0); return "%d:%02d".format(s / 60, s % 60) }

/** The collaboration's own video, as a guide while playing along. Screen only: never recorded. */
@Composable
private fun CollabVideoOverlay(engine: StudioEngine, aspect: Float, modifier: Modifier) {
    Box(modifier.fillMaxWidth(0.34f).aspectRatio(aspect)) {
        AndroidView(factory = { ctx ->
            SurfaceView(ctx).apply {
                setZOrderMediaOverlay(true)
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(h: SurfaceHolder) { engine.setCollabSurface(h.surface) }
                    override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) { engine.setCollabSurface(h.surface) }
                    override fun surfaceDestroyed(h: SurfaceHolder) { engine.setCollabSurface(null) }
                })
            }
        }, modifier = Modifier.fillMaxSize())
    }
}
