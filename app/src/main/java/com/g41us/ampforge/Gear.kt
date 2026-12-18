package com.g41us.ampforge

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

// ============================================================================ Amps

enum class KnobStyle { Skirted, Gold, ChickenHead, Black, Modern }

data class AmpLook(
    val name: String,
    val tagline: String,
    val tolex: Color,
    val grille: Color,
    val grilleLine: Color,
    val piping: Color,
    val logo: Color,
    val panel: List<Color>,
    val panelText: Color,
    val knob: KnobStyle,
    val lamp: Color,
    val logoSerif: Boolean = false,
)

val AMPS = listOf(
    AmpLook("Sterling '65", "Glassy American clean", Color(0xFF17171A), Color(0xFFB9BCC2), Color(0xFF8C9096), Color(0xFFD8D8DC),
        Color.White, listOf(Color(0xFF26262A), Color(0xFF111113)), Color(0xFFE8E8EC), KnobStyle.Skirted, Color(0xFFFF3B30)),
    AmpLook("Albion 50", "British crunch, all valve", Color(0xFF141414), Color(0xFF3B2F24), Color(0xFF5A4838), Color(0xFFE9D9A6),
        Color(0xFFF2DCA0), listOf(Color(0xFFE9CF85), Color(0xFFB8913E)), Color(0xFF1A1408), KnobStyle.Gold, Color(0xFFFF453A), logoSerif = true),
    AmpLook("Monarch Lead", "Singing boutique sustain", Color(0xFFE9E1CC), Color(0xFF5B1E22), Color(0xFF7A2E33), Color(0xFFC8B98E),
        Color(0xFFF6E7B8), listOf(Color(0xFF4A3426), Color(0xFF2B1D14)), Color(0xFFF1E4C2), KnobStyle.ChickenHead, Color(0xFFFFB340)),
    AmpLook("Obsidian HG", "Tight modern high gain", Color(0xFF0B0B0C), Color(0xFF1B1B1D), Color(0xFF2E2E31), Color(0xFF3A3A3C),
        Color(0xFFFF3B30), listOf(Color(0xFF2B2B2E), Color(0xFF151517)), Color(0xFFFF6961), KnobStyle.Black, Color(0xFFFF2D20)),
    AmpLook("Neural", "Your captured amp", Color(0xFF1E2228), Color(0xFF22303D), Color(0xFF2E4256), Color(0xFF5AC8FA),
        Color(0xFF5AC8FA), listOf(Color(0xFF2C3440), Color(0xFF161B22)), Color(0xFFBFE6FF), KnobStyle.Modern, Color(0xFF5AC8FA)),
)

/** A whole amp, drawn: handle, tolex, grille with logo, and a working control panel. */
@Composable
fun AmpView(look: AmpLook, logoText: String = look.name, lit: Boolean, enabled: Boolean, modifier: Modifier = Modifier) {
    val specks = remember(look) { val r = Random(look.name.hashCode()); List(260) { Offset(r.nextFloat(), r.nextFloat()) } }
    Column(modifier.fillMaxWidth()) {
        // Handle
        Box(Modifier.align(Alignment.CenterHorizontally).size(110.dp, 12.dp).clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
            .background(Brush.verticalGradient(listOf(Color(0xFF3A3A3C), Color(0xFF111111)))))
        Box(
            Modifier.fillMaxWidth().shadow(10.dp, RoundedCornerShape(16.dp)).clip(RoundedCornerShape(16.dp)).background(look.tolex)
                .drawBehind {
                    // Tolex grain
                    val dark = look.tolex.luminance() < 0.5f
                    val speck = if (dark) Color(0x14FFFFFF) else Color(0x16000000)
                    for (p in specks) drawCircle(speck, 1.2f, Offset(p.x * size.width, p.y * size.height))
                    drawRoundRect(Brush.verticalGradient(listOf(Color(0x22FFFFFF), Color.Transparent, Color(0x33000000))),
                        cornerRadius = CornerRadius(16.dp.toPx()))
                }
                .padding(10.dp),
        ) {
            Column {
                Grille(look, logoText, Modifier.fillMaxWidth().aspectRatio(2.35f))
                Spacer(Modifier.height(8.dp))
                ControlPanel(look, lit, enabled)
            }
        }
    }
}

private fun Color.luminance() = 0.2126f * red + 0.7152f * green + 0.0722f * blue

