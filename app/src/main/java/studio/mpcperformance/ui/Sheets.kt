package studio.mpcperformance.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import studio.mpcperformance.core.layout.LayoutPreset
import studio.mpcperformance.core.layout.NRect
import studio.mpcperformance.core.layout.OutputAspect
import studio.mpcperformance.engine.CalibUi
import studio.mpcperformance.engine.ConnPhase
import studio.mpcperformance.engine.StudioEngine
import studio.mpcperformance.engine.UiState
import studio.mpcperformance.record.CodecCaps
import studio.mpcperformance.record.MicMode
import studio.mpcperformance.util.Resolution
import studio.mpcperformance.util.StudioSettings
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StudioSheet(onDismiss: () -> Unit, title: String, content: @Composable () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Palette.sheet,
        scrimColor = Color(0x99000000),
        shape = RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp),
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 22.dp).padding(bottom = 30.dp)) {
            Text(title, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Palette.text)
            content()
        }
    }
}

@Composable
private fun SwitchRow(title: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = if (enabled) Palette.text else Palette.dim, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Switch(
            checked = checked, onCheckedChange = onChange, enabled = enabled,
            colors = SwitchDefaults.colors(checkedTrackColor = Palette.aqua, checkedThumbColor = Color(0xFF00201A), uncheckedTrackColor = Color(0x22FFFFFF), uncheckedBorderColor = Color(0x33FFFFFF), uncheckedThumbColor = Palette.dim),
        )
    }
}

@Composable
private fun GlassSlider(value: Float, onChange: (Float) -> Unit, range: ClosedFloatingPointRange<Float> = 0f..1f, enabled: Boolean = true, modifier: Modifier = Modifier.fillMaxWidth()) =
    Slider(value, onChange, modifier, enabled = enabled, valueRange = range,
        colors = SliderDefaults.colors(thumbColor = Palette.text, activeTrackColor = Palette.aqua, inactiveTrackColor = Color(0x22FFFFFF)))

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Palette.aqua, unfocusedBorderColor = Color(0x33FFFFFF), focusedLabelColor = Palette.aqua,
    unfocusedLabelColor = Palette.dim, cursorColor = Palette.aqua, focusedContainerColor = Color(0x10FFFFFF), unfocusedContainerColor = Color(0x0AFFFFFF),
)

// ---------------------------------------------------------------------------------------------------

