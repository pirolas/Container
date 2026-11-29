package studio.mpcperformance.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Palette.panelSolid) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text(title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Palette.text)
            content()
        }
    }
}

@Composable
private fun SwitchRow(title: String, checked: Boolean, subtitle: String? = null, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (enabled) Palette.text else Palette.dim, fontSize = 15.sp)
            subtitle?.let { Hint(it) }
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> Choice(options: List<Pair<T, String>>, selected: T, enabledFor: (T) -> Boolean = { true }, onSelect: (T) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((v, label) in options) FilterChip(selected = v == selected, onClick = { onSelect(v) }, label = { Text(label) }, enabled = enabledFor(v))
    }
}

// ---------------------------------------------------------------------------------------------------

@Composable
fun ConnectionSheet(engine: StudioEngine, ui: UiState, s: StudioSettings, onDismiss: () -> Unit) {
    var host by remember { mutableStateOf(s.host) }
    var port by remember { mutableStateOf(s.port.toString()) }
    var pw by remember { mutableStateOf(engine.savedPassword()) }
    var show by remember { mutableStateOf(false) }
    val c = ui.conn
    StudioSheet(onDismiss, "Connessione MPC") {
        Gap()
        Row(verticalAlignment = Alignment.CenterVertically) { Dot(phaseColor(c.phase)); Text("  ${c.text}", color = Palette.text, fontSize = 14.sp) }
        if (c.phase == ConnPhase.STREAMING) {
            Gap()
            c.model?.let { KeyValue("Dispositivo", it) }
            c.firmware?.let { KeyValue("Firmware", it) }
            c.screen?.let { KeyValue("Schermo", "$it px · ${"%.0f".format(c.screenFps)} fps") }
            KeyValue("Audio", c.audio ?: if (c.audioAvailable) "in attesa…" else "non condiviso (attiva Share Audio)")
            c.rttMs?.let { KeyValue("Latenza rete (RTT)", "%.1f ms".format(it)) }
            KeyValue("Dati ricevuti", "%.1f Mb/s".format(c.mbps))
        }
        SectionTitle("Indirizzo")
        OutlinedTextField(host, { host = it }, label = { Text("IP della MPC (es. 192.168.1.23)") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
        Gap()
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(pw, { pw = it }, label = { Text("Password Remote Screen") }, singleLine = true,
                visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.weight(1f))
            OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Porta") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.width(96.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton({ show = !show }) { Text(if (show) "Nascondi password" else "Mostra password") }
            Box(Modifier.weight(1f))
            Text("Ricorda", color = Palette.dim, fontSize = 13.sp)
            Switch(s.rememberPassword, { v -> engine.updateSettings { it.copy(rememberPassword = v) } })
        }
        Gap()
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = { engine.connect(host, port.toIntOrNull() ?: 7447, pw) }, enabled = host.isNotBlank()) { Text(if (c.phase == ConnPhase.IDLE) "Connetti" else "Riconnetti") }
            if (c.phase != ConnPhase.IDLE) OutlinedButton(onClick = { engine.disconnect() }) { Text("Disconnetti") }
            OutlinedButton(onClick = { engine.scanLan() }, enabled = !ui.scan.scanning) { Text(if (ui.scan.scanning) "Ricerca…" else "Cerca MPC") }
        }
        if (ui.scan.networks.isNotEmpty() || ui.scan.found.isNotEmpty()) {
            SectionTitle("Ricerca nella rete locale")
            ui.scan.networks.forEach { Hint(it) }
            ui.scan.found.forEach { h ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { host = h }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Dot(Palette.green); Text("  MPC Remote Screen su $h", color = Palette.text)
                }
            }
        }
        SectionTitle("Come attivarlo sulla MPC")
        Hint("1. Preferences → Enhancements: attiva Enhancements, poi Remote Screen.\n2. Attiva Share Audio per ricevere l'uscita principale. Lascia Allow Remote Control spento se non ti serve.\n3. L'indirizzo IP compare nell'overlay di Remote Screen o in Preferences → Wi-Fi (Shift + Info). La password è nel campo Password della stessa pagina.\n4. Telefono e MPC sulla stessa rete fidata. Con l'hotspot del telefono: collega la MPC all'hotspot e usa \"Cerca MPC\".\nIl flusso Remote Screen non è cifrato: non usarlo su reti pubbliche.")
        SectionTitle("Opzioni")
        SwitchRow("Riconnessione automatica", s.autoReconnect) { v -> engine.updateSettings { it.copy(autoReconnect = v) } }
    }
}

