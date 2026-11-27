package com.g41us.ampforge

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sin

/** Live readings from the engine, refreshed by the poll loop in MainActivity. */
class Readings {
    var hz by mutableStateOf(0f)
    var level by mutableStateOf(0f)
    var inPeak by mutableStateOf(0f)
    var outPeak by mutableStateOf(0f)
    var load by mutableStateOf(0f)
    var latency by mutableStateOf(0f)
}

@Composable
fun ScreenColumn(pad: PaddingValues, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(pad).padding(horizontal = 16.dp),
        content = { content(); Spacer(Modifier.height(24.dp)) },
    )
}

@Composable
fun LargeTitle(text: String, subtitle: String? = null, trailing: @Composable (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(text, color = C.label, fontSize = 34.sp, fontWeight = FontWeight.Bold)
            if (subtitle != null) Text(subtitle, color = C.orange, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing?.invoke()
    }
}

@Composable
fun PowerButton() {
    val ctx = LocalContext.current
    val on = Amp.on
    val glow by animateFloatAsState(if (on) 1f else 0f, label = "glow")
    Box(
        Modifier.size(56.dp).shadow((14 * glow).dp, CircleShape, ambientColor = C.orange, spotColor = C.orange)
            .clip(CircleShape)
            .background(if (on) Brush.verticalGradient(listOf(Color(0xFFFFB340), Color(0xFFFF6A1F))) else SolidColor(C.card2))
            .clickable { if (on || Amp.starting) Amp.turnOff(ctx) else if (PermissionGate.check()) Amp.turnOn(ctx) },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.power, "Power", tint = if (on) Color.White else if (Amp.starting) C.orange else C.secondary, modifier = Modifier.size(26.dp))
    }
}

// ============================================================================ Rig