@Composable
private fun Grille(look: AmpLook, logoText: String, modifier: Modifier) {
    Box(
        modifier.clip(RoundedCornerShape(8.dp)).background(look.grille)
            .border(2.dp, look.piping, RoundedCornerShape(8.dp))
            .drawBehind {
                // Woven cloth: two sets of diagonal threads
                val step = 5.dp.toPx()
                var x = -size.height
                while (x < size.width) {
                    drawLine(look.grilleLine, Offset(x, 0f), Offset(x + size.height, size.height), 1.4f)
                    drawLine(look.grilleLine.copy(alpha = 0.55f), Offset(x + size.height, 0f), Offset(x, size.height), 1.1f)
                    x += step
                }
                drawRect(Brush.radialGradient(listOf(Color.Transparent, Color(0x55000000)), center, size.maxDimension * 0.7f))
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            logoText,
            style = TextStyle(
                color = look.logo, fontSize = if (logoText.length > 14) 22.sp else 30.sp,
                fontFamily = if (look.logoSerif) FontFamily.Serif else FontFamily.Cursive,
                fontStyle = if (look.logoSerif) FontStyle.Normal else FontStyle.Italic,
                fontWeight = FontWeight.Bold,
                shadow = Shadow(Color(0xAA000000), Offset(0f, 3f), 6f),
            ),
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
    }
}

@Composable
private fun ControlPanel(look: AmpLook, lit: Boolean, enabled: Boolean) {
    val glow by animateFloatAsState(if (lit && enabled) 1f else 0.15f, label = "lamp")
    Box(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .background(Brush.verticalGradient(look.panel))
            .drawBehind {
                // Brushed metal streaks
                val r = Random(7)
                repeat(40) {
                    val y = r.nextFloat() * size.height
                    drawLine(Color(0x10FFFFFF), Offset(0f, y), Offset(size.width, y + r.nextFloat() * 2), 1f)
                }
            }
            .padding(horizontal = 6.dp, vertical = 8.dp),
    ) {
        Column {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                AmpKnob("GAIN", P.AMP_GAIN, look)
                AmpKnob("BASS", P.BASS, look)
                AmpKnob("MID", P.MID, look)
                AmpKnob("TREBLE", P.TREBLE, look, 6f)
                AmpKnob("PRES", P.PRESENCE, look)
                AmpKnob("VOL", P.AMP_VOL, look, 6f)
            }
        }
        // Pilot lamp
        Box(
            // unslop-anything-ignore status-dot -- real status (amp pilot lamp / pedal LED / beat), not decoration
            Modifier.align(Alignment.TopEnd).offset(x = 2.dp, y = (-4).dp).size(9.dp)
                .shadow((8 * glow).dp, CircleShape, ambientColor = look.lamp, spotColor = look.lamp)
                .clip(CircleShape).background(look.lamp.copy(alpha = 0.25f + 0.75f * glow))
        )
    }
}

/** Small knob printed on an amp panel. Slide left/right, double-tap resets. */
@Composable
fun AmpKnob(label: String, id: Int, look: AmpLook, default: Float = 5f, size: Dp = 40.dp) {
    val value = Rig[id]
    val current by rememberUpdatedState(value)
    var drag by remember { mutableFloatStateOf(0f) }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, color = look.panelText, fontSize = 9.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp)
        Spacer(Modifier.height(3.dp))
        Canvas(
            Modifier.size(size)
                .pointerInput(id) {
                    detectHorizontalDragGestures(onDragStart = { drag = current / 10f }) { c, dx ->
                        c.consume()
                        drag = (drag + dx / (size.toPx() * 4f)).coerceIn(0f, 1f)
                        Rig.set(id, (drag * 100).roundToInt() / 10f)
                    }
                }
                .pointerInput(id) { detectTapGestures(onDoubleTap = { Rig.set(id, default) }) }
        ) { drawAmpKnob(look, value / 10f) }
        Text("%.1f".format(value), color = look.panelText.copy(alpha = 0.75f), fontSize = 9.sp)
    }
}