@Composable
fun LayoutSheet(engine: StudioEngine, s: StudioSettings, onDismiss: () -> Unit) {
    val comp = s.composition
    StudioSheet(onDismiss, "Layout") {
        SectionTitle("Composizione")
        val presets = LayoutPreset.entries
        for (row in presets.chunked(3)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (p in row) LayoutTile(p, p == comp.preset, Modifier.weight(1f)) { engine.setComposition(comp.copy(preset = p)) }
            }
            Gap(10.dp)
        }
        SectionTitle("Formato del video")
        Choice(OutputAspect.entries.map { it to it.label }, comp.aspect) { a -> engine.updateSettings { it.copy(aspect = a, composition = it.composition.copy(aspect = a)) } }
        if (comp.preset == LayoutPreset.SPLIT_TOP_BOTTOM || comp.preset == LayoutPreset.SPLIT_LEFT_RIGHT) {
            SwitchRow("Inverti posizioni", comp.splitSwap) { v -> engine.setComposition(comp.copy(splitSwap = v)) }
        }
        SectionTitle("Ritaglio")
        Hint("Sull'anteprima: trascina per spostare l'overlay, pizzica per ridimensionarlo. Con \"Ritaglio\" attivo, pizzica e trascina dentro un'immagine per ritagliarla.")
        Gap()
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton({ engine.setComposition(comp.copy(mpcCrop = NRect.FULL)) }) { Text("Ripristina ritaglio MPC") }
            OutlinedButton({ engine.setComposition(comp.copy(cameraCrop = NRect.FULL)) }) { Text("Ripristina ritaglio camera") }
        }
    }
}

@Composable
private fun LayoutTile(p: LayoutPreset, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.clip(RoundedCornerShape(12.dp)).border(1.5.dp, if (selected) Palette.accent else Palette.line, RoundedCornerShape(12.dp)).clickable { onClick() }.padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().aspectRatio(0.75f).clip(RoundedCornerShape(6.dp)).background(Palette.bg)) {
            val cam = Palette.dim.copy(alpha = 0.55f); val mpc = Palette.accent.copy(alpha = 0.8f)
            when (p) {
                LayoutPreset.CAMERA_WITH_MPC_PIP -> { Box(Modifier.matchParentSize().background(cam)); Box(Modifier.align(Alignment.TopEnd).padding(5.dp).width(30.dp).height(19.dp).background(mpc)) }
                LayoutPreset.MPC_WITH_CAMERA_PIP -> { Box(Modifier.align(Alignment.Center).fillMaxWidth().aspectRatio(1.6f).background(mpc)); Box(Modifier.align(Alignment.BottomEnd).padding(5.dp).width(18.dp).height(24.dp).background(cam)) }
                LayoutPreset.SPLIT_TOP_BOTTOM -> Column(Modifier.matchParentSize()) { Box(Modifier.weight(1f).fillMaxWidth().background(cam)); Box(Modifier.weight(1f).fillMaxWidth().background(mpc)) }
                LayoutPreset.SPLIT_LEFT_RIGHT -> Row(Modifier.matchParentSize()) { Box(Modifier.weight(1f).fillMaxHeight().background(cam)); Box(Modifier.weight(1f).fillMaxHeight().background(mpc)) }
                LayoutPreset.CAMERA_ONLY -> Box(Modifier.matchParentSize().background(cam))
                LayoutPreset.MPC_ONLY -> Box(Modifier.align(Alignment.Center).fillMaxWidth().aspectRatio(1.6f).background(mpc))
            }
        }
        Text(p.label, fontSize = 11.sp, color = if (selected) Palette.accent else Palette.text, modifier = Modifier.padding(top = 6.dp), maxLines = 2)
    }
}


