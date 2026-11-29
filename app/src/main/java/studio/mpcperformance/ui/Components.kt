package studio.mpcperformance.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import studio.mpcperformance.core.audio.MeterSnapshot
import studio.mpcperformance.engine.ConnPhase

object Palette {
    val bg = Color(0xFF0B0B0D)
    val panel = Color(0xE6161619)
    val panelSolid = Color(0xFF161619)
    val line = Color(0xFF2A2A30)
    val text = Color(0xFFECECEF)
    val dim = Color(0xFF8D8D96)
    val red = Color(0xFFFF3B30)
    val green = Color(0xFF34C759)
    val amber = Color(0xFFFFB020)
    val accent = Color(0xFFFF5A36)
}

private val scheme: ColorScheme = darkColorScheme(
    primary = Palette.accent, onPrimary = Color.Black, secondary = Palette.amber,
    background = Palette.bg, surface = Palette.panelSolid, onSurface = Palette.text, onBackground = Palette.text,
    surfaceVariant = Color(0xFF222227), onSurfaceVariant = Palette.dim, outline = Palette.line, error = Palette.red,
    surfaceContainer = Palette.panelSolid, surfaceContainerHigh = Color(0xFF1C1C20), surfaceContainerLow = Color(0xFF131316),
)

@Composable
fun StudioTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = scheme, content = content)

fun phaseColor(p: ConnPhase): Color = when (p) {
    ConnPhase.STREAMING -> Palette.green
    ConnPhase.CONNECTING, ConnPhase.RETRYING -> Palette.amber
    ConnPhase.FAILED -> Palette.red
    ConnPhase.IDLE -> Palette.dim
}

@Composable
fun Dot(color: Color, size: Dp = 8.dp) = Box(Modifier.size(size).clip(CircleShape).background(color))

@Composable
fun Pill(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
    Row(
        modifier.clip(RoundedCornerShape(50)).background(Palette.panel).border(1.dp, Palette.line, RoundedCornerShape(50))
            .let { if (onClick != null) it.clickable { onClick() } else it }.padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

@Composable
fun ToolButton(icon: ImageVector, label: String, active: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(14.dp)).clickable(enabled = enabled) { onClick() }.padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(if (active) Palette.accent.copy(alpha = 0.22f) else Palette.panel)
                .border(1.dp, if (active) Palette.accent else Palette.line, CircleShape),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, label, tint = if (enabled) (if (active) Palette.accent else Palette.text) else Palette.dim, modifier = Modifier.size(22.dp)) }
        Text(label, color = Palette.dim, fontSize = 10.sp, modifier = Modifier.padding(top = 3.dp))
    }
}

@Composable
fun RecButton(recording: Boolean, finishing: Boolean, elapsedMs: Long, onClick: () -> Unit) {
    val t = rememberInfiniteTransition(label = "rec")
    val pulse by t.animateFloat(0.55f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "pulse")
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(76.dp).clip(CircleShape).border(3.dp, Color.White.copy(alpha = 0.9f), CircleShape)
                .clickable(enabled = !finishing) { onClick() },
            contentAlignment = Alignment.Center,
        ) {
            if (recording) Box(Modifier.size(30.dp).clip(RoundedCornerShape(6.dp)).background(Palette.red.copy(alpha = if (finishing) 0.4f else pulse)))
            else Box(Modifier.size(58.dp).clip(CircleShape).background(Palette.red))
        }
        Text(
            if (finishing) (if (recording) "Salvataggio…" else "Avvio…") else if (recording && elapsedMs < 0) "Via tra ${(-elapsedMs + 999) / 1000}" else if (recording) formatTime(elapsedMs) else "REC",
            color = if (recording) Palette.red else Palette.text, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp),
        )
    }
}

fun formatTime(ms: Long): String {
    val s = ms / 1000
    return "%02d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
}

/** Stereo peak meter, −60…0 dBFS, with RMS, peak hold and clip lamps. */
@Composable
fun StereoMeter(m: MeterSnapshot?, vertical: Boolean, length: Dp, modifier: Modifier = Modifier) {
    val ch = m?.peakDb?.size?.coerceAtMost(2) ?: 2
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Canvas(if (vertical) Modifier.size(width = 26.dp, height = length) else Modifier.size(width = length, height = 22.dp)) {
            val gap = 3.dp.toPx()
            val n = 2
            fun norm(db: Float) = ((db + 60f) / 60f).coerceIn(0f, 1f)
            for (c in 0 until n) {
                val cc = c.coerceAtMost(ch - 1)
                val peak = m?.peakDb?.getOrNull(cc) ?: -120f
                val rms = m?.rmsDb?.getOrNull(cc) ?: -120f
                val hold = m?.holdDb?.getOrNull(cc) ?: -120f
                val clip = m?.clipping?.getOrNull(cc) == true
                if (vertical) {
                    val w = (size.width - gap) / n
                    val x = c * (w + gap)
                    val lampH = 5.dp.toPx()
                    val h = size.height - lampH - gap
                    drawRect(Color(0xFF1E1E22), Offset(x, lampH + gap), Size(w, h))
                    val ph = h * norm(peak); val rh = h * norm(rms)
                    drawRect(meterColor(peak).copy(alpha = 0.45f), Offset(x, lampH + gap + h - ph), Size(w, ph))
                    drawRect(meterColor(rms), Offset(x, lampH + gap + h - rh), Size(w, rh))
                    val hy = lampH + gap + h - h * norm(hold)
                    drawRect(Color.White, Offset(x, hy), Size(w, 1.5.dp.toPx()))
                    drawRect(if (clip) Palette.red else Color(0xFF3A1B1B), Offset(x, 0f), Size(w, lampH))
                } else {
                    val hh = (size.height - gap) / n
                    val y = c * (hh + gap)
                    val lampW = 6.dp.toPx()
                    val w = size.width - lampW - gap
                    drawRect(Color(0xFF1E1E22), Offset(0f, y), Size(w, hh))
                    drawRect(meterColor(peak).copy(alpha = 0.45f), Offset(0f, y), Size(w * norm(peak), hh))
                    drawRect(meterColor(rms), Offset(0f, y), Size(w * norm(rms), hh))
                    drawRect(Color.White, Offset(w * norm(hold), y), Size(1.5.dp.toPx(), hh))
                    drawRect(if (clip) Palette.red else Color(0xFF3A1B1B), Offset(w + gap, y), Size(lampW, hh))
                }
            }
        }
    }
}

private fun meterColor(db: Float): Color = when {
    db > -1f -> Palette.red
    db > -9f -> Palette.amber
    else -> Palette.green
}

@Composable
fun SectionTitle(t: String) = Text(t.uppercase(), color = Palette.dim, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))

@Composable
fun Hint(t: String) = Text(t, color = Palette.dim, fontSize = 12.sp, lineHeight = 16.sp)

@Composable
fun Gap(h: Dp = 8.dp) = Spacer(Modifier.size(h))

@Composable
fun KeyValue(k: String, v: String, color: Color = Palette.text) {
    Row(Modifier.padding(vertical = 2.dp)) {
        Text(k, color = Palette.dim, fontSize = 13.sp, modifier = Modifier.width(150.dp))
        Text(v, color = color, fontSize = 13.sp)
    }
}