@Composable
fun RigScreen(pad: PaddingValues, r: Readings) {
    var picker by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    ScreenColumn(pad) {
        LargeTitle("AmpForge", Rig.presetName) { PowerButton() }
        Spacer(Modifier.height(12.dp))
        StatusCard(r)

        Pedal("Input & Output", null, C.blue, Icons.cable) {
            KnobRow {
                Knob("Input", Rig[P.INPUT_GAIN], { Rig.set(P.INPUT_GAIN, it) }, -12f, 24f, 6f, C.blue, format = { "%+.0f dB".format(it) })
                Knob("Gate", Rig[P.GATE_THRESH], { Rig.set(P.GATE_THRESH, it) }, -90f, -20f, -62f, C.blue, format = { if (Rig.on(P.GATE_ON)) "%.0f dB".format(it) else "Off" })
                Knob("Master", Rig[P.MASTER], { Rig.set(P.MASTER, it) }, -40f, 6f, -6f, C.blue, format = { "%+.0f dB".format(it) })
            }
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Noise gate", color = C.label, fontSize = 15.sp, modifier = Modifier.weight(1f))
                Toggle(Rig.on(P.GATE_ON), { Rig.toggle(P.GATE_ON) })
            }
        }

        Pedal("Overdrive", "Mid-hump boost", C.green, Icons.rig, P.DRIVE_ON) {
            KnobRow {
                Knob("Drive", Rig[P.DRIVE_GAIN], { Rig.set(P.DRIVE_GAIN, it) }, default = 4f, accent = C.green)
                Knob("Tone", Rig[P.DRIVE_TONE], { Rig.set(P.DRIVE_TONE, it) }, accent = C.green)
                Knob("Level", Rig[P.DRIVE_LEVEL], { Rig.set(P.DRIVE_LEVEL, it) }, default = 6f, accent = C.green)
            }
        }

        val model = Rig[P.AMP_MODEL].toInt()
        Pedal("Amp", ampSubtitle(model), C.orange, Icons.power, P.AMP_ON) {
            Segmented(listOf("Clean", "Crunch", "Lead", "Metal", "Neural"), model, {
                Rig.set(P.AMP_MODEL, it.toFloat())
                if (it == P.MODEL_NEURAL && Rig.modelName == null) picker = "models"
            })
            if (model == P.MODEL_NEURAL) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.card2).clickable { picker = "models" }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(Rig.modelName?.removeSuffix(".nam") ?: "No model loaded", color = C.label, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (Rig.loading) "Loading…" else "NAM capture · tap to change", color = C.secondary, fontSize = 12.sp)
                    }
                    Icon(Icons.chevron, null, tint = C.tertiary, modifier = Modifier.size(16.dp))
                }
            }
            Spacer(Modifier.height(14.dp))
            KnobRow {
                Knob("Gain", Rig[P.AMP_GAIN], { Rig.set(P.AMP_GAIN, it) })
                Knob("Bass", Rig[P.BASS], { Rig.set(P.BASS, it) })
                Knob("Mid", Rig[P.MID], { Rig.set(P.MID, it) })
            }
            Spacer(Modifier.height(10.dp))
            KnobRow {
                Knob("Treble", Rig[P.TREBLE], { Rig.set(P.TREBLE, it) }, default = 6f)
                Knob("Presence", Rig[P.PRESENCE], { Rig.set(P.PRESENCE, it) })
                Knob("Volume", Rig[P.AMP_VOL], { Rig.set(P.AMP_VOL, it) }, default = 6f)
            }
        }

        val cab = Rig[P.CAB_TYPE].toInt()
        Pedal("Cabinet", cabSubtitle(cab), C.yellow, Icons.presets, P.CAB_ON) {
            Segmented(listOf("1×12", "2×12", "4×12", "IR"), cab, {
                if (it == P.CAB_CUSTOM && Rig.irName == null) picker = "irs" else Rig.set(P.CAB_TYPE, it.toFloat())
            })
            if (cab == P.CAB_CUSTOM) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.card2).clickable { picker = "irs" }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(Rig.irName?.removeSuffix(".wav") ?: "Choose an IR", color = C.label, fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Icon(Icons.chevron, null, tint = C.tertiary, modifier = Modifier.size(16.dp))
                }
            }
        }

        Pedal("Delay", "Analog-style echo", C.blue, Icons.rig, P.DELAY_ON) {
            KnobRow {
                Knob("Time", Rig[P.DELAY_TIME], { Rig.set(P.DELAY_TIME, it) }, 60f, 1200f, 380f, C.blue, format = { "${it.roundToInt()} ms" })
                Knob("Repeats", Rig[P.DELAY_FB], { Rig.set(P.DELAY_FB, it) }, default = 3f, accent = C.blue)
                Knob("Mix", Rig[P.DELAY_MIX], { Rig.set(P.DELAY_MIX, it) }, default = 3f, accent = C.blue)
            }
        }

        Pedal("Reverb", "Room to hall", Color(0xFFBF5AF2), Icons.rig, P.REV_ON) {
            KnobRow {
                Knob("Size", Rig[P.REV_SIZE], { Rig.set(P.REV_SIZE, it) }, accent = Color(0xFFBF5AF2))
                Knob("Damp", Rig[P.REV_DAMP], { Rig.set(P.REV_DAMP, it) }, default = 4f, accent = Color(0xFFBF5AF2))
                Knob("Mix", Rig[P.REV_MIX], { Rig.set(P.REV_MIX, it) }, default = 2f, accent = Color(0xFFBF5AF2))
            }
        }
    }
    picker?.let { kind ->
        LibrarySheet(kind, onDismiss = { picker = null }) { name ->
            picker = null
            scope.launch { if (kind == "models") Rig.setModel(name) else Rig.setIr(name) }
        }
    }
}

private fun ampSubtitle(m: Int) = when (m) {
    0 -> "Sparkling clean"; 1 -> "British crunch"; 2 -> "Singing lead"; 3 -> "Tight high gain"
    else -> Rig.modelName?.removeSuffix(".nam") ?: "Neural capture"
}