@Composable
fun SyncSheet(engine: StudioEngine, ui: UiState, s: StudioSettings, requestMic: ((Boolean) -> Unit) -> Unit, onDismiss: () -> Unit) {
    val sy = ui.sync
    StudioSheet(onDismiss, "Sincronizzazione") {
        Hint("L'audio della MPC è il clock di riferimento: i campioni non vengono mai ricampionati. Camera e display MPC vengono posizionati sulla stessa linea temporale compensando le latenze qui sotto.")
        SectionTitle("Latenze misurate")
        KeyValue("Audio MPC", "%.1f ms %s".format(sy.audioLatencyMs, if (sy.audioCalibrated) "(calibrata)" else "(stimata)"))
        KeyValue("Display MPC", "%.1f ms %s".format(sy.screenLatencyMs, if (sy.screenCalibrated) "(calibrata)" else "(stimata)"))
        ui.conn.driftPpm?.let { KeyValue("Deriva clock MPC", "%+.1f ppm".format(it)) }
        ui.conn.jitterMs?.let { KeyValue("Jitter di rete (p95)", "%.1f ms".format(it)) }
        KeyValue("Ritardo camera", "%.0f ms · buffer %d/%d".format(ui.cam.latencyMs, sy.ringDepth, sy.ringCapacity))
        Gap()
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = { requestMic { ok -> if (ok) engine.startCalibration() else engine.message("Serve il microfono per la calibrazione") } }, enabled = ui.conn.audioActive) { Text("Calibra con i pad") }
            OutlinedButton(onClick = { engine.resetCalibration() }) { Text("Usa stima automatica") }
        }
        if (!ui.conn.audioActive) Hint("La calibrazione richiede l'audio della MPC (Share Audio attivo).")
        SectionTitle("Regolazione manuale")
        TrimRow("Audio rispetto all'immagine", s.audioTrimMs) { v -> engine.updateSettings { it.copy(audioTrimMs = v) } }
        Hint("Valori positivi ritardano il suono, negativi lo anticipano.")
        TrimRow("Display MPC rispetto alla camera", s.screenTrimMs) { v -> engine.updateSettings { it.copy(screenTrimMs = v) } }
        Hint("Valori positivi ritardano il display MPC. Le regolazioni valgono dalla prossima registrazione; durante la registrazione restano fisse.")
    }
}

@Composable
private fun TrimRow(title: String, value: Float, onChange: (Float) -> Unit) {
    Column(Modifier.padding(top = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = Palette.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text("%+d ms".format(value.roundToInt()), color = Palette.accent, fontFamily = FontFamily.Monospace)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton({ onChange(value - 1) }) { Text("−1") }
            Slider(value, { onChange(it.roundToInt().toFloat()) }, valueRange = -250f..250f, modifier = Modifier.weight(1f))
            TextButton({ onChange(value + 1) }) { Text("+1") }
        }
    }
}