@Composable
fun ConnectionSheet(engine: StudioEngine, ui: UiState, s: StudioSettings, onDismiss: () -> Unit) {
    var host by remember { mutableStateOf(s.host) }
    var port by remember { mutableStateOf(s.port.toString()) }
    var pw by remember { mutableStateOf(engine.savedPassword()) }
    var show by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    val c = ui.conn
    StudioSheet(onDismiss, "MPC") {
        Gap(6.dp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Dot(phaseColor(c.phase))
            Text("  " + if (c.phase == ConnPhase.STREAMING) listOfNotNull(c.model, c.rttMs?.let { "%.0f ms".format(it) }).joinToString(" · ") else c.text,
                color = Palette.dim, fontSize = 14.sp, maxLines = 2)
        }
        if (c.phase == ConnPhase.STREAMING) c.audio?.let { Gap(4.dp); Text(it, color = Palette.dim, fontSize = 12.sp) }
        Gap(14.dp)
        OutlinedTextField(host, { host = it }, label = { Text("Indirizzo IP") }, singleLine = true, shape = RoundedCornerShape(18.dp), colors = fieldColors(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
        Gap(10.dp)
        OutlinedTextField(pw, { pw = it }, label = { Text("Password Remote Screen") }, singleLine = true, shape = RoundedCornerShape(18.dp), colors = fieldColors(),
            visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = { TextButton({ show = !show }) { Text(if (show) "Nascondi" else "Mostra", color = Palette.aqua, fontSize = 12.sp) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
        Gap(16.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GlowButton(if (c.phase == ConnPhase.IDLE || c.phase == ConnPhase.FAILED) "Connetti" else "Riconnetti", Modifier.weight(1f), enabled = host.isNotBlank()) {
                engine.connect(host, port.toIntOrNull() ?: 7447, pw)
            }
            GlassButton(if (ui.scan.scanning) "Ricerca…" else "Cerca", enabled = !ui.scan.scanning) { engine.scanLan() }
        }
        ui.scan.found.forEach { h ->
            Row(Modifier.fillMaxWidth().padding(top = 10.dp).glass(RoundedCornerShape(16.dp)).clickable { host = h }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Dot(Palette.aqua); Text("   MPC trovata · $h", color = Palette.text, fontSize = 14.sp)
            }
        }
        if (c.phase != ConnPhase.IDLE) { Gap(6.dp); TextButton({ engine.disconnect() }) { Text("Disconnetti", color = Palette.dim) } }
        Expandable("Come si attiva sulla MPC", help, { help = !help }) {
            Hint("Preferences → Enhancements → Remote Screen e Share Audio. IP e password sono nella stessa pagina. Telefono e MPC sulla stessa rete (anche l'hotspot del telefono). Usa solo reti fidate: il flusso non è cifrato.")
        }
        Expandable("Avanzate", advanced, { advanced = !advanced }) {
            OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Porta") }, singleLine = true, shape = RoundedCornerShape(18.dp), colors = fieldColors(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.width(140.dp))
            Gap()
            SwitchRow("Ricorda password", s.rememberPassword) { v -> engine.updateSettings { it.copy(rememberPassword = v) } }
            SwitchRow("Riconnessione automatica", s.autoReconnect) { v -> engine.updateSettings { it.copy(autoReconnect = v) } }
        }
    }
}

@Composable
fun LayoutSheet(engine: StudioEngine, s: StudioSettings, cropMode: Boolean, setCropMode: (Boolean) -> Unit, onDismiss: () -> Unit) {
    val comp = s.composition
    StudioSheet(onDismiss, "Layout") {
        Gap(14.dp)
        for (row in LayoutPreset.entries.chunked(3)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (p in row) LayoutTile(p, p == comp.preset, Modifier.weight(1f)) { engine.setComposition(comp.copy(preset = p)) }
            }
            Gap(10.dp)
        }
        Gap(6.dp)
        Segmented(OutputAspect.entries.map { it to it.label }, comp.aspect) { a -> engine.updateSettings { it.copy(aspect = a, composition = it.composition.copy(aspect = a)) } }
        if (comp.preset == LayoutPreset.SPLIT_TOP_BOTTOM || comp.preset == LayoutPreset.SPLIT_LEFT_RIGHT) {
            Gap(6.dp)
            SwitchRow("Inverti", comp.splitSwap) { v -> engine.setComposition(comp.copy(splitSwap = v)) }
        }
        Gap(12.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GlassButton(if (cropMode) "Fine ritaglio" else "Ritaglia", Modifier.weight(1f)) { setCropMode(!cropMode) }
            GlassButton("Ripristina", Modifier.weight(1f)) { engine.setComposition(comp.copy(mpcCrop = NRect.FULL, cameraCrop = NRect.FULL)) }
        }
        Gap(10.dp)
        Hint("Sull'anteprima: trascina per spostare, pizzica per ridimensionare.")
    }
}

@Composable
private fun LayoutTile(p: LayoutPreset, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier.glass(shape, strong = selected).let { if (selected) it.border(1.5.dp, Palette.accentBrush, shape) else it }.clickable { onClick() }.padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(0.75f).clip(RoundedCornerShape(10.dp)).background(Color(0x33000000))) {
            val cam = Color(0x55FFFFFF)
            val mpc = Brush.linearGradient(listOf(Palette.aqua, Palette.blue))
            val r = RoundedCornerShape(4.dp)
            when (p) {
                LayoutPreset.CAMERA_WITH_MPC_PIP -> { Box(Modifier.matchParentSize().background(cam)); Box(Modifier.align(Alignment.TopEnd).padding(5.dp).width(28.dp).height(18.dp).clip(r).background(mpc)) }
                LayoutPreset.MPC_WITH_CAMERA_PIP -> { Box(Modifier.align(Alignment.Center).fillMaxWidth().aspectRatio(1.6f).background(mpc)); Box(Modifier.align(Alignment.BottomEnd).padding(5.dp).width(16.dp).height(22.dp).clip(r).background(cam)) }
                LayoutPreset.SPLIT_TOP_BOTTOM -> Column(Modifier.matchParentSize()) { Box(Modifier.weight(1f).fillMaxWidth().background(cam)); Box(Modifier.weight(1f).fillMaxWidth().background(mpc)) }
                LayoutPreset.SPLIT_LEFT_RIGHT -> Row(Modifier.matchParentSize()) { Box(Modifier.weight(1f).fillMaxHeight().background(cam)); Box(Modifier.weight(1f).fillMaxHeight().background(mpc)) }
                LayoutPreset.CAMERA_ONLY -> Box(Modifier.matchParentSize().background(cam))
                LayoutPreset.MPC_ONLY -> Box(Modifier.align(Alignment.Center).fillMaxWidth().aspectRatio(1.6f).background(mpc))
            }
        }
    }
}

@Composable
fun SyncSheet(engine: StudioEngine, ui: UiState, s: StudioSettings, requestMic: ((Boolean) -> Unit) -> Unit, onDismiss: () -> Unit) {
    val sy = ui.sync
    var details by remember { mutableStateOf(false) }
    StudioSheet(onDismiss, "Sincronizzazione") {
        Gap(10.dp)
        KeyValue("Audio MPC", "%.0f ms%s".format(sy.audioLatencyMs, if (sy.audioCalibrated) " ✓" else ""))
        KeyValue("Display MPC", "%.0f ms%s".format(sy.screenLatencyMs, if (sy.screenCalibrated) " ✓" else ""))
        Gap(14.dp)
        GlowButton("Calibra con i pad", Modifier.fillMaxWidth(), enabled = ui.conn.audioActive) {
            requestMic { ok -> if (ok) engine.startCalibration() else engine.message("Serve il microfono per la calibrazione") }
        }
        if (!ui.conn.audioActive) { Gap(6.dp); Hint("Serve l'audio della MPC (Share Audio).") }
        SectionTitle("Regolazione fine")
        TrimRow("Audio", s.audioTrimMs) { v -> engine.updateSettings { it.copy(audioTrimMs = v) } }
        TrimRow("Display MPC", s.screenTrimMs) { v -> engine.updateSettings { it.copy(screenTrimMs = v) } }
        Hint("+ = più tardi, − = prima.")
        Expandable("Dettagli", details, { details = !details }) {
            ui.conn.driftPpm?.let { KeyValue("Deriva clock MPC", "%+.1f ppm".format(it)) }
            ui.conn.jitterMs?.let { KeyValue("Jitter rete", "%.1f ms".format(it)) }
            KeyValue("Ritardo camera", "%.0f ms".format(ui.cam.latencyMs))
            KeyValue("Buffer sync", "${sy.ringDepth}/${sy.ringCapacity}")
            Gap()
            TextButton({ engine.resetCalibration() }) { Text("Torna alla stima automatica", color = Palette.aqua) }
        }
    }
}

@Composable
private fun TrimRow(title: String, value: Float, onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Palette.text, fontSize = 14.sp, modifier = Modifier.width(96.dp))
        TextButton({ onChange(value - 1) }) { Text("−", color = Palette.aqua, fontSize = 18.sp) }
        GlassSlider(value, { onChange(it.roundToInt().toFloat()) }, -250f..250f, modifier = Modifier.weight(1f))
        TextButton({ onChange(value + 1) }) { Text("+", color = Palette.aqua, fontSize = 18.sp) }
        Text("%+d".format(value.roundToInt()), color = Palette.aqua, fontFamily = FontFamily.Monospace, fontSize = 13.sp, modifier = Modifier.width(44.dp))
    }
}