private fun cabSubtitle(c: Int) = when (c) {
    0 -> "Open-back 1×12"; 1 -> "British 2×12"; 2 -> "Closed-back 4×12"
    else -> Rig.irName?.removeSuffix(".wav") ?: "Impulse response"
}

@Composable
fun StatusCard(r: Readings) {
    val (input, output) = Amp.resolved()
    Card {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBubble(Icons.cable, if (input?.external == true) C.green else C.card3)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(input?.name ?: "No input", color = C.label, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        when {
                            Amp.starting -> "Starting…"
                            Amp.on -> "%.0f ms latency · DSP %d%%".format(r.latency, (r.load * 100).roundToInt().coerceAtMost(999))
                            else -> "Tap power to play"
                        },
                        color = C.secondary, fontSize = 13.sp,
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            MeterLine("In", r.inPeak)
            Spacer(Modifier.height(8.dp))
            MeterLine("Out", r.outPeak)
            val warn = when {
                Amp.error != null -> Amp.error
                input?.external != true -> "Plug in your iRig to play guitar. The phone mic is only good for testing."
                output?.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && input.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC ->
                    "Use headphones to avoid feedback."
                output?.bluetooth == true -> "Bluetooth adds a lot of delay. Wired headphones feel much better."
                r.load > 0.9f -> "The phone is struggling. Try a lighter model or Stable mode in Settings."
                else -> null
            }
            if (warn != null) {
                Row(Modifier.padding(top = 12.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.yellow.copy(alpha = 0.12f)).padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.warning, null, tint = C.yellow, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(warn, color = C.label, fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
private fun MeterLine(label: String, level: Float) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = C.secondary, fontSize = 12.sp, modifier = Modifier.width(34.dp))
        Meter(level, Modifier.weight(1f))
    }
}

@Composable
fun Pedal(title: String, subtitle: String?, tint: Color, icon: ImageVector, onParam: Int? = null, content: @Composable ColumnScope.() -> Unit) {
    val enabled = onParam == null || Rig.on(onParam)
    Spacer(Modifier.height(12.dp))
    Card {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(if (enabled) tint else C.card3))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, color = C.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    if (subtitle != null) Text(subtitle, color = C.secondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (onParam != null) Toggle(enabled, { Rig.toggle(onParam) }, tint = tint)
            }
            if (enabled) {
                Spacer(Modifier.height(14.dp))
                content()
            }
        }
    }
}

// ============================================================================ Library sheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibrarySheet(kind: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    val items = remember(version) { if (kind == "models") Rig.models() else Rig.irs() }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val name = Rig.import(ctx, uri, kind)
            version++
            if (name != null) onPick(name)
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = C.card, scrimColor = Color(0x99000000)) {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            Text(if (kind == "models") "Amp models" else "Cab IRs", color = C.label, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text(
                if (kind == "models") "Load .nam captures of real amps. Thousands are free on tone3000.com."
                else "Load a .wav impulse response of a speaker cabinet.",
                color = C.secondary, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
            )
            Column(Modifier.clip(RoundedCornerShape(14.dp)).background(C.card2)) {
                ListRow("Import from files", icon = Icons.folder, iconTint = C.blue, divider = items.isNotEmpty(),
                    onClick = { importer.launch(arrayOf("*/*")) })
                items.forEachIndexed { i, n ->
                    val current = n == (if (kind == "models") Rig.modelName else Rig.irName)
                    ListRow(n.substringBeforeLast('.'), divider = i < items.lastIndex, onClick = { onPick(n) }, trailing = {
                        if (current) Icon(Icons.check, null, tint = C.orange, modifier = Modifier.size(20.dp))
                    })
                }
            }
            if (kind == "models") {
                Spacer(Modifier.height(12.dp))
                PillButton("Browse free models", { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.tone3000.com/search?gear=amp"))) })
            }
        }
    }
}

// ============================================================================ Tuner

private val NOTES = listOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")

@Composable
fun TunerScreen(pad: PaddingValues, r: Readings) {
    var held by remember { mutableStateOf(Triple("–", 0, 0f)) }  // note, octave, cents
    val hz = r.hz
    if (hz in 25f..1500f) {
        val midi = 69 + 12 * log2(hz / 440f)
        val n = midi.roundToInt()
        held = Triple(NOTES[((n % 12) + 12) % 12], n / 12 - 1, (midi - n) * 100)
    }
    val cents by animateFloatAsState(held.third, label = "cents")
    val inTune = hz > 0 && kotlin.math.abs(held.third) < 3
    ScreenColumn(pad) {
        LargeTitle("Tuner", "Standard · A = 440 Hz")
        Spacer(Modifier.height(20.dp))
        Card {
            Column(Modifier.fillMaxWidth().padding(vertical = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(260.dp, 150.dp)) {
                    Canvas(Modifier.fillMaxSize()) {
                        val c = Offset(size.width / 2, size.height - 8.dp.toPx())
                        val rad = size.width / 2 - 12.dp.toPx()
                        for (i in -50..50 step 5) {
                            val a = Math.toRadians(-90.0 + i * 1.6)
                            val long = i % 25 == 0
                            val r0 = rad - (if (long) 18 else 10).dp.toPx()
                            drawLine(if (i == 0) C.green else C.card3,
                                Offset(c.x + (r0 * cos(a)).toFloat(), c.y + (r0 * sin(a)).toFloat()),
                                Offset(c.x + (rad * cos(a)).toFloat(), c.y + (rad * sin(a)).toFloat()),
                                (if (long) 3 else 2).dp.toPx(), StrokeCap.Round)
                        }
                        val a = Math.toRadians(-90.0 + cents.coerceIn(-50f, 50f) * 1.6)
                        val col = if (inTune) C.green else if (hz > 0) C.orange else C.card3
                        drawLine(col, c, Offset(c.x + (rad * 0.92f * cos(a)).toFloat(), c.y + (rad * 0.92f * sin(a)).toFloat()), 4.dp.toPx(), StrokeCap.Round)
                        drawCircle(col, 7.dp.toPx(), c)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(held.first, color = if (inTune) C.green else C.label, fontSize = 84.sp, fontWeight = FontWeight.Bold)
                    if (held.first != "–") Text("${held.second}", color = C.secondary, fontSize = 24.sp, modifier = Modifier.padding(bottom = 18.dp))
                }
                Text(
                    when { !Amp.on -> "Turn the amp on to tune"; hz <= 0 -> "Play a string"; else -> "%+.0f cents · %.1f Hz".format(held.third, hz) },
                    color = C.secondary, fontSize = 15.sp,
                )
            }
        }
        SectionTitle("Options")
        Card {
            Column {
                ListRow("Mute output while tuning", divider = false, trailing = {
                    Toggle(Tuner.mute, { Tuner.mute = it })
                })
            }
        }
        SectionTitle("Standard tuning")
        Card {
            Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                listOf("E", "A", "D", "G", "B", "E").forEach {
                    val active = held.first == it && hz > 0
                    Box(Modifier.size(42.dp).clip(CircleShape).background(if (active) C.orange else C.card2), contentAlignment = Alignment.Center) {
                        Text(it, color = C.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
        if (!Amp.on) { Spacer(Modifier.height(20.dp)); Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { PowerButton() } }
    }
}

object Tuner { var mute by mutableStateOf(true) }

// ============================================================================ Presets

@Composable
fun PresetsScreen(pad: PaddingValues) {
    var naming by remember { mutableStateOf(false) }
    ScreenColumn(pad) {
        LargeTitle("Presets") { PillButton("Save", { naming = true }, icon = Icons.plus) }
        if (naming) {
            var text by remember { mutableStateOf("") }
            Spacer(Modifier.height(12.dp))
            Card {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicTextField(text, { text = it.take(40) }, singleLine = true,
                        textStyle = TextStyle(color = C.label, fontSize = 16.sp), cursorBrush = SolidColor(C.orange),
                        modifier = Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(C.card2).padding(12.dp),
                        decorationBox = { inner -> if (text.isEmpty()) Text("Preset name", color = C.tertiary, fontSize = 16.sp); inner() })
                    Spacer(Modifier.width(10.dp))
                    PillButton("Done", { Rig.saveCurrentAs(text); naming = false }, filled = true)
                }
            }
        }
        if (Rig.userPresets.isNotEmpty()) {
            SectionTitle("My presets")
            Card {
                Column {
                    Rig.userPresets.forEachIndexed { i, p ->
                        ListRow(p.name, presetSummary(p), divider = i < Rig.userPresets.lastIndex, onClick = { Rig.apply(p) }, trailing = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (p.name == Rig.presetName) Icon(Icons.check, null, tint = C.orange, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(10.dp))
                                Icon(Icons.trash, "Delete", tint = C.red, modifier = Modifier.size(20.dp).clickable { Rig.deletePreset(p) })
                            }
                        })
                    }
                }
            }
        }
        SectionTitle("Factory")
        Card {
            Column {
                Rig.builtInPresets.forEachIndexed { i, p ->
                    ListRow(p.name, presetSummary(p), divider = i < Rig.builtInPresets.lastIndex, onClick = { Rig.apply(p) }, trailing = {
                        if (p.name == Rig.presetName) Icon(Icons.check, null, tint = C.orange, modifier = Modifier.size(20.dp))
                    })
                }
            }
        }
    }
}

private fun presetSummary(p: Preset): String {
    val v = p.values
    val amp = listOf("Clean", "Crunch", "Lead", "Metal", "Neural")[v[P.AMP_MODEL].toInt().coerceIn(0, 4)]
    val fx = buildList {
        if (v[P.DRIVE_ON] > 0.5f) add("Drive")
        if (v[P.DELAY_ON] > 0.5f) add("Delay")
        if (v[P.REV_ON] > 0.5f && v[P.REV_MIX] > 0.5f) add("Reverb")
    }
    return (listOf(amp) + fx).joinToString(" · ")
}

// ============================================================================ Settings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(pad: PaddingValues, r: Readings) {
    val ctx = LocalContext.current
    var devicePicker by remember { mutableStateOf<String?>(null) }
    var library by remember { mutableStateOf<String?>(null) }
    val (input, output) = Amp.resolved()
    ScreenColumn(pad) {
        LargeTitle("Settings")
        SectionTitle("Audio")
        Card {
            Column {
                ListRow("Input", if (Amp.inputChoice == 0) "Automatic · ${input?.name ?: "none"}" else input?.name, Icons.cable, C.green,
                    trailing = { Icon(Icons.chevron, null, tint = C.tertiary, modifier = Modifier.size(16.dp)) }, onClick = { devicePicker = "in" })
                ListRow("Output", if (Amp.outputChoice == 0) "Automatic · ${output?.name ?: "none"}" else output?.name, Icons.headphones, C.blue,
                    trailing = { Icon(Icons.chevron, null, tint = C.tertiary, modifier = Modifier.size(16.dp)) }, onClick = { devicePicker = "out" })
                Column(Modifier.padding(16.dp)) {
                    Text("Buffer", color = C.label, fontSize = 16.sp)
                    Spacer(Modifier.height(8.dp))
                    Segmented(listOf("Lowest latency", "Stable"), if (Amp.lowLatency) 0 else 1, { Amp.lowLatency = it == 0; Amp.saveChoices() })
                    Text(
                        if (Amp.on) Native.describe() + " · %.0f ms".format(r.latency) else "Use Stable if you hear crackles.",
                        color = C.secondary, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
        SectionTitle("Library")
        Card {
            Column {
                ListRow("Amp models", "${Rig.models().size} imported · .nam", Icons.power, C.orange,
                    trailing = { Icon(Icons.chevron, null, tint = C.tertiary, modifier = Modifier.size(16.dp)) }, onClick = { library = "models" })
                ListRow("Cab IRs", "${Rig.irs().size} imported · .wav", Icons.presets, C.yellow, divider = false,
                    trailing = { Icon(Icons.chevron, null, tint = C.tertiary, modifier = Modifier.size(16.dp)) }, onClick = { library = "irs" })
            }
        }
        SectionTitle("App")
        Card { UpdateRow() }
        Text("AmpForge ${BuildConfig.VERSION_NAME}", color = C.tertiary, fontSize = 13.sp, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 18.dp))
    }

    devicePicker?.let { which ->
        val list = if (which == "in") Amp.inputs else Amp.outputs
        val chosen = if (which == "in") Amp.inputChoice else Amp.outputChoice
        ModalBottomSheet(onDismissRequest = { devicePicker = null }, containerColor = C.card) {
            Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                Text(if (which == "in") "Input" else "Output", color = C.label, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(bottom = 12.dp))
                Column(Modifier.clip(RoundedCornerShape(14.dp)).background(C.card2)) {
                    val all = listOf(Device(0, "Automatic", -1)) + list
                    all.forEachIndexed { i, d ->
                        ListRow(d.name, if (d.id == 0) "Prefers your iRig or headphones" else null, divider = i < all.lastIndex, onClick = {
                            if (which == "in") Amp.inputChoice = d.id else Amp.outputChoice = d.id
                            Amp.saveChoices(); devicePicker = null
                        }, trailing = { if (d.id == chosen) Icon(Icons.check, null, tint = C.orange, modifier = Modifier.size(20.dp)) })
                    }
                }
            }
        }
    }
    library?.let { kind -> ManageLibrarySheet(kind) { library = null } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManageLibrarySheet(kind: String, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    val items = remember(version) { if (kind == "models") Rig.models() else Rig.irs() }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch { Rig.import(ctx, uri, kind); version++ }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = C.card) {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            Text(if (kind == "models") "Amp models" else "Cab IRs", color = C.label, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(bottom = 12.dp))
            Column(Modifier.clip(RoundedCornerShape(14.dp)).background(C.card2)) {
                ListRow("Import from files", icon = Icons.folder, iconTint = C.blue, divider = items.isNotEmpty(), onClick = { importer.launch(arrayOf("*/*")) })
                items.forEachIndexed { i, n ->
                    ListRow(n.substringBeforeLast('.'), divider = i < items.lastIndex, trailing = {
                        Icon(Icons.trash, "Delete", tint = C.red, modifier = Modifier.size(20.dp).clickable {
                            if (kind == "models") Rig.deleteModel(n) else Rig.deleteIr(n); version++
                        })
                    })
                }
            }
        }
    }
}

@Composable
private fun UpdateRow() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    ListRow("Check for updates", status.ifEmpty { null }, Icons.update, C.blue, divider = false, trailing = {
        if (!busy) PillButton("Check", {
            busy = true
            status = "Checking…"
            scope.launch {
                try {
                    val info = withContext(Dispatchers.IO) { Updates.latest() }
                    if (info == null) status = "You're on the latest version." else {
                        val apk = withContext(Dispatchers.IO) { Updates.download(ctx, info) { p -> status = if (p >= 0) "Downloading $p%" else "Downloading…" } }
                        status = "Installing…"
                        if (!Updates.install(ctx, apk)) status = "Allow AmpForge to install updates, then tap Check again."
                    }
                } catch (e: Exception) {
                    status = e.message ?: "Couldn't check for updates."
                }
                busy = false
            }
        })
    })
}