@Composable
fun CalibrationDialog(engine: StudioEngine, c: CalibUi) {
    AlertDialog(
        onDismissRequest = { if (!c.running) engine.dismissCalibration() },
        title = { Text(if (c.running) "Calibrazione: ${c.remainingS} s" else "Risultato calibrazione") },
        text = {
            Column {
                if (c.running) {
                    Text("Colpisci un pad 8–10 volte, circa una volta al secondo, con il telefono vicino alla MPC e in un ambiente silenzioso. Tieni sulla MPC una schermata che mostri i pad che si illuminano.")
                    Gap()
                    KeyValue("Colpi sentiti dal microfono", "${c.micHits}")
                    KeyValue("Colpi nell'audio MPC", "${c.mpcHits}")
                    KeyValue("Aggiornamenti schermo", "${c.screenUpdates}")
                } else {
                    val r = c.result
                    if (r == null) Text("Nessun risultato")
                    else {
                        KeyValue("Colpi abbinati", "${r.matchedHits}")
                        KeyValue("Latenza audio", r.audioLatencyNs?.let { "%.1f ms (±%.1f)".format(it / 1e6, r.audioSpreadMs ?: 0.0) } ?: "non misurata")
                        KeyValue("Latenza display", r.screenLatencyNs?.let { "%.1f ms (±%.1f)".format(it / 1e6, r.screenSpreadMs ?: 0.0) } ?: "non misurata")
                        r.notes.forEach { Hint("• $it") }
                    }
                }
                c.error?.let { Text(it, color = Palette.red) }
            }
        },
        confirmButton = {
            if (!c.running && c.result != null && (c.result.audioLatencyNs != null || c.result.screenLatencyNs != null)) Button({ engine.applyCalibration(c.result) }) { Text("Applica") }
        },
        dismissButton = { if (!c.running) TextButton({ engine.dismissCalibration() }) { Text("Chiudi") } },
    )
}