private fun DrawScope.drawAmpKnob(look: AmpLook, norm: Float) {
    val c = center
    val r = size.minDimension / 2
    val angle = Math.toRadians(135.0 + 270.0 * norm)
    // Scale ticks printed on the panel
    for (i in 0..10) {
        val a = Math.toRadians(135.0 + 27.0 * i)
        drawLine(look.panelText.copy(alpha = 0.5f), Offset(c.x + (r * 0.92f * cos(a)).toFloat(), c.y + (r * 0.92f * sin(a)).toFloat()),
            Offset(c.x + (r * cos(a)).toFloat(), c.y + (r * sin(a)).toFloat()), 1.2f)
    }
    val kr = r * 0.78f
    drawCircle(Color(0x66000000), kr, c + Offset(0f, 2f))
    when (look.knob) {
        KnobStyle.Skirted -> {
            drawCircle(Brush.verticalGradient(listOf(Color(0xFF3A3A3A), Color(0xFF0A0A0A))), kr, c)
            drawCircle(Brush.radialGradient(listOf(Color.White, Color(0xFFB0B0B4)), c, kr * 0.55f), kr * 0.5f, c)
            pointer(c, angle, kr * 0.55f, kr * 0.98f, Color.White, 2f)
        }
        KnobStyle.Gold -> {
            drawCircle(Brush.verticalGradient(listOf(Color(0xFF2A2A2A), Color(0xFF050505))), kr, c)
            drawCircle(Brush.radialGradient(listOf(Color(0xFFFFF1B8), Color(0xFFC9A24A)), c, kr * 0.6f), kr * 0.55f, c)
            pointer(c, angle, kr * 0.15f, kr * 0.9f, Color(0xFF1A1408), 2.2f)
        }
        KnobStyle.ChickenHead -> {
            drawCircle(Color(0xFF1C1612), kr * 0.6f, c)
            val tip = Offset(c.x + (kr * cos(angle)).toFloat(), c.y + (kr * sin(angle)).toFloat())
            val back = Offset(c.x - (kr * 0.55f * cos(angle)).toFloat(), c.y - (kr * 0.55f * sin(angle)).toFloat())
            drawLine(Color(0xFFF3E7C9), back, tip, kr * 0.55f, StrokeCap.Round)
            pointer(c, angle, kr * 0.2f, kr * 0.95f, Color(0xFF3B2A1E), 1.6f)
        }
        KnobStyle.Black -> {
            drawCircle(Brush.verticalGradient(listOf(Color(0xFF2E2E30), Color(0xFF0B0B0C))), kr, c)
            drawCircle(Color(0x33FFFFFF), kr, c, style = Stroke(1f))
            pointer(c, angle, kr * 0.3f, kr * 0.95f, look.panelText, 2.2f)
        }
        KnobStyle.Modern -> {
            drawCircle(Brush.verticalGradient(listOf(Color(0xFF4A5260), Color(0xFF1A1F26))), kr, c)
            drawArc(look.panelText, 135f, 270f * norm, false, c - Offset(r, r), Size(r * 2, r * 2), style = Stroke(2.2f, cap = StrokeCap.Round))
            pointer(c, angle, kr * 0.4f, kr * 0.9f, Color.White, 2f)
        }
    }
}

private fun DrawScope.pointer(c: Offset, a: Double, from: Float, to: Float, color: Color, w: Float) {
    drawLine(color, Offset(c.x + (from * cos(a)).toFloat(), c.y + (from * sin(a)).toFloat()),
        Offset(c.x + (to * cos(a)).toFloat(), c.y + (to * sin(a)).toFloat()), w * density, StrokeCap.Round)
}

// ============================================================================ Cabinets