@Composable
fun CalibrationDialog(engine: StudioEngine, c: CalibUi) {
    AlertDialog(
        onDismissRequest = { if (!c.running) engine.dismissCalibration() },
        containerColor = Palette.sheet, shape = RoundedCornerShape(28.dp),
        title = { Text(if (c.running) "Colpisci un pad · ${c.remainingS}" else "Calibrazione", color = Palette.text) },
        text = {
            Column {
                if (c.running) {
                    Hint("8–10 colpi, uno al secondo, telefono vicino alla MPC, schermata dei pad visibile.")
                    Gap()
                    KeyValue("Microfono", "${c.micHits}")
                    KeyValue("Audio MPC", "${c.mpcHits}")
                    KeyValue("Schermo", "${c.screenUpdates}")
                } else {
                    val r = c.result
                    if (r == null) Text("Nessun risultato", color = Palette.dim)
                    else {
                        KeyValue("Audio", r.audioLatencyNs?.let { "%.0f ms ±%.0f".format(it / 1e6, r.audioSpreadMs ?: 0.0) } ?: "—")
                        KeyValue("Display", r.screenLatencyNs?.let { "%.0f ms ±%.0f".format(it / 1e6, r.screenSpreadMs ?: 0.0) } ?: "—")
                        r.notes.forEach { Gap(4.dp); Hint(it) }
                    }
                }
                c.error?.let { Gap(); Text(it, color = Palette.red, fontSize = 13.sp) }
            }
        },
        confirmButton = {
            if (!c.running && c.result != null && (c.result.audioLatencyNs != null || c.result.screenLatencyNs != null)) GlowButton("Applica") { engine.applyCalibration(c.result) }
        },
        dismissButton = { if (!c.running) TextButton({ engine.dismissCalibration() }) { Text("Chiudi", color = Palette.dim) } },
    )
}