@Composable
fun SettingsSheet(engine: StudioEngine, ui: UiState, s: StudioSettings, requestMic: ((Boolean) -> Unit) -> Unit, openDiagnostics: () -> Unit, onDismiss: () -> Unit) {
    val rec = ui.rec.recording
    StudioSheet(onDismiss, "Opzioni") {
        if (rec) Hint("Alcune opzioni sono bloccate durante la registrazione.")
        SectionTitle("Video")
        Text("Uscita: ${ui.outputLabel}", color = Palette.dim, fontSize = 13.sp)
        Gap(6.dp)
        val uhdOk = CodecCaps.supports(3840, 2160, 30)
        Choice(Resolution.entries.map { it to it.label }, s.resolution, enabledFor = { !rec && (it == Resolution.FHD || uhdOk) }) { r -> engine.updateSettings { it.copy(resolution = r) } }
        Gap(6.dp)
        Choice(listOf(30 to "30 fps", 60 to "60 fps"), s.fps, enabledFor = { !rec }) { f -> engine.updateSettings { it.copy(fps = f) } }
        SwitchRow("Salva anche la sola camera", s.separateCamera, "File MP4 separato, per correzioni in post-produzione", enabled = !rec) { v -> engine.updateSettings { it.copy(separateCamera = v) } }
        SwitchRow("Salva anche il solo display MPC", s.separateScreen, "File MP4 alla risoluzione nativa dello schermo MPC", enabled = !rec) { v -> engine.updateSettings { it.copy(separateScreen = v) } }
        SwitchRow("Salva l'audio MPC in WAV", s.saveWav, "PCM 16 bit, identico ai campioni ricevuti", enabled = !rec) { v -> engine.updateSettings { it.copy(saveWav = v) } }

        SectionTitle("Fotocamera")
        Text(ui.cam.desc.ifBlank { "Fotocamera chiusa" }, color = Palette.dim, fontSize = 13.sp)
        SwitchRow("Fotocamera anteriore", s.frontCamera, enabled = !rec) { v -> engine.updateSettings { it.copy(frontCamera = v) } }
        SwitchRow("Specchia immagine", s.mirrorCamera) { v -> engine.updateSettings { it.copy(mirrorCamera = v) } }
        SwitchRow("Blocca esposizione e bilanciamento", s.lockExposure) { v -> engine.updateSettings { it.copy(lockExposure = v) } }
        SwitchRow("Stabilizzazione elettronica", s.stabilization, "Spenta di default: ritaglia l'immagine e può aggiungere ritardo") { v -> engine.updateSettings { it.copy(stabilization = v) } }
        if (ui.cam.zoomMax > 1f) {
            Text("Zoom ${"%.1f".format(s.zoom)}×", color = Palette.text, fontSize = 14.sp)
            Slider(s.zoom, { v -> engine.updateSettings { it.copy(zoom = v) } }, valueRange = 1f..ui.cam.zoomMax.coerceAtMost(10f))
        }
        Text("Correzione rotazione", color = Palette.text, fontSize = 14.sp)
        Choice(listOf(0 to "0°", 1 to "90°", 2 to "180°", 3 to "270°"), s.rotationFix) { q -> engine.updateSettings { it.copy(rotationFix = q) } }

        SectionTitle("Audio")
        SwitchRow("Monitoraggio sul telefono", s.monitor, "Ascolta l'audio MPC dal telefono (non influisce sulla registrazione)") { v -> engine.updateSettings { it.copy(monitor = v) } }
        if (s.monitor) Slider(s.monitorVolume, { v -> engine.updateSettings { it.copy(monitorVolume = v) } })
        Text("Microfono del telefono", color = Palette.text, fontSize = 14.sp)
        Choice(listOf(MicMode.OFF to "Spento", MicMode.SEPARATE to "File separato", MicMode.MIX to "Mixato nel video"), s.micMode, enabledFor = { !rec }) { m ->
            if (m == MicMode.OFF) engine.updateSettings { it.copy(micMode = m) }
            else requestMic { ok -> if (ok) engine.updateSettings { it.copy(micMode = m) } }
        }
        if (s.micMode == MicMode.MIX) {
            Text("Livello voce ${"%.0f".format(s.micGain * 100)}%", color = Palette.dim, fontSize = 13.sp)
            Slider(s.micGain, { v -> engine.updateSettings { it.copy(micGain = v) } }, valueRange = 0f..2f, enabled = !rec)
            Hint("Il WAV della MPC resta sempre senza voce.")
        }
        SwitchRow("Consenti audio compresso", s.allowCompressedAudio, "Spento = solo PCM 16 bit dalla MPC (consigliato). Acceso = la MPC può scegliere codec con meno banda; IMA ADPCM è con perdita.") { v -> engine.updateSettings { it.copy(allowCompressedAudio = v) } }

        SectionTitle("MPC e rete")
        SwitchRow("Modalità basso consumo", s.lowPower, "Schermo MPC a 10 fps e camera a 30 fps: priorità all'audio") { v -> engine.updateSettings { it.copy(lowPower = v) } }
        SwitchRow("Schermo senza compressione JPEG", s.losslessScreen, "Più banda, pixel esatti. Vale dalla prossima connessione.") { v -> engine.updateSettings { it.copy(losslessScreen = v) } }
        SwitchRow("Consenti controllo remoto della MPC", s.allowRemoteControl, "Spento di default. Se attivo, il pulsante Controllo inoltra i tocchi alla MPC (serve anche Allow Remote Control sulla MPC).") { v -> engine.setRemoteControlAllowed(v) }

        SectionTitle("Diagnostica")
        OutlinedButton(onClick = openDiagnostics) { Text("Rapporto protocollo e prestazioni") }
    }
}

@Composable
fun DiagnosticsSheet(engine: StudioEngine, shareText: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(engine.diagnostics()) }
    StudioSheet(onDismiss, "Diagnostica") {
        Hint("Dati reali osservati sulla connessione con la tua MPC. Non contiene la password.")
        Gap()
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button({ shareText(text) }) { Text("Condividi") }
            OutlinedButton({ text = engine.diagnostics() }) { Text("Aggiorna") }
        }
        Gap()
        Text(text, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = Palette.text, lineHeight = 13.sp,
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Palette.bg).padding(10.dp))
    }
}