@Composable
fun CabView(type: Int, selected: Boolean, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.clickable(remember { MutableInteractionSource() }, null, onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(
            Modifier.fillMaxWidth().aspectRatio(0.95f).clip(RoundedCornerShape(10.dp))
                .border(if (selected) 2.dp else 0.dp, if (selected) C.orange else Color.Transparent, RoundedCornerShape(10.dp))
        ) {
            drawRect(Color(0xFF151517))
            val pad = size.width * 0.08f
            drawRoundRect(Color(0xFF26262A), Offset(pad, pad), Size(size.width - pad * 2, size.height - pad * 2), CornerRadius(6f))
            val inner = Size(size.width - pad * 2, size.height - pad * 2)
            if (type == 3) {
                // IR: an impulse waveform
                val mid = size.height / 2
                var prev = Offset(pad * 1.5f, mid)
                for (i in 1..40) {
                    val x = pad * 1.5f + (size.width - pad * 3) * i / 40f
                    val decay = kotlin.math.exp(-i / 9.0).toFloat()
                    val y = mid - (if (i % 2 == 0) 1 else -1) * decay * inner.height * 0.38f
                    drawLine(C.orange, prev, Offset(x, y), 2.5f, StrokeCap.Round)
                    prev = Offset(x, y)
                }
                return@Canvas
            }
            val n = when (type) { 0 -> 1; 1 -> 2; else -> 4 }
            val cols = if (n == 1) 1 else 2
            val rows = if (n == 4) 2 else 1
            val cw = inner.width / cols
            val ch = inner.height / rows
            val rad = min(cw, ch) * 0.42f
            for (i in 0 until n) {
                val cx = pad + cw * (i % cols) + cw / 2
                val cy = pad + ch * (i / cols) + ch / 2
                speaker(Offset(cx, cy), rad)
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(label, color = if (selected) C.orange else C.secondary, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

private fun DrawScope.speaker(c: Offset, r: Float) {
    drawCircle(Color(0xFF0E0E0F), r, c)
    drawCircle(Brush.radialGradient(listOf(Color(0xFF3C3C40), Color(0xFF161618)), c, r), r * 0.9f, c)
    for (k in 1..3) drawCircle(Color(0x22FFFFFF), r * (0.3f + k * 0.18f), c, style = Stroke(1f))
    drawCircle(Brush.radialGradient(listOf(Color(0xFF6A6A70), Color(0xFF1C1C1E)), c - Offset(r * 0.06f, r * 0.06f), r * 0.3f), r * 0.26f, c)
}

// ============================================================================ Pedals

data class PedalLook(val name: String, val brand: String, val onParam: Int, val body: List<Color>, val text: Color, val led: Color)

val PEDALS = listOf(
    PedalLook("NOISE", "Silencer", P.GATE_ON, listOf(Color(0xFF8E9399), Color(0xFF5B5F64)), Color(0xFF111111), C.green),
    PedalLook("COMP", "Squeeze", P.COMP_ON, listOf(Color(0xFF5E9BFF), Color(0xFF2C5BB8)), Color(0xFFF2F6FF), Color(0xFFFF3B30)),
    PedalLook("WAH", "Sweep", P.WAH_ON, listOf(Color(0xFF3A3A3E), Color(0xFF141416)), Color(0xFFE5E5EA), Color(0xFFFF3B30)),
    PedalLook("OCTAVE", "Lowdown", P.OCT_ON, listOf(Color(0xFFFF6B3D), Color(0xFFB8361A)), Color(0xFFFFF1EA), C.green),
    PedalLook("DRIVE", "Verdant OD", P.DRIVE_ON, listOf(Color(0xFF34C759), Color(0xFF1F7A37)), Color(0xFFF6F6F6), Color(0xFFFF3B30)),
    PedalLook("PHASER", "Swirl", P.PHASER_ON, listOf(Color(0xFFFFCC4D), Color(0xFFC9911A)), Color(0xFF2A1E00), Color(0xFFFF3B30)),
    PedalLook("TREMOLO", "Pulse", P.TREM_ON, listOf(Color(0xFF2E2A26), Color(0xFF15120F)), Color(0xFFF3E7C9), Color(0xFFFFB340)),
    PedalLook("CHORUS", "Aqua Wave", P.CHORUS_ON, listOf(Color(0xFF64D2FF), Color(0xFF1E7FAE)), Color(0xFF06263A), Color(0xFFFF3B30)),
    PedalLook("DELAY", "Tape Echo", P.DELAY_ON, listOf(Color(0xFFD8DBE0), Color(0xFF9AA0A8)), Color(0xFF1B1E22), C.green),
    PedalLook("REVERB", "Cathedral", P.REV_ON, listOf(Color(0xFFBF5AF2), Color(0xFF6E2C96)), Color(0xFFFAF0FF), Color(0xFF64D2FF)),
)

/** A stompbox: tap the footswitch to toggle, tap the body to edit. */
@Composable
fun Stompbox(look: PedalLook, selected: Boolean, onSelect: () -> Unit) {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val on = Rig.on(look.onParam)
    Box(
        Modifier.size(86.dp, 132.dp)
            .shadow(if (selected) 12.dp else 6.dp, RoundedCornerShape(12.dp), spotColor = if (selected) C.orange else Color.Black)
            .clip(RoundedCornerShape(12.dp))
            .background(Brush.verticalGradient(look.body))
            .border(if (selected) 2.dp else 0.5.dp, if (selected) C.orange else Color(0x55000000), RoundedCornerShape(12.dp))
            .clickable(onClick = onSelect)
    ) {
        Column(Modifier.fillMaxSize().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { repeat(3) { MiniKnob() } }
            Spacer(Modifier.height(6.dp))
            // unslop-anything-ignore status-dot -- real status (amp pilot lamp / pedal LED / beat), not decoration
            val glow by animateFloatAsState(if (on) 1f else 0f, androidx.compose.animation.core.tween(220), label = "led")
            Box(Modifier.size(7.dp).drawBehind { if (glow > 0f) drawCircle(look.led.copy(alpha = 0.45f * glow), size.minDimension * (0.5f + 1.1f * glow)) }
                .clip(CircleShape).background(androidx.compose.ui.graphics.lerp(Color(0xFF3A1010), look.led, glow)))
            Spacer(Modifier.height(4.dp))
            Text(look.brand, color = look.text.copy(alpha = 0.8f), fontSize = 9.sp, fontStyle = FontStyle.Italic, maxLines = 1)
            Text(look.name, color = look.text, fontSize = 13.sp, fontWeight = FontWeight.Black, letterSpacing = 0.8.sp, maxLines = 1)
            Spacer(Modifier.weight(1f))
            // Footswitch
            Box(
                Modifier.size(30.dp).shadow(3.dp, CircleShape).clip(CircleShape)
                    .background(Brush.radialGradient(listOf(Color(0xFFF2F2F7), Color(0xFF8E8E93))))
                    .clickable {
                        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm)
                        Rig.toggle(look.onParam)
                    },
                contentAlignment = Alignment.Center,
            ) { Box(Modifier.size(18.dp).clip(CircleShape).background(Brush.radialGradient(listOf(Color(0xFFD1D1D6), Color(0xFF6C6C70))))) }
        }
    }
}

@Composable
private fun MiniKnob() {
    Canvas(Modifier.size(14.dp)) {
        drawCircle(Color(0xFF111111), size.minDimension / 2, center)
        drawLine(Color.White, center, center + Offset(0f, -size.minDimension / 2.4f), 1.5f, StrokeCap.Round)
    }
}

/** Planks and velcro behind the pedals. */
fun Modifier.pedalboard() = this.clip(RoundedCornerShape(16.dp))
    .background(Brush.verticalGradient(listOf(Color(0xFF2A2522), Color(0xFF171412))))
    .drawBehind {
        val rows = 4
        for (i in 1 until rows) {
            val y = size.height * i / rows
            drawLine(Color(0x33000000), Offset(0f, y), Offset(size.width, y), 2f)
            drawLine(Color(0x11FFFFFF), Offset(0f, y + 2), Offset(size.width, y + 2), 1f)
        }
    }

// ============================================================================ Looper

@Composable
fun LooperRing(state: Int, position: Float, onPress: () -> Unit, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val color = when (state) { 1 -> C.red; 2 -> C.green; 3 -> C.orange; else -> C.card3 }
    Box(modifier.size(150.dp).clip(CircleShape).clickable(onClick = onPress), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val s = 10.dp.toPx()
            drawCircle(C.card2, size.minDimension / 2 - s / 2, style = Stroke(s))
            if (state in 1..3) drawArc(color, -90f, 360f * position, false, Offset(s / 2, s / 2), Size(size.width - s, size.height - s),
                style = Stroke(s, cap = StrokeCap.Round))
            drawCircle(Brush.verticalGradient(listOf(Color(0xFF3A3A3C), Color(0xFF1C1C1E))), size.minDimension / 2 - s * 2)
        }
        content()
    }
}

/** A tiny drawing of the amp a preset uses, as its list avatar. */
@Composable
fun MiniAmp(look: AmpLook, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width; val h = size.height
        drawRoundRect(look.tolex, Offset(0f, h * 0.1f), Size(w, h * 0.8f), CornerRadius(w * 0.14f))
        drawRoundRect(look.grille, Offset(w * 0.1f, h * 0.18f), Size(w * 0.8f, h * 0.38f), CornerRadius(w * 0.06f))
        drawRoundRect(look.piping, Offset(w * 0.1f, h * 0.18f), Size(w * 0.8f, h * 0.38f), CornerRadius(w * 0.06f), style = Stroke(w * 0.03f))
        drawRoundRect(Brush.verticalGradient(look.panel, h * 0.62f, h * 0.82f), Offset(w * 0.1f, h * 0.62f), Size(w * 0.8f, h * 0.2f), CornerRadius(w * 0.04f))
        for (k in 0 until 4) drawCircle(Color(0xFF111111), w * 0.045f, Offset(w * (0.22f + k * 0.18f), h * 0.72f))
        drawCircle(look.lamp, w * 0.035f, Offset(w * 0.83f, h * 0.27f))
    }
}
