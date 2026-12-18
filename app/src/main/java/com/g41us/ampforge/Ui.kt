package com.g41us.ampforge

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** iOS dark-mode system colours. */
object C {
    val bg = Color(0xFF000000)
    val card = Color(0xFF1C1C1E)
    val card2 = Color(0xFF2C2C2E)
    val card3 = Color(0xFF3A3A3C)
    val sep = Color(0xFF38383A)
    val label = Color.White
    val secondary = Color(0x99EBEBF5)
    val tertiary = Color(0x4DEBEBF5)
    val orange = Color(0xFFFF9F0A)
    val green = Color(0xFF30D158)
    val red = Color(0xFFFF453A)
    val blue = Color(0xFF0A84FF)
    val yellow = Color(0xFFFFD60A)
}

@Composable
fun Card(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(C.card)) { content() }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, color = C.secondary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(start = 4.dp, bottom = 8.dp, top = 22.dp))
}

/** iOS-style switch. */
@Composable
fun Toggle(checked: Boolean, onChange: (Boolean) -> Unit, @Suppress("UNUSED_PARAMETER") tint: Color = C.green) {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    // Green is the one colour for "on" across the app.
    val track by animateColorAsState(if (checked) C.green else C.card3, label = "track")
    val x by animateFloatAsState(if (checked) 1f else 0f, spring(dampingRatio = 0.7f, stiffness = 600f), label = "thumb")
    Box(
        Modifier.size(51.dp, 31.dp).clip(CircleShape).background(track)
            .clickable(remember { MutableInteractionSource() }, null) {
                haptic.performHapticFeedback(if (checked) androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOff else androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOn)
                onChange(!checked)
            }
    ) {
        Box(Modifier.padding(2.dp).offset(x = (20 * x).dp).size(27.dp).shadow(2.dp, CircleShape).clip(CircleShape).background(Color.White))
    }
}