@Composable
fun CollabSheet(engine: StudioEngine, ui: UiState, s: StudioSettings, onDismiss: () -> Unit) {
    val pick = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) engine.loadCollab(uri)
    }
    val browse = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) engine.loadCollab(uri)
    }
    val c = ui.collab
    val rec = ui.rec.recording
    StudioSheet(onDismiss, "Suona su una collab") {
        Hint("Scarica il video della collab (Toccu, Instagram…), importalo qui e premi REC: dopo il conto alla rovescia la collab parte in cuffia e tu suoni sopra. Il video salvato contiene solo la tua parte — camera, schermo MPC e audio pulito della MPC — e inizia esattamente con la collab: caricalo come risposta e l'app lo affiancherà all'originale già allineato.")
        Gap()
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = { pick.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.VideoOnly)) }, enabled = !rec) {
                Text(if (c.loaded) "Cambia video" else "Scegli dalla galleria")
            }
            OutlinedButton(onClick = { browse.launch("video/*") }, enabled = !rec) { Text("Sfoglia file") }
        }
        c.loadingProgress?.let { Gap(); Text("Lettura del video… ${(it * 100).toInt()}%", color = Palette.dim, fontSize = 13.sp) }
        c.error?.let { Gap(); Text(it, color = Palette.red, fontSize = 13.sp) }
        if (c.loaded) {
            SectionTitle("Collab caricata")
            KeyValue("Video", c.name ?: "")
            KeyValue("Durata", formatShort(c.durationMs))
            c.notes.forEach { Hint("• $it") }
            Gap()
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { engine.toggleCollabPractice() }, enabled = !rec) { Text(if (c.playing && c.practice) "Ferma ascolto" else "Prova ascolto") }
                TextButton(onClick = { engine.clearCollab() }, enabled = !rec) { Text("Rimuovi collab") }
            }
            SectionTitle("Ascolto")
            Text("Volume collab in cuffia ${(s.collabVolume * 100).toInt()}%", color = Palette.text, fontSize = 14.sp)
            Slider(s.collabVolume, { v -> engine.updateSettings { it.copy(collabVolume = v) } })
            Hint("Usa cuffie con filo o USB-C sul telefono e ascolta la MPC dalle sue uscite. Con il Bluetooth l'allineamento nel file resta corretto (l'app misura il ritardo dell'uscita), ma suonare a tempo è più difficile.")
            SectionTitle("Registrazione")
            Text("Conto alla rovescia", color = Palette.text, fontSize = 14.sp)
            Choice(listOf(2 to "2 s", 3 to "3 s", 5 to "5 s", 8 to "8 s"), s.collabCountdownS, enabledFor = { !rec }) { v -> engine.updateSettings { it.copy(collabCountdownS = v) } }
            SwitchRow("Ferma la registrazione a fine collab", s.collabAutoStop) { v -> engine.updateSettings { it.copy(collabAutoStop = v) } }
            SwitchRow("Mostra il video originale nell'anteprima", s.collabShowVideo, "Solo come guida sullo schermo: non finisce nel tuo video") { v -> engine.updateSettings { it.copy(collabShowVideo = v) } }
            Gap()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Allineamento con la collab", color = Palette.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text("%+d ms".format(s.collabTrimMs.roundToInt()), color = Palette.accent, fontFamily = FontFamily.Monospace)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton({ engine.updateSettings { it.copy(collabTrimMs = it.collabTrimMs - 5) } }, enabled = !rec) { Text("−5") }
                Slider(s.collabTrimMs, { v -> engine.updateSettings { it.copy(collabTrimMs = v.roundToInt().toFloat()) } }, valueRange = -200f..200f, modifier = Modifier.weight(1f), enabled = !rec)
                TextButton({ engine.updateSettings { it.copy(collabTrimMs = it.collabTrimMs + 5) } }, enabled = !rec) { Text("+5") }
            }
            Hint("Lascia 0. Solo se nella collab pubblicata la tua parte risultasse in anticipo o in ritardo, correggi qui: valori positivi spostano la tua parte più tardi.")
            Gap()
            Hint("Il file si chiama COLLAB_data_ora.mp4 ed è nella galleria (Movies/MPC Performance Studio).")
        }
    }
}