@Composable
fun SettingsSheet(engine: StudioEngine, ui: UiState, s: StudioSettings, requestMic: ((Boolean) -> Unit) -> Unit, openSync: () -> Unit, openDiagnostics: () -> Unit, onDismiss: () -> Unit) {
    val rec = ui.rec.recording
    var advanced by remember { mutableStateOf(false) }
    StudioSheet(onDismiss, "Opzioni") {
        Gap(4.dp)
        Text(ui.outputLabel, color = Palette.dim, fontSize = 13.sp)
        SectionTitle("Video")
        val uhdOk = CodecCaps.supports(3840, 2160, 30)
        Segmented(Resolution.entries.map { it to it.label }, s.resolution, enabled = { !rec && (it == Resolution.FHD || uhdOk) }) { r -> engine.updateSettings { it.copy(resolution = r) } }
        Gap()
        Segmented(listOf(30 to "30 fps", 60 to "60 fps"), s.fps, enabled = { !rec }) { f -> engine.updateSettings { it.copy(fps = f) } }
        SectionTitle("Audio")
        SwitchRow("Ascolta la MPC dal telefono", s.monitor) { v -> engine.updateSettings { it.copy(monitor = v) } }
        if (s.monitor) GlassSlider(s.monitorVolume, { v -> engine.updateSettings { it.copy(monitorVolume = v) } })
        Gap(4.dp)
        Text("Microfono", color = Palette.text, fontSize = 15.sp)
        Gap(6.dp)
        Segmented(listOf(MicMode.OFF to "Spento", MicMode.SEPARATE to "File a parte", MicMode.MIX to "Nel video"), s.micMode, enabled = { !rec }) { m ->
            if (m == MicMode.OFF) engine.updateSettings { it.copy(micMode = m) } else requestMic { ok -> if (ok) engine.updateSettings { it.copy(micMode = m) } }
        }
        if (s.micMode == MicMode.MIX) GlassSlider(s.micGain, { v -> engine.updateSettings { it.copy(micGain = v) } }, 0f..2f, enabled = !rec)
        Gap(14.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GlassButton("Sincronizzazione", Modifier.weight(1f), onClick = openSync)
            GlassButton("Diagnostica", Modifier.weight(1f), onClick = openDiagnostics)
        }
        Gap(6.dp)
        Expandable("Avanzate", advanced, { advanced = !advanced }) {
            SwitchRow("Basso consumo", s.lowPower) { v -> engine.updateSettings { it.copy(lowPower = v) } }
            SwitchRow("Salva anche la sola camera", s.separateCamera, enabled = !rec) { v -> engine.updateSettings { it.copy(separateCamera = v) } }
            SwitchRow("Salva anche il solo display", s.separateScreen, enabled = !rec) { v -> engine.updateSettings { it.copy(separateScreen = v) } }
            SwitchRow("Audio MPC anche in WAV", s.saveWav, enabled = !rec) { v -> engine.updateSettings { it.copy(saveWav = v) } }
            SwitchRow("Specchia camera", s.mirrorCamera) { v -> engine.updateSettings { it.copy(mirrorCamera = v) } }
            SwitchRow("Blocca esposizione", s.lockExposure) { v -> engine.updateSettings { it.copy(lockExposure = v) } }
            SwitchRow("Stabilizzazione", s.stabilization) { v -> engine.updateSettings { it.copy(stabilization = v) } }
            if (ui.cam.zoomMax > 1f) {
                Text("Zoom ${"%.1f".format(s.zoom)}×", color = Palette.text, fontSize = 14.sp)
                GlassSlider(s.zoom, { v -> engine.updateSettings { it.copy(zoom = v) } }, 1f..ui.cam.zoomMax.coerceAtMost(10f))
            }
            Text("Rotazione camera", color = Palette.text, fontSize = 14.sp)
            Gap(6.dp)
            Segmented(listOf(0 to "0°", 1 to "90°", 2 to "180°", 3 to "270°"), s.rotationFix) { q -> engine.updateSettings { it.copy(rotationFix = q) } }
            Gap(6.dp)
            SwitchRow("Schermo MPC senza JPEG", s.losslessScreen) { v -> engine.updateSettings { it.copy(losslessScreen = v) } }
            SwitchRow("Consenti audio compresso", s.allowCompressedAudio) { v -> engine.updateSettings { it.copy(allowCompressedAudio = v) } }
            SwitchRow("Controllo remoto della MPC", s.allowRemoteControl) { v -> engine.setRemoteControlAllowed(v) }
        }
    }
}