/** iOS segmented control. */
@Composable
fun Segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().height(34.dp).clip(RoundedCornerShape(9.dp)).background(Color(0xFF242426)).padding(2.dp)) {
        options.forEachIndexed { i, label ->
            val on = i == selected
            Box(
                Modifier.weight(1f).height(30.dp).clip(RoundedCornerShape(7.dp))
                    .background(if (on) Color(0xFF636366) else Color.Transparent)
                    .clickable { onSelect(i) },
                contentAlignment = Alignment.Center,
            ) {
                Text(label, color = C.label, fontSize = 13.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * Rotary knob. Slide left/right to turn, double-tap to reset. [value] is in [min, max].
 */
@Composable
fun Knob(
    label: String,
    value: Float,
    onChange: (Float) -> Unit,
    min: Float = 0f,
    max: Float = 10f,
    default: Float = (min + max) / 2,
    accent: Color = C.orange,
    size: Dp = 62.dp,
    format: (Float) -> String = { "%.1f".format(it) },
    modifier: Modifier = Modifier,
) {
    val current by rememberUpdatedState(value)
    val change by rememberUpdatedState(onChange)
    var drag by remember { mutableFloatStateOf(0f) }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val norm = ((value - min) / (max - min)).coerceIn(0f, 1f)
    Column(modifier.width(size + 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(
            Modifier.size(size)
                .pointerInput(min, max) {
                    detectHorizontalDragGestures(onDragStart = { drag = (current - min) / (max - min) }) { c, dx ->
                        c.consume()
                        drag = (drag + dx / (size.toPx() * 3.2f)).coerceIn(0f, 1f)
                        val v = min + drag * (max - min)
                        // A light tick every tenth of the travel, like a stepped pot.
                        if ((drag * 10).toInt() != (((current - min) / (max - min)) * 10).toInt())
                            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentFrequentTick)
                        change(if (max - min > 50) v.roundToInt().toFloat() else (v * 10).roundToInt() / 10f)
                    }
                }
                .pointerInput(default) { detectTapGestures(onDoubleTap = { change(default) }) }
        ) {
            val s = this.size.minDimension
            val stroke = s * 0.075f
            val r = s / 2 - stroke
            val start = 135f
            val tl = Offset(stroke, stroke)
            val arc = Size(s - stroke * 2, s - stroke * 2)
            drawArc(C.card3, start, 270f, false, tl, arc, style = Stroke(stroke, cap = StrokeCap.Round))
            drawArc(accent, start, 270f * norm, false, tl, arc, style = Stroke(stroke, cap = StrokeCap.Round))
            val c = Offset(s / 2, s / 2)
            val kr = r * 0.74f
            drawCircle(Brush.verticalGradient(listOf(Color(0xFF4A4A4E), Color(0xFF1E1E20)), c.y - kr, c.y + kr), kr, c)
            drawCircle(Color(0x33FFFFFF), kr, c, style = Stroke(1.dp.toPx()))
            val a = Math.toRadians((start + 270f * norm).toDouble())
            val p1 = Offset(c.x + (kr * 0.35f * cos(a)).toFloat(), c.y + (kr * 0.35f * sin(a)).toFloat())
            val p2 = Offset(c.x + (kr * 0.85f * cos(a)).toFloat(), c.y + (kr * 0.85f * sin(a)).toFloat())
            drawLine(Color.White, p1, p2, 2.5.dp.toPx(), StrokeCap.Round)
        }
        Spacer(Modifier.height(4.dp))
        Text(label, color = C.secondary, fontSize = 12.sp, maxLines = 1, textAlign = TextAlign.Center)
        Text(format(value), color = C.label, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
fun KnobRow(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly, content = content)
}

/** Horizontal level meter, green → yellow → red. */
@Composable
fun Meter(level: Float, modifier: Modifier = Modifier) {
    val db = if (level <= 0f) -60f else 20 * kotlin.math.log10(level)
    val n = ((db + 60) / 60).coerceIn(0f, 1f)
    // Peak hold: the marker stays at the loudest point for a second, then falls.
    var peak by remember { mutableFloatStateOf(0f) }
    var peakAt by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    val now = System.currentTimeMillis()
    if (n >= peak) { peak = n; peakAt = now } else if (now - peakAt > 1000) peak = (peak - 0.02f).coerceAtLeast(n)
    Canvas(modifier.height(6.dp).fillMaxWidth().clip(CircleShape).background(C.card3)) {
        drawRect(Brush.horizontalGradient(listOf(C.green, C.green, C.yellow, C.red), 0f, size.width), size = Size(size.width * n, size.height))
        if (peak > 0.02f) drawRect(if (peak > 0.95f) C.red else C.label, Offset(size.width * peak - 3f, 0f), Size(3f, size.height))
    }
}

@Composable
fun IconBubble(icon: ImageVector, tint: Color, size: Dp = 30.dp) {
    Box(Modifier.size(size).clip(RoundedCornerShape(size * 0.28f)).background(tint), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(size * 0.62f))
    }
}

@Composable
fun PillButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, tint: Color = C.orange, filled: Boolean = false, icon: ImageVector? = null) {
    Row(
        modifier.height(36.dp).clip(CircleShape).background(if (filled) tint else tint.copy(alpha = 0.16f))
            .clickable(onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { Icon(icon, null, tint = if (filled) Color.White else tint, modifier = Modifier.size(17.dp)); Spacer(Modifier.width(6.dp)) }
        Text(text, color = if (filled) Color.White else tint, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** A list row inside a grouped card. */
@Composable
fun ListRow(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconTint: Color = C.blue,
    tile: Boolean = true,
    trailing: @Composable (() -> Unit)? = null,
    divider: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    Column {
        Row(
            Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                if (tile) IconBubble(icon, iconTint) else Icon(icon, null, tint = iconTint, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(title, color = C.label, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) Text(subtitle, color = C.secondary, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (trailing != null) { Spacer(Modifier.width(8.dp)); trailing() }
        }
        if (divider) Box(Modifier.padding(start = if (icon != null) 58.dp else 16.dp).fillMaxWidth().height(0.5.dp).background(C.sep))
    }
}

/** Selection chip: neutral until chosen, then the brand accent. */
@Composable
fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.height(36.dp).clip(CircleShape).background(if (selected) C.orange else C.card2)
            .clickable(onClick = onClick).padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (selected) Color.Black else C.label, fontSize = 15.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1)
    }
}

/** Numbers that change while you watch (BPM, timers, tuner) keep their width. */
val Tabular = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum")
