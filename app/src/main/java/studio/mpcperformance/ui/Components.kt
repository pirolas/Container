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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import studio.mpcperformance.core.audio.MeterSnapshot
import studio.mpcperformance.engine.ConnPhase

/** Glassy aqua/teal-blue palette. Red is kept only as a status colour (recording, clipping). */
object Palette {
    val bg = Color(0xFF04080C)
    val sheet = Color(0xF00A151A)
    val text = Color(0xFFEAF6F8)
    val dim = Color(0xFF8FA9B0)
    val faint = Color(0x33FFFFFF)
    val aqua = Color(0xFF19E3C1)
    val blue = Color(0xFF1FA2FF)
    val accent = aqua
    val red = Color(0xFFFF4D6A)
    val amber = Color(0xFFFFC857)
    val green = aqua
    val line = Color(0x22FFFFFF)
    val accentBrush = Brush.linearGradient(listOf(aqua, blue))
}

private val scheme: ColorScheme = darkColorScheme(
    primary = Palette.aqua, onPrimary = Color(0xFF00201A), secondary = Palette.blue, onSecondary = Color.Black,
    background = Palette.bg, surface = Palette.sheet, onSurface = Palette.text, onBackground = Palette.text,
    surfaceVariant = Color(0x22FFFFFF), onSurfaceVariant = Palette.dim, outline = Color(0x33FFFFFF), error = Palette.red,
    surfaceContainer = Palette.sheet, surfaceContainerHigh = Color(0xF0101E24), surfaceContainerLow = Color(0xF0081115),
    surfaceContainerHighest = Color(0xFF16262D), primaryContainer = Color(0xFF0E3B36), onPrimaryContainer = Palette.aqua,
    secondaryContainer = Color(0xFF0E2E40), onSecondaryContainer = Palette.text,
)

@Composable
fun StudioTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = scheme, content = content)

/** Frosted glass surface: dark tint for legibility over video, light gradient, bright rim. */
fun Modifier.glass(shape: Shape = RoundedCornerShape(26.dp), strong: Boolean = false): Modifier = this
    .clip(shape)
    .background(Color(if (strong) 0x99061218 else 0x66061218))
    .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = if (strong) 0.16f else 0.13f), Color.White.copy(alpha = 0.04f))))
    .border(1.dp, Brush.linearGradient(listOf(Color.White.copy(alpha = 0.40f), Color.White.copy(alpha = 0.05f), Palette.aqua.copy(alpha = 0.25f))), shape)

fun phaseColor(p: ConnPhase): Color = when (p) {
    ConnPhase.STREAMING -> Palette.aqua
    ConnPhase.CONNECTING, ConnPhase.RETRYING -> Palette.amber
    ConnPhase.FAILED -> Palette.red
    ConnPhase.IDLE -> Palette.dim
}

@Composable
fun Dot(color: Color, size: Dp = 8.dp) = Box(Modifier.size(size).shadow(6.dp, CircleShape, ambientColor = color, spotColor = color).clip(CircleShape).background(color))

@Composable
fun Pill(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
    Row(
        modifier.glass(RoundedCornerShape(50)).let { if (onClick != null) it.clickable { onClick() } else it }.padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

/** Round glass icon button, no label. */
@Composable
fun GlassIcon(icon: ImageVector, description: String, active: Boolean = false, size: Dp = 50.dp, onClick: () -> Unit) {
    Box(
        Modifier.size(size).glass(CircleShape, strong = active).let { if (active) it.border(1.5.dp, Palette.accentBrush, CircleShape) else it }.clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, description, tint = if (active) Palette.aqua else Palette.text, modifier = Modifier.size(size * 0.46f)) }
}

/** Kept for compatibility with older call sites. */
@Composable
fun ToolButton(icon: ImageVector, label: String, active: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) =
    GlassIcon(icon, label, active) { if (enabled) onClick() }

@Composable
fun RecButton(recording: Boolean, finishing: Boolean, elapsedMs: Long, onClick: () -> Unit) {
    val t = rememberInfiniteTransition(label = "rec")
    val pulse by t.animateFloat(0.6f, 1f, infiniteRepeatable(tween(650), RepeatMode.Reverse), label = "pulse")
    Box(
        Modifier.size(78.dp)
            .shadow(18.dp, CircleShape, ambientColor = Palette.aqua, spotColor = Palette.blue)
            .glass(CircleShape, strong = true)
            .border(3.dp, if (recording) Brush.linearGradient(listOf(Palette.red, Palette.red.copy(alpha = 0.6f))) else Palette.accentBrush, CircleShape)
            .clickable(enabled = !finishing) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        when {
            finishing -> CircularProgressIndicator(color = Palette.aqua, strokeWidth = 3.dp, modifier = Modifier.size(34.dp))
            recording -> Box(Modifier.size(28.dp).clip(RoundedCornerShape(8.dp)).background(Palette.red.copy(alpha = if (elapsedMs < 0) 0.45f else pulse)))
            else -> Box(Modifier.size(56.dp).clip(CircleShape).background(Palette.accentBrush))
        }
    }
}

fun formatTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}