@Composable
fun DiagnosticsSheet(engine: StudioEngine, shareText: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(engine.diagnostics()) }
    StudioSheet(onDismiss, "Diagnostica") {
        Gap(12.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GlowButton("Condividi", Modifier.weight(1f)) { shareText(text) }
            GlassButton("Aggiorna") { text = engine.diagnostics() }
        }
        Gap(12.dp)
        Text(text, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = Palette.text, lineHeight = 13.sp,
            modifier = Modifier.fillMaxWidth().glass(RoundedCornerShape(16.dp)).padding(12.dp))
    }
}

@Composable
fun CollabSheet(engine: StudioEngine, ui: UiState, s: StudioSettings, onDismiss: () -> Unit) {
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null) engine.loadCollab(uri) }
    val browse = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> if (uri != null) engine.loadCollab(uri) }
    val c = ui.collab
    val rec = ui.rec.recording
    var advanced by remember { mutableStateOf(false) }
    StudioSheet(onDismiss, "Collab") {
        Gap(6.dp)
        Hint("Importa il video, premi REC e suona: il file salvato contiene solo la tua parte, già allineata all'inizio della collab.")
        Gap(14.dp)
        if (!c.loaded) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GlowButton("Scegli video", Modifier.weight(1f), enabled = !rec && c.loadingProgress == null) {
                    pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                }
                GlassButton("File", enabled = !rec) { browse.launch("video/*") }
            }
        }
        c.loadingProgress?.let { Gap(); Text("Lettura… ${(it * 100).toInt()}%", color = Palette.dim, fontSize = 13.sp) }
        c.error?.let { Gap(); Text(it, color = Palette.red, fontSize = 13.sp) }
        if (c.loaded) {
            Row(Modifier.fillMaxWidth().glass(RoundedCornerShape(18.dp)).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(c.name ?: "", color = Palette.text, fontSize = 15.sp, maxLines = 1)
                    Text(formatShort(c.durationMs), color = Palette.dim, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                }
                TextButton({ engine.clearCollab() }, enabled = !rec) { Text("Rimuovi", color = Palette.dim) }
            }
            c.notes.forEach { Gap(4.dp); Hint(it) }
            Gap(12.dp)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GlassButton(if (c.playing && c.practice) "Stop" else "Prova ascolto", Modifier.weight(1f), enabled = !rec) { engine.toggleCollabPractice() }
                GlassButton("Cambia", enabled = !rec) { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }
            }
            SectionTitle("In cuffia")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Collab", color = Palette.text, fontSize = 14.sp, modifier = Modifier.width(64.dp))
                GlassSlider(s.collabVolume, { v -> engine.updateSettings { it.copy(collabVolume = v) } }, modifier = Modifier.weight(1f))
            }
            SwitchRow("Senti anche la MPC (con ritardo)", s.collabMonitorMpc) { v -> engine.updateSettings { it.copy(collabMonitorMpc = v) } }
            if (!s.collabMonitorMpc) Hint("Per suonare a tempo ascolta la MPC dalla sua uscita cuffie: unisci MPC e telefono con un mini mixer per cuffie o un cavo combinatore.")
            if (s.collabMonitorMpc) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("MPC", color = Palette.text, fontSize = 14.sp, modifier = Modifier.width(64.dp))
                    GlassSlider(s.collabMpcVolume, { v -> engine.updateSettings { it.copy(collabMpcVolume = v) } }, modifier = Modifier.weight(1f))
                }
                Hint(c.mpcEarMs?.let { "Ritardo MPC in cuffia ≈ %.0f ms (Wi-Fi): utile per controllare, non per suonare.".format(it) }
                    ?: "Arriva via Wi-Fi con qualche decina di ms di ritardo: utile per controllare, non per suonare.")
            }
            SectionTitle("Conto alla rovescia")
            Segmented(listOf(2 to "2 s", 3 to "3 s", 5 to "5 s", 8 to "8 s"), s.collabCountdownS, enabled = { !rec }) { v -> engine.updateSettings { it.copy(collabCountdownS = v) } }
            Gap(8.dp)
            SwitchRow("Stop automatico a fine collab", s.collabAutoStop) { v -> engine.updateSettings { it.copy(collabAutoStop = v) } }
            SwitchRow("Mostra l'originale nell'anteprima", s.collabShowVideo) { v -> engine.updateSettings { it.copy(collabShowVideo = v) } }
            Expandable("Allineamento", advanced, { advanced = !advanced }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ engine.updateSettings { it.copy(collabTrimMs = it.collabTrimMs - 5) } }, enabled = !rec) { Text("−5", color = Palette.aqua) }
                    GlassSlider(s.collabTrimMs, { v -> engine.updateSettings { it.copy(collabTrimMs = v.roundToInt().toFloat()) } }, -200f..200f, enabled = !rec, modifier = Modifier.weight(1f))
                    TextButton({ engine.updateSettings { it.copy(collabTrimMs = it.collabTrimMs + 5) } }, enabled = !rec) { Text("+5", color = Palette.aqua) }
                    Text("%+d".format(s.collabTrimMs.roundToInt()), color = Palette.aqua, fontFamily = FontFamily.Monospace, fontSize = 13.sp, modifier = Modifier.width(44.dp))
                }
                Hint("Lascia 0. Correggi solo se nella collab pubblicata la tua parte risulta sfasata (+ = più tardi).")
            }
            Gap(6.dp)
            Hint("Cuffie con filo o USB-C consigliate.")
        }
    }
}