/** Slim stereo peak meter (−60…0 dBFS) with hold line and clip dot. */
@Composable
fun StereoMeter(m: MeterSnapshot?, vertical: Boolean, length: Dp, modifier: Modifier = Modifier) {
    val ch = m?.peakDb?.size?.coerceAtMost(2) ?: 2
    Canvas(if (vertical) modifier.size(width = 14.dp, height = length) else modifier.size(width = length, height = 10.dp)) {
        val gap = 2.dp.toPx()
        val r = CornerRadius(3.dp.toPx())
        fun norm(db: Float) = ((db + 60f) / 60f).coerceIn(0f, 1f)
        val brush = if (vertical) Brush.verticalGradient(listOf(Palette.red, Palette.amber, Palette.blue, Palette.aqua), startY = 0f, endY = size.height)
        else Brush.horizontalGradient(listOf(Palette.aqua, Palette.blue, Palette.amber, Palette.red), startX = 0f, endX = size.width)
        for (c in 0 until 2) {
            val cc = c.coerceAtMost(ch - 1)
            val peak = m?.peakDb?.getOrNull(cc) ?: -120f
            val hold = m?.holdDb?.getOrNull(cc) ?: -120f
            val clip = m?.clipping?.getOrNull(cc) == true
            if (vertical) {
                val w = (size.width - gap) / 2; val x = c * (w + gap)
                drawRoundRect(Color.White.copy(alpha = 0.08f), Offset(x, 0f), Size(w, size.height), r)
                val h = size.height * norm(peak)
                drawRoundRect(brush, Offset(x, size.height - h), Size(w, h), r)
                drawRect(Color.White.copy(alpha = 0.85f), Offset(x, size.height * (1 - norm(hold))), Size(w, 1.5.dp.toPx()))
                if (clip) drawRoundRect(Palette.red, Offset(x, 0f), Size(w, 4.dp.toPx()), r)
            } else {
                val hh = (size.height - gap) / 2; val y = c * (hh + gap)
                drawRoundRect(Color.White.copy(alpha = 0.08f), Offset(0f, y), Size(size.width, hh), r)
                drawRoundRect(brush, Offset(0f, y), Size(size.width * norm(peak), hh), r)
                drawRect(Color.White.copy(alpha = 0.85f), Offset(size.width * norm(hold), y), Size(1.5.dp.toPx(), hh))
                if (clip) drawRoundRect(Palette.red, Offset(size.width - 6.dp.toPx(), y), Size(6.dp.toPx(), hh), r)
            }
        }
    }
}

@Composable
fun SectionTitle(t: String) = Text(t.uppercase(), color = Palette.aqua.copy(alpha = 0.85f), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp, modifier = Modifier.padding(top = 18.dp, bottom = 8.dp))

@Composable
fun Hint(t: String) = Text(t, color = Palette.dim, fontSize = 12.sp, lineHeight = 16.sp)

@Composable
fun Gap(h: Dp = 8.dp) = Spacer(Modifier.size(h))

@Composable
fun KeyValue(k: String, v: String, color: Color = Palette.text) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(k, color = Palette.dim, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(v, color = color, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
    }
}

/** Gradient pill button (primary action). */
@Composable
fun GlowButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier.height(46.dp).clip(RoundedCornerShape(50))
            .background(if (enabled) Palette.accentBrush else Brush.linearGradient(listOf(Palette.faint, Palette.faint)))
            .clickable(enabled = enabled) { onClick() }.padding(horizontal = 22.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = if (enabled) Color(0xFF00201A) else Palette.dim, fontWeight = FontWeight.SemiBold, fontSize = 15.sp) }
}

/** Glass pill button (secondary action). */
@Composable
fun GlassButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier.height(46.dp).glass(RoundedCornerShape(50)).clickable(enabled = enabled) { onClick() }.padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = if (enabled) Palette.text else Palette.dim, fontSize = 15.sp) }
}

/** Segmented choice in a glass capsule. */
@Composable
fun <T> Segmented(options: List<Pair<T, String>>, selected: T, enabled: (T) -> Boolean = { true }, onSelect: (T) -> Unit) {
    Row(Modifier.fillMaxWidth().glass(RoundedCornerShape(50)).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for ((v, label) in options) {
            val sel = v == selected
            val en = enabled(v)
            Box(
                Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(50))
                    .background(if (sel) Palette.accentBrush else Brush.linearGradient(listOf(Color.Transparent, Color.Transparent)))
                    .clickable(enabled = en) { onSelect(v) },
                contentAlignment = Alignment.Center,
            ) { Text(label, color = when { sel -> Color(0xFF00201A); en -> Palette.text; else -> Palette.dim.copy(alpha = 0.5f) }, fontSize = 13.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1) }
        }
    }
}

/** Collapsible section for options most people never need. */
@Composable
fun Expandable(title: String, expanded: Boolean, onToggle: () -> Unit, content: @Composable () -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable { onToggle() }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = Palette.dim, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text(if (expanded) "–" else "+", color = Palette.aqua, fontSize = 18.sp)
        }
        if (expanded) content()
    }
}
