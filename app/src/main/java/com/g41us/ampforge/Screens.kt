package com.g41us.ampforge

import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.viewinterop.AndroidView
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
    var loopState by mutableStateOf(0)
    var loopPos by mutableStateOf(0f)
    var loopLen by mutableStateOf(0f)
    var loopUndo by mutableStateOf(false)
    var beat by mutableStateOf(0)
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
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val on = Amp.on
    val glow by animateFloatAsState(if (on) 1f else 0f, label = "glow")
    Box(
        Modifier.size(56.dp).shadow((14 * glow).dp, CircleShape, ambientColor = C.orange, spotColor = C.orange)
            .clip(CircleShape)
            .background(if (on) Brush.verticalGradient(listOf(Color(0xFFFFB340), Color(0xFFFF6A1F))) else SolidColor(C.card2))
            .clickable {
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm)
                if (on || Amp.starting) Amp.turnOff(ctx) else if (PermissionGate.check()) Amp.turnOn(ctx)
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.power, "Power", tint = if (on) Color.White else if (Amp.starting) C.orange else C.secondary, modifier = Modifier.size(26.dp))
    }
}

/** Red record dot; turns into a stop square with a running timer while recording. */
@Composable
fun RecordButton(offerVideo: Boolean = false) {
    val ctx = LocalContext.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val rec = Takes.recording
    var choosing by remember { mutableStateOf(false) }
    val start = { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm); Takes.toggle(ctx) }
    Box {
    androidx.compose.material3.DropdownMenu(choosing, { choosing = false }, containerColor = C.card2) {
        androidx.compose.material3.DropdownMenuItem({ Text("Audio", color = C.label) }, { choosing = false; start() },
            leadingIcon = { Icon(Icons.headphones, null, tint = C.label, modifier = Modifier.size(20.dp)) })
        androidx.compose.material3.DropdownMenuItem({ Text("Video", color = C.label) }, { choosing = false; VideoTake.open = true },
            leadingIcon = { Icon(Icons.camera, null, tint = C.label, modifier = Modifier.size(20.dp)) })
    }
    Row(
        Modifier.height(44.dp).clip(CircleShape).background(if (rec) C.red.copy(alpha = 0.18f) else C.card2)
            .clickable { if (offerVideo && !rec) choosing = true else start() }.padding(horizontal = 12.dp)
            .semantics { contentDescription = if (rec) "Stop recording" else "Record" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(if (rec) 14.dp else 18.dp).clip(if (rec) RoundedCornerShape(3.dp) else CircleShape).background(C.red))
        if (rec) {
            Spacer(Modifier.width(8.dp))
            val t = Takes.seconds.toInt()
            Text("%d:%02d".format(t / 60, t % 60), color = C.red, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, style = Tabular)
        }
    }
    }
}

/** Shown after a take is saved. */
@Composable
fun SavedTakeCard(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val f = Takes.last ?: return
    Row(
        modifier.fillMaxWidth().shadow(12.dp, RoundedCornerShape(16.dp)).clip(RoundedCornerShape(16.dp)).background(C.card2)
            .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Recording saved", color = C.label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(f.nameWithoutExtension, color = C.secondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconPill(Icons.play, "Play", C.label) { Takes.play(ctx, f) }
        IconPill(Icons.share, "Share", C.label) { Takes.share(ctx, f) }
        IconPill(Icons.close, "Dismiss", C.secondary) { Takes.last = null }
    }
}

@Composable
private fun IconPill(icon: ImageVector, label: String, tint: Color, onClick: () -> Unit) {
    Box(Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = tint, modifier = Modifier.size(20.dp))
    }
}

// ============================================================================ Rig

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RigScreen(pad: PaddingValues, r: Readings) {
    var picker by remember { mutableStateOf<String?>(null) }
    var pedal by rememberSaveable { mutableIntStateOf(4) }
    val scope = rememberCoroutineScope()
    val model = Rig[P.AMP_MODEL].toInt().coerceIn(0, 4)
    val pager = rememberPagerState(initialPage = model) { AMPS.size }
    LaunchedEffect(pager.settledPage) {
        if (pager.settledPage != Rig[P.AMP_MODEL].toInt()) {
            Rig.set(P.AMP_MODEL, pager.settledPage.toFloat())
            if (pager.settledPage == P.MODEL_NEURAL && Rig.modelName == null) picker = "models"
        }
    }
    LaunchedEffect(model) { if (pager.currentPage != model && !pager.isScrollInProgress) pager.animateScrollToPage(model) }

    ScreenColumn(pad) {
        LargeTitle("AmpForge", Rig.presetName) {
            Row(verticalAlignment = Alignment.CenterVertically) { RecordButton(); Spacer(Modifier.width(10.dp)); PowerButton() }
        }
        Spacer(Modifier.height(12.dp))
        StatusCard(r)

        // ---- Amp
        SectionHeader("Amp", AMPS[model].tagline) { Toggle(Rig.on(P.AMP_ON), { Rig.toggle(P.AMP_ON) }) }
        HorizontalPager(pager, Modifier.fillMaxWidth(), pageSpacing = 16.dp) { page ->
            val look = AMPS[page]
            val logo = if (page == P.MODEL_NEURAL) Rig.modelName?.removeSuffix(".nam") ?: "Neural" else look.name
            AmpView(look, logo, lit = Amp.on, enabled = Rig.on(P.AMP_ON))
        }
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            AMPS.forEachIndexed { i, _ ->
                Box(Modifier.padding(3.dp).size(if (i == pager.currentPage) 8.dp else 6.dp).clip(CircleShape)
                    .background(if (i == pager.currentPage) C.orange else C.card3))
            }
        }
        Text("Swipe the grille for more amps", color = C.secondary, fontSize = 12.sp,
            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
        if (model == P.MODEL_NEURAL) {
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.card).clickable { picker = "models" }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.folder, null, tint = C.orange, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(Rig.modelName?.removeSuffix(".nam") ?: "Choose a captured amp", color = C.label, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (Rig.loading) "Loading…" else ".nam capture · free on tone3000.com", color = C.secondary, fontSize = 12.sp)
                }
                Icon(Icons.chevron, null, tint = C.tertiary, modifier = Modifier.size(16.dp))
            }
        }

        // ---- Second amp
        Spacer(Modifier.height(12.dp))
        Card {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Second amp", color = C.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        Text(if (Rig[P.DUAL_MODE] > 0.5f) "Left and right for a wide stereo sound" else "Blended with the main amp", color = C.secondary, fontSize = 13.sp)
                    }
                    Toggle(Rig.on(P.DUAL_ON), { Rig.toggle(P.DUAL_ON) })
                }
                if (Rig.on(P.DUAL_ON)) {
                    Spacer(Modifier.height(12.dp))
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AMPS.take(4).forEachIndexed { i, a -> Chip(a.name, Rig[P.AMP_B].toInt() == i) { Rig.set(P.AMP_B, i.toFloat()) } }
                    }
                    Spacer(Modifier.height(12.dp))
                    Segmented(listOf("Blend", "Stereo split"), if (Rig[P.DUAL_MODE] > 0.5f) 1 else 0, { Rig.set(P.DUAL_MODE, it.toFloat()) })
                    Spacer(Modifier.height(12.dp))
                    KnobRow {
                        Knob("Gain", Rig[P.AMP_B_GAIN], { Rig.set(P.AMP_B_GAIN, it) })
                        if (Rig[P.DUAL_MODE] < 0.5f) Knob("Blend", Rig[P.DUAL_BLEND], { Rig.set(P.DUAL_BLEND, it) }, format = { "${(it * 10).roundToInt()}%" })
                    }
                    Text("Use headphones to hear the stereo split.", color = C.secondary, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                }
            }
        }

        // ---- Cabinet
        val cab = Rig[P.CAB_TYPE].toInt()
        SectionHeader("Cabinet", cabSubtitle(cab)) { Toggle(Rig.on(P.CAB_ON), { Rig.toggle(P.CAB_ON) }) }
        Card {
            Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf("1×12", "2×12", "4×12", "IR").forEachIndexed { i, label ->
                    CabView(i, cab == i && Rig.on(P.CAB_ON), if (i == 3) (Rig.irName?.removeSuffix(".wav") ?: "Load IR") else label, {
                        if (i == P.CAB_CUSTOM && Rig.irName == null) picker = "irs"
                        else if (i == P.CAB_CUSTOM && cab == P.CAB_CUSTOM) picker = "irs"
                        else Rig.set(P.CAB_TYPE, i.toFloat())
                        if (!Rig.on(P.CAB_ON)) Rig.set(P.CAB_ON, 1f)
                    }, Modifier.weight(1f))
                }
            }
        }

        // ---- Pedalboard
        SectionHeader("Pedalboard", "Stomp the footswitch, tap a pedal to edit it")
        Row(
            Modifier.fillMaxWidth().pedalboard().horizontalScroll(rememberScrollState()).padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PEDALS.forEachIndexed { i, look -> Stompbox(look, pedal == i) { pedal = i } }
        }
        Spacer(Modifier.height(12.dp))
        val look = PEDALS[pedal]
        val tint = look.body.first()
        Card {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(look.brand, color = C.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        Text(look.name.lowercase().replaceFirstChar { it.uppercase() }, color = C.secondary, fontSize = 13.sp)
                    }
                    Toggle(Rig.on(look.onParam), { Rig.toggle(look.onParam) })
                }
                Spacer(Modifier.height(14.dp))
                KnobRow {
                    when (look.onParam) {
                        P.GATE_ON -> {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Knob("Threshold", Rig[P.GATE_THRESH], { Rig.set(P.GATE_THRESH, it) }, -90f, -20f, -62f, tint, size = 52.dp, format = { "%.0f dB".format(it) })
                                Spacer(Modifier.height(8.dp))
                                Knob("De-hiss", Rig[P.DEHISS], { Rig.set(P.DEHISS, it) }, default = 6f, accent = tint, size = 52.dp,
                                    format = { if (it < 0.05f) "Off" else "%.1f".format(it) })
                            }
                            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                                Text("Hum cut", color = C.label, fontSize = 14.sp)
                                Spacer(Modifier.height(6.dp))
                                Segmented(listOf("Off", "50 Hz", "60 Hz"), Rig[P.HUM_CUT].toInt().coerceIn(0, 2), { Rig.set(P.HUM_CUT, it.toFloat()) })
                                Spacer(Modifier.height(10.dp))
                                PillButton(if (Rig.learning) "Listening…" else "Learn noise", { Rig.learnNoise() },
                                    tint = C.green, icon = if (Rig.learning) null else Icons.cable)
                                Spacer(Modifier.height(8.dp))
                                Text("The gate now follows your rig's noise by itself. De-hiss quiets the fizz under notes.",
                                    color = C.secondary, fontSize = 12.sp)
                            }
                        }
                        P.DRIVE_ON -> {
                            Knob("Drive", Rig[P.DRIVE_GAIN], { Rig.set(P.DRIVE_GAIN, it) }, default = 4f, accent = tint)
                            Knob("Tone", Rig[P.DRIVE_TONE], { Rig.set(P.DRIVE_TONE, it) }, accent = tint)
                            Knob("Level", Rig[P.DRIVE_LEVEL], { Rig.set(P.DRIVE_LEVEL, it) }, default = 6f, accent = tint)
                        }
                        P.COMP_ON -> {
                            Knob("Sustain", Rig[P.COMP_SUSTAIN], { Rig.set(P.COMP_SUSTAIN, it) }, accent = tint)
                            Knob("Level", Rig[P.COMP_LEVEL], { Rig.set(P.COMP_LEVEL, it) }, accent = tint)
                        }
                        P.WAH_ON -> {
                            Knob("Position", Rig[P.WAH_POS] * 10, { Rig.set(P.WAH_POS, it / 10f) }, default = 5f, accent = tint,
                                format = { if (Rig.on(P.WAH_TILT)) "Tilt" else "%.1f".format(it) })
                            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                                Text("Tilt the phone", color = C.label, fontSize = 15.sp)
                                Text("Flat = heel, upright = toe. Or plug in an expression pedal (MIDI).", color = C.secondary, fontSize = 12.sp)
                                Spacer(Modifier.height(6.dp))
                                Toggle(Rig.on(P.WAH_TILT), { Rig.toggle(P.WAH_TILT) })
                            }
                        }
                        P.OCT_ON -> {
                            Knob("Sub", Rig[P.OCT_SUB], { Rig.set(P.OCT_SUB, it) }, default = 6f, accent = tint)
                            Knob("Up", Rig[P.OCT_UP], { Rig.set(P.OCT_UP, it) }, default = 0f, accent = tint)
                            Knob("Fuzz", Rig[P.OCT_FUZZ], { Rig.set(P.OCT_FUZZ, it) }, accent = tint)
                        }
                        P.PHASER_ON -> {
                            Knob("Rate", Rig[P.PHASER_RATE], { Rig.set(P.PHASER_RATE, it) }, default = 3f, accent = tint)
                            Knob("Depth", Rig[P.PHASER_DEPTH], { Rig.set(P.PHASER_DEPTH, it) }, default = 6f, accent = tint)
                        }
                        P.TREM_ON -> {
                            Knob("Speed", Rig[P.TREM_RATE], { Rig.set(P.TREM_RATE, it) }, default = 4f, accent = tint)
                            Knob("Depth", Rig[P.TREM_DEPTH], { Rig.set(P.TREM_DEPTH, it) }, accent = tint)
                        }
                        P.CHORUS_ON -> {
                            Knob("Rate", Rig[P.CHORUS_RATE], { Rig.set(P.CHORUS_RATE, it) }, default = 3f, accent = tint)
                            Knob("Depth", Rig[P.CHORUS_DEPTH], { Rig.set(P.CHORUS_DEPTH, it) }, accent = tint)
                            Knob("Mix", Rig[P.CHORUS_MIX], { Rig.set(P.CHORUS_MIX, it) }, accent = tint)
                        }
                        P.DELAY_ON -> {
                            Knob("Time", Rig[P.DELAY_TIME], { Rig.set(P.DELAY_TIME, it) }, 60f, 1200f, 380f, tint, format = { "${it.roundToInt()} ms" })
                            Knob("Repeats", Rig[P.DELAY_FB], { Rig.set(P.DELAY_FB, it) }, default = 3f, accent = tint)
                            Knob("Mix", Rig[P.DELAY_MIX], { Rig.set(P.DELAY_MIX, it) }, default = 3f, accent = tint)
                        }
                        else -> {
                            Knob("Size", Rig[P.REV_SIZE], { Rig.set(P.REV_SIZE, it) }, accent = tint)
                            Knob("Damp", Rig[P.REV_DAMP], { Rig.set(P.REV_DAMP, it) }, default = 4f, accent = tint)
                            Knob("Mix", Rig[P.REV_MIX], { Rig.set(P.REV_MIX, it) }, default = 2f, accent = tint)
                        }
                    }
                }
            }
        }

        // ---- Levels
        SectionHeader("Levels")
        Card {
            Column(Modifier.padding(16.dp)) {
                KnobRow {
                    Knob("Input", Rig[P.INPUT_GAIN], { Rig.set(P.INPUT_GAIN, it) }, -12f, 24f, 6f, C.orange, format = { "%+.0f dB".format(it) })
                    Knob("Master", Rig[P.MASTER], { Rig.set(P.MASTER, it) }, -40f, 6f, -6f, C.orange, format = { "%+.0f dB".format(it) })
                }
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PillButton("Auto level", { autoLevel() }, tint = C.label)
                    Spacer(Modifier.width(10.dp))
                    Text("Strum hard for 2 seconds and it sets the input for you.", color = C.secondary, fontSize = 13.sp)
                }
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

@Composable
fun SectionHeader(title: String, subtitle: String? = null, trailing: @Composable (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 10.dp, start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = C.label, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            if (subtitle != null) Text(subtitle, color = C.secondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing?.invoke()
    }
}

private fun looperHint(state: Int) = when (state) {
    0 -> "Tap the circle to record a loop"
    1 -> "Recording · tap to close the loop"
    2 -> "Playing · tap to layer more"
    3 -> "Overdubbing · tap to stop layering"
    else -> "Stopped · tap to play from the top"
}

@Composable
fun LooperCard(r: Readings) {
    Card {
        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            LooperRing(r.loopState, r.loopPos, { Native.looper(1) }) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        when (r.loopState) { 0 -> "REC"; 1 -> "PLAY"; 2 -> "DUB"; 3 -> "PLAY"; else -> "PLAY" },
                        color = when (r.loopState) { 0 -> C.red; 1, 3 -> C.green; 2 -> C.orange; else -> C.green },
                        fontSize = 26.sp, fontWeight = FontWeight.Black,
                    )
                    Text(if (r.loopLen > 0) "%.1f s".format(r.loopLen) else "up to 60 s", color = C.secondary, fontSize = 12.sp)
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                PillButton(if (r.loopState == 4) "Play" else "Stop", { Native.looper(2) }, tint = C.label)
                PillButton("Undo", { Native.looper(3) }, tint = if (r.loopUndo) C.orange else C.tertiary)
                PillButton("Clear", { Native.looper(4) }, tint = C.red)
            }
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Knob("Loop level", Rig[P.LOOP_LEVEL], { Rig.set(P.LOOP_LEVEL, it) }, default = 7f, accent = C.green, size = 52.dp)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text("Footswitch", color = C.label, fontSize = 15.sp)
                    Text("Volume up = loop, down = stop. Bluetooth page-turner pedals work too.", color = C.secondary, fontSize = 12.sp)
                }
                Toggle(Footswitch.enabled, { Footswitch.set(it) })
            }
            if (!Amp.on) Text("Turn the amp on to use the looper.", color = C.secondary, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
            Text(
                if (Midi.devices.isEmpty()) "MIDI pedals: plug one in over USB. CC 82 = loop, CC 83 = stop."
                else "MIDI: ${Midi.devices.joinToString()} connected. CC 82 = loop, CC 83 = stop, CC 80/81 = next/previous preset.",
                color = if (Midi.devices.isEmpty()) C.secondary else C.green, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp),
            )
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
                Icon(Icons.cable, null, tint = if (input?.external == true) C.green else C.secondary, modifier = Modifier.size(24.dp))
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
                ListRow("Import from files", icon = Icons.folder, iconTint = C.orange, tile = false, divider = items.isNotEmpty(),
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
                PillButton("Browse free models", { onDismiss(); ToneBrowser.open = true })
            }
        }
    }
}

// ============================================================================ Tuner

private val NOTES = listOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")

@Composable
fun TunerBody(r: Readings) {
    var held by remember { mutableStateOf(Triple("–", 0, 0f)) }  // note, octave, cents
    val hz = r.hz
    if (hz in 25f..1500f) {
        val midi = 69 + 12 * log2(hz / 440f)
        val n = midi.roundToInt()
        held = Triple(NOTES[((n % 12) + 12) % 12], n / 12 - 1, (midi - n) * 100)
    }
    val cents by animateFloatAsState(held.third, label = "cents")
    val inTune = hz > 0 && kotlin.math.abs(held.third) < 3
    Column {
        Text("Standard · A = 440 Hz", color = C.secondary, fontSize = 13.sp, modifier = Modifier.padding(start = 4.dp, bottom = 10.dp))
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
                    color = C.secondary, fontSize = 15.sp, style = Tabular,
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

/** Song handed from a preset to the Backing tab. */
/** Presets search and tab, kept while the app is open. */
object PresetSearch {
    var query by mutableStateOf("")
    var results by mutableStateOf<List<MusicRecording>>(emptyList())
    var toneEntries by mutableStateOf<List<OnlineToneEntry>>(emptyList())
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var libraryError by mutableStateOf<String?>(null)
    var searched by mutableStateOf(false)
    var mashup by mutableStateOf<List<String>>(emptyList())
    var generatingId by mutableStateOf<String?>(null)
    var tab by mutableIntStateOf(0)
    var shown = 30
    /** Tones built from online results aren't in any list, so the "Playing now" card remembers them here. */
    var extra by mutableStateOf<List<Preset>>(emptyList())
}

object Backing {
    var request by mutableStateOf<String?>(null)
    /** True once a YouTube page has been opened, so recordings should include it. */
    var loaded = false
}

// ============================================================================ Presets

@Composable
fun PresetsScreen(pad: PaddingValues) {
    val context = LocalContext.current
    var naming by remember { mutableStateOf(false) }
    // Kept outside the screen so a search survives leaving the tab.
    var songQuery by PresetSearch::query
    var onlineResults by PresetSearch::results
    var onlineToneEntries by PresetSearch::toneEntries
    var onlineLoading by PresetSearch::loading
    var onlineError by PresetSearch::error
    var libraryError by PresetSearch::libraryError
    var onlineSearched by PresetSearch::searched
    var generatingId by PresetSearch::generatingId
    val scope = Rig.scope
    var tab by PresetSearch::tab

    ScreenColumn(pad) {
        LargeTitle("Presets", Rig.presetName) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HeaderIcon(Icons.stage, "Stage mode") { Stage.open = true }
                Spacer(Modifier.width(8.dp))
                HeaderIcon(Icons.share, "Share this tone") { ToneShare.share(context, Rig.presetName, Rig.values.toList()) }
                Spacer(Modifier.width(8.dp))
                HeaderIcon(Icons.plus, "Save as preset") { naming = true; tab = 2 }
            }
        }
        val current = remember(Rig.presetName, Rig.userPresets.size) {
            (Rig.userPresets + Rig.builtInPresets + PresetSearch.extra).firstOrNull { it.name == Rig.presetName }
        }
        if (current != null) {
            Spacer(Modifier.height(12.dp))
            Card {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    MiniAmp(AMPS[current.values[P.AMP_MODEL].toInt().coerceIn(0, 4)], Modifier.size(44.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Playing now", color = C.secondary, fontSize = 12.sp)
                        Text(current.name, color = C.label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        current.artist?.let { Text(it, color = C.secondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                    Spacer(Modifier.width(8.dp))
                    PillButton("Backing", { Backing.request = "${current.name} ${current.artist.orEmpty()}".trim() }, tint = C.orange, filled = true, icon = Icons.backing)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Segmented(listOf("Songs", "Styles", "Mine"), tab, { tab = it })
        if (tab == 0) {
            Spacer(Modifier.height(10.dp))
            Card {
                Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("⌕", color = C.orange, fontSize = 24.sp, modifier = Modifier.padding(end = 8.dp))
                    BasicTextField(
                        value = songQuery,
                        onValueChange = { songQuery = it },
                        singleLine = true,
                        textStyle = TextStyle(color = C.label, fontSize = 16.sp),
                        cursorBrush = SolidColor(C.orange),
                        modifier = Modifier.weight(1f),
                        decorationBox = { inner ->
                            if (songQuery.isEmpty()) Text("Search song title or artist", color = C.tertiary, fontSize = 15.sp)
                            inner()
                        },
                    )
                    if (songQuery.isNotEmpty()) {
                        Text("Clear", color = C.orange, fontSize = 13.sp, modifier = Modifier.clickable {
                            songQuery = ""; onlineResults = emptyList(); onlineSearched = false; onlineError = null
                        }.padding(start = 10.dp))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                PillButton(if (onlineLoading) "Searching online…" else "Search online", {
                    if (!onlineLoading && songQuery.isNotBlank()) {
                        onlineLoading = true
                        onlineError = null
                        libraryError = null
                        onlineResults = emptyList()
                        onlineToneEntries = emptyList()
                        onlineSearched = true
                        scope.launch {
                            try {
                                val parts = mashupParts(songQuery)
                                PresetSearch.mashup = if (parts.size >= 2) parts else emptyList()
                                // A mashup is searched song by song: the best few for each.
                                onlineResults = if (parts.size >= 2) parts.flatMap { searchSongs(it).take(4) } else searchSongs(songQuery)
                                try { onlineToneEntries = fetchOnlineToneLibrary() }
                                catch (e: Exception) { libraryError = "Online tone library is unavailable right now." }
                            } catch (e: Exception) {
                                onlineError = "Couldn't reach the song search. Check your connection and try again."
                            } finally { onlineLoading = false }
                        }
                    }
                }, tint = C.orange, filled = true)
            }
            onlineError?.let { Text(it, color = C.red, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp)) }
        }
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
        val allList = when (tab) { 0 -> Rig.songPresets; 1 -> Rig.stylePresets; else -> Rig.userPresets }
        var shown by remember(tab) { mutableIntStateOf(if (tab == PresetSearch.tab) PresetSearch.shown else 30) }
        LaunchedEffect(shown) { PresetSearch.shown = shown }
        val list = if (tab == 0 && songQuery.isNotBlank()) {
            // For a mashup, a preset matching either song counts.
            val parts = mashupParts(songQuery).map { part -> part.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() } }
            Rig.songPresets.filter { p ->
                val searchable = "${p.name} ${p.artist.orEmpty()}".lowercase()
                parts.any { terms -> terms.all { it in searchable } }
            }
        } else allList
        Text(
            when (tab) {
                0 -> if (songQuery.isBlank()) "Tones matched to famous recordings. Tap Backing to play along."
                    else if (list.isEmpty()) "" else if (list.size == 1) "1 tone ready" else "${list.size} tones ready"
                1 -> "Starting points for every style."
                else -> if (list.isEmpty()) "Dial in a sound you love, then tap Save." else "Your saved rigs."
            },
            color = C.secondary, fontSize = 13.sp, modifier = Modifier.padding(start = 4.dp, top = 14.dp, bottom = 8.dp),
        )
        if (tab == 2) {
            PillButton("Paste tone", { ToneShare.paste(context) }, tint = C.label, icon = Icons.plus)
            Spacer(Modifier.height(10.dp))
        }
        if (list.isNotEmpty()) Card {
            Column {
                if (tab == 0 && songQuery.isNotBlank()) {
                    list.groupBy { it.name }.forEach { (title, versions) ->
                        Text(title, color = C.label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.fillMaxWidth().background(C.card2).padding(horizontal = 14.dp, vertical = 9.dp))
                        versions.forEachIndexed { i, p -> PresetRow(p, i < versions.lastIndex, onBacking = { Rig.apply(it); Backing.request = "${it.name} ${it.artist.orEmpty()}".trim() }) }
                    }
                } else {
                    // 300+ songs: draw them in pages so the tab opens instantly.
                    val visible = list.take(shown)
                    visible.forEachIndexed { i, p -> PresetRow(p, i < visible.lastIndex, onBacking = { Rig.apply(it); Backing.request = "${it.name} ${it.artist.orEmpty()}".trim() }) }
                }
            }
        }
        if (list.isNotEmpty() && !(tab == 0 && songQuery.isNotBlank()) && list.size > shown) {
            Spacer(Modifier.height(12.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                PillButton("Show more (${list.size - shown} left)", { shown += 40 })
            }
        } else if (list.isEmpty() && tab == 0 && songQuery.isNotBlank()) {
            Text("Not in the built-in songs yet. Tap Search online to find it.", color = C.secondary, fontSize = 14.sp,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp))
        }

        if (tab == 0 && onlineSearched && PresetSearch.mashup.isNotEmpty()) {
            SectionTitle("Mashup")
            Card {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(PresetSearch.mashup.joinToString(" × ") { w -> w.split(' ').joinToString(" ") { it.replaceFirstChar(Char::uppercase) } },
                            color = C.label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("Finds mashup backing tracks. Tone stays on your current preset; pick a song below to change it.",
                            color = C.secondary, fontSize = 12.sp)
                    }
                    Spacer(Modifier.width(10.dp))
                    PillButton("Play along", { Backing.request = PresetSearch.mashup.joinToString(" x ") }, tint = C.orange, filled = true, icon = Icons.backing)
                }
            }
        }
        if (tab == 0 && onlineSearched && (onlineResults.isNotEmpty() || onlineLoading || onlineError == null)) {
            SectionTitle(if (PresetSearch.mashup.isNotEmpty()) "Songs in the mashup" else "Song matches")
            if (onlineResults.isEmpty() && !onlineLoading && onlineError == null) {
                Text("No recording found. Try just the song title.", color = C.secondary, fontSize = 14.sp,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp))
            }
            libraryError?.let { Text(it, color = C.secondary, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)) }
            if (onlineResults.isNotEmpty()) Card {
                Column {
                    onlineResults.forEachIndexed { i, recording ->
                        val titleKey = normalizeMusicText(recording.title)
                        val artistKey = normalizeMusicText(recording.artist)
                        val localTone = Rig.songPresets.firstOrNull { preset ->
                            normalizeMusicText(preset.name) == titleKey &&
                                normalizeMusicText(preset.artist.orEmpty()).let { it == artistKey || it.contains(artistKey) || artistKey.contains(it) }
                        }
                        val onlineTone = findOnlineTone(onlineToneEntries, recording)
                        // One action per song: load the best tone we have (or build one), then play along.
                        val play: () -> Unit = {
                            when {
                                localTone != null -> { Rig.apply(localTone); Backing.request = "${recording.title} ${recording.artist}" }
                                onlineTone != null -> { onlineTonePreset(onlineTone).let { PresetSearch.extra = listOf(it); Rig.apply(it) }; Backing.request = "${recording.title} ${recording.artist}" }
                                generatingId == null -> {
                                    generatingId = recording.id
                                    scope.launch {
                                        val genres = recording.genre?.let { listOf(it) }
                                            ?: try { fetchMusicBrainzArtistGenres(recording.artistId) } catch (_: Exception) { emptyList() }
                                        val base = generateClosestTone(recording, genres)
                                        // Listen to the real song's preview and shape the tone from it.
                                        val profile = recording.previewUrl?.let { songProfile(context, it) }
                                        val tone = if (profile == null) base
                                            else base.copy(name = "${recording.title} · Matched", values = toneFromProfile(base.values, profile),
                                                artist = "${recording.artist} · matched from the recording")
                                        tone.let { PresetSearch.extra = listOf(it); Rig.apply(it) }
                                        generatingId = null
                                        Backing.request = "${recording.title} ${recording.artist}"
                                    }
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth().clickable(onClick = play).padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(recording.title, color = C.label, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(recording.artist + (recording.firstReleaseDate?.take(4)?.let { " · $it" } ?: ""), color = C.secondary, fontSize = 13.sp,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    when { localTone != null -> "Tone ready"; onlineTone != null -> "Tone ready · ${onlineTone.part}"; recording.previewUrl != null -> "Tone matched from the recording"; else -> "Approximate tone from the genre" },
                                    color = if (localTone != null || onlineTone != null) C.green else C.secondary, fontSize = 12.sp,
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            PillButton(if (generatingId == recording.id) "Building…" else "Play along", play, tint = C.orange, filled = true, icon = Icons.backing)
                        }
                        if (i < onlineResults.lastIndex) Box(Modifier.padding(start = 14.dp).fillMaxWidth().height(0.5.dp).background(C.sep))
                    }
                }
            }
            Text("Tones are approximations, not official artist settings.", color = C.secondary, fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp))
        }
    }
}

private fun normalizeMusicText(value: String) = value.lowercase().filter { it.isLetterOrDigit() }

@Composable
private fun PresetRow(p: Preset, divider: Boolean, onBacking: (Preset) -> Unit) {
    val amp = p.values[P.AMP_MODEL].toInt().coerceIn(0, 4)
    val look = AMPS[amp]
    val current = p.name == Rig.presetName
    Column {
        Row(
            Modifier.fillMaxWidth().clickable { Rig.apply(p) }.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MiniAmp(look, Modifier.size(44.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(p.name, color = if (current) C.orange else C.label, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(listOfNotNull(p.artist, presetSummary(p)).joinToString(" · "), color = C.secondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(6.dp))
            PillButton("Backing", { onBacking(p) }, tint = C.orange)
            if (current) Icon(Icons.check, null, tint = C.orange, modifier = Modifier.size(20.dp))
            if (!p.builtIn) {
                val ctx = LocalContext.current
                Spacer(Modifier.width(4.dp))
                IconPill(Icons.share, "Share", C.label) { ToneShare.share(ctx, p.name, p.values.toList()) }
                IconPill(Icons.trash, "Delete", C.red) { Rig.deletePreset(p) }
            }
        }
        if (divider) Box(Modifier.padding(start = 70.dp).fillMaxWidth().height(0.5.dp).background(C.sep))
    }
}


private fun presetSummary(p: Preset): String {
    val v = p.values
    val amp = AMPS[v[P.AMP_MODEL].toInt().coerceIn(0, 4)].name
    val fx = buildList {
        if (v[P.DRIVE_ON] > 0.5f) add("Drive")
        if (v[P.CHORUS_ON] > 0.5f) add("Chorus")
        if (v[P.DELAY_ON] > 0.5f) add("Delay")
        if (v[P.REV_ON] > 0.5f && v[P.REV_MIX] > 0.5f) add("Reverb")
    }
    return (listOf(amp) + fx).joinToString(" · ")
}

private fun restartYoutubeVideo(webView: WebView, onResult: (Boolean) -> Unit) {
    val script = "(function(){var v=document.querySelector('video');if(!v)return false;try{v.currentTime=0;var p=v.play();if(p&&p.catch)p.catch(function(){});return true;}catch(e){return false;}})();"
    webView.evaluateJavascript(script) { result -> onResult(result == "true") }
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
                ListRow("Import from files", icon = Icons.folder, iconTint = C.orange, tile = false, divider = items.isNotEmpty(), onClick = { importer.launch(arrayOf("*/*")) })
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


/** Search YouTube for a requested song and guitar-practice arrangement; playback stays in YouTube's standard player. */
@Composable
fun BackingTrackSearchScreen(pad: PaddingValues) {
    val ctx = LocalContext.current
    var song by rememberSaveable { mutableStateOf("") }
    var part by rememberSaveable { mutableIntStateOf(0) }
    var searchUrl by rememberSaveable { mutableStateOf<String?>(null) }
    val options = listOf(
        "Backing track",
        "No guitar",
        "Rhythm guitar",
        "Lead guitar",
        "Solo / lead",
        "Bass + drums",
    )
    val terms = listOf(
        "guitar backing track",
        "backing track no guitar",
        "rhythm guitar backing track",
        "lead guitar backing track",
        "guitar solo backing track",
        "bass drums backing track",
    )
    val webView = remember(ctx) {
        WebView(ctx).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
        }
    }
    var playbackMessage by remember { mutableStateOf("") }
    DisposableEffect(webView) {
        onDispose {
            webView.loadUrl("about:blank")
            webView.destroy()
            Backing.loaded = false
            if (Listen.chords) { Listen.chords = false; Listen.stopIfIdle() }
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(webView, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    webView.onResume()
                    webView.resumeTimers()
                }
                Lifecycle.Event.ON_PAUSE -> webView.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        webView.onResume()
        webView.resumeTimers()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            webView.onPause()
            webView.stopLoading()
            webView.destroy()
        }
    }
    // No outer scroll here: the YouTube page scrolls itself, and nesting the two made it impossible to scroll.
    var editing by rememberSaveable { mutableStateOf(true) }
    var speed by rememberSaveable { mutableStateOf(1f) }
    val search = {
        if (song.isNotBlank()) {
            // "Kiss It Better x Purple Rain": two songs together → look for mashup versions.
            val mashup = Regex("\\s(x|vs\\.?|&|\\+|mashup)\\s", RegexOption.IGNORE_CASE).containsMatchIn(" ${song.trim()} ")
            val query = if (mashup) "${song.trim()} mashup ${if (part == 1) "instrumental" else terms[part]}" else "${song.trim()} ${terms[part]}"
            searchUrl = Uri.parse("https://www.youtube.com/results")
                .buildUpon().appendQueryParameter("search_query", query).build().toString()
            editing = false
        }
    }
    // A preset's Backing button lands here with the song filled in.
    LaunchedEffect(Backing.request) {
        Backing.request?.let { song = it; part = 1; Backing.request = null; search() }
    }
    androidx.activity.compose.BackHandler(enabled = searchUrl != null && !editing) {
        if (webView.canGoBack()) webView.goBack() else editing = true
    }
    Column(Modifier.fillMaxSize().padding(pad).padding(horizontal = 16.dp)) {
        if (editing || searchUrl == null) {
            Text(
                "Enter a song and choose the part you want to play over. Results open below in YouTube's player.",
                color = C.secondary, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp, bottom = 12.dp),
            )
            Card {
                Column(Modifier.padding(14.dp)) {
                    BasicTextField(
                        song, { song = it.take(120) }, singleLine = true,
                        textStyle = TextStyle(color = C.label, fontSize = 16.sp),
                        cursorBrush = SolidColor(C.orange),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { search() }),
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.card2).padding(12.dp),
                        decorationBox = { inner ->
                            if (song.isEmpty()) Text("Song, or a mashup: Song A x Song B", color = C.tertiary, fontSize = 16.sp)
                            inner()
                        },
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        options.forEachIndexed { index, label ->
                            Chip(label, part == index) { part = index }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PillButton("Search", search, filled = true, icon = Icons.search)
                        if (searchUrl != null) {
                            Spacer(Modifier.width(10.dp))
                            PillButton("Back to results", { editing = false }, tint = C.label)
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        } else {
            // Compact bar so the player gets the screen.
            Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(10.dp)).background(C.card).clickable { editing = true }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.search, null, tint = C.secondary, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("${song.trim()} · ${options[part]}", color = C.label, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(8.dp))
                Box(
                    Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)).background(C.card).clickable {
                        restartYoutubeVideo(webView) { restarted ->
                            playbackMessage = if (restarted) "Restarted from 0:00." else "Open a video first, then restart."
                        }
                    },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.restart, "Restart track", tint = C.label, modifier = Modifier.size(20.dp)) }
            }
            // The part filter stays one tap away while a video plays.
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                options.forEachIndexed { index, label -> Chip(label, part == index) { part = index; search() } }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Chip("Chords", Listen.chords) {
                    if (Listen.chords) { Listen.chords = false; Listen.stopIfIdle() }
                    else Listen.request(ctx) { ok -> Listen.chords = ok; if (!ok) playbackMessage = "Chords need the screen-recording prompt allowed." }
                }
                listOf(0.5f, 0.75f, 0.9f, 1f).forEach { rate ->
                    Chip(if (rate == 1f) "100%" else "${(rate * 100).toInt()}%", speed == rate) { speed = rate; setYoutubeSpeed(webView, rate) }
                }
            }
            if (Listen.chords) ChordStrip()
            if (playbackMessage.isNotBlank()) {
                LaunchedEffect(playbackMessage) { kotlinx.coroutines.delay(2500); playbackMessage = "" }
                Text(playbackMessage, color = C.secondary, fontSize = 12.sp, modifier = Modifier.padding(bottom = 6.dp))
            }
        }
        if (searchUrl != null) {
            AndroidView(
                factory = { webView },
                // Fills whatever is left above the tab bar; the page scrolls inside it.
                modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(12.dp)),
                update = { view ->
                    val url = searchUrl
                    if (url != null && view.tag != url) {
                        view.tag = url
                        view.loadUrl(url)
                        Backing.loaded = true
                    }
                },
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

// ============================================================================ Practice tab

object PracticeTab { var section by mutableStateOf(0) }

@Composable
fun PracticeScreen(pad: PaddingValues, r: Readings) {
    ScreenColumn(pad) {
        LargeTitle("Practice")
        Spacer(Modifier.height(12.dp))
        Segmented(listOf("Tuner", "Drums", "Looper"), PracticeTab.section, { PracticeTab.section = it })
        Spacer(Modifier.height(16.dp))
        when (PracticeTab.section) {
            0 -> TunerBody(r)
            1 -> DrumsCard(r.beat)
            else -> {
                Text(looperHint(r.loopState), color = C.secondary, fontSize = 13.sp, modifier = Modifier.padding(start = 4.dp, bottom = 10.dp))
                LooperCard(r)
            }
        }
    }
}

// ============================================================================ Studio tab

@Composable
fun StudioScreen(pad: PaddingValues) {
    val ctx = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    val items = remember(version, Takes.last, Takes.recording) { Takes.list(ctx) }
    ScreenColumn(pad) {
        LargeTitle("Studio")
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StudioTile(
                if (Takes.recording) "Stop" else "Record audio",
                if (Takes.recording) "%d:%02d".format(Takes.seconds.toInt() / 60, Takes.seconds.toInt() % 60) else "Amp, pedals and backing track",
                C.red, Modifier.weight(1f),
            ) { Takes.toggle(ctx) }
            StudioTile("Record video", "MP4 · camera with your amp sound", C.orange, Modifier.weight(1f)) { VideoTake.open = true }
        }
        if (!Amp.on) Text("Turn the amp on first (power button on the Rig tab).", color = C.secondary, fontSize = 13.sp,
            modifier = Modifier.padding(start = 4.dp, top = 10.dp))
        SectionHeader("My recordings")
        if (items.isEmpty()) Text("Takes you record show up here, ready to play or share.", color = C.secondary, fontSize = 15.sp,
            modifier = Modifier.padding(start = 4.dp))
        else Card {
            Column {
                items.forEachIndexed { i, f ->
                    val secs = remember(f) { Takes.length(f) }
                    ListRow(f.nameWithoutExtension.removePrefix("AmpForge "), (if (f.extension == "mp4") "Video" else "Audio") + " · %d:%02d".format(secs / 60, secs % 60),
                        icon = if (f.extension == "mp4") Icons.camera else Icons.backing, iconTint = if (f.extension == "mp4") C.orange else C.red,
                        divider = i < items.lastIndex, onClick = { Takes.play(ctx, f) }, trailing = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconPill(Icons.share, "Share", C.label) { Takes.share(ctx, f) }
                                IconPill(Icons.trash, "Delete", C.red) { f.delete(); if (Takes.last == f) Takes.last = null; version++ }
                            }
                        })
                }
            }
        }
    }
}

@Composable
private fun StudioTile(title: String, subtitle: String, tint: Color, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.height(132.dp).clip(RoundedCornerShape(20.dp)).background(C.card).clickable(onClick = onClick).padding(16.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Box(Modifier.size(44.dp).clip(CircleShape).background(tint.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
            if (title == "Stop") Box(Modifier.size(16.dp).clip(RoundedCornerShape(3.dp)).background(tint))
            else if (title == "Record video") Icon(Icons.camera, null, tint = tint, modifier = Modifier.size(22.dp))
            else Box(Modifier.size(20.dp).clip(CircleShape).background(tint))
        }
        Column {
            Text(title, color = C.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = C.secondary, fontSize = 12.sp, maxLines = 2)
        }
    }
}

// ============================================================================ Play along

/** Opened from a song's Backing button: the song's tone is loaded, the backing plays, and you can record both. */
object Jam { var open by mutableStateOf(false) }

@Composable
fun JamScreen() {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    androidx.activity.compose.BackHandler { Jam.open = false }
    Column(Modifier.fillMaxSize().background(C.bg).clickable(enabled = false) {}.windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(C.card2).clickable { Jam.open = false }, contentAlignment = Alignment.Center) {
                Icon(Icons.close, "Close", tint = C.label, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Play along", color = C.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text(Rig.presetName, color = C.orange, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!Amp.on) { PowerButton(); Spacer(Modifier.width(8.dp)) }
            val ctx = LocalContext.current
            PillButton(if (ToneMatch.running) "Listening…" else "Match tone", {
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm)
                ToneMatch.start(ctx, Rig.presetName)
            }, tint = C.label)
            Spacer(Modifier.width(8.dp))
            RecordButton(offerVideo = true)
        }
        Box(Modifier.weight(1f)) { BackingTrackSearchScreen(PaddingValues(0.dp)) }
    }
}

/** Quiet round icon button for screen headers. */
@Composable
fun HeaderIcon(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clip(CircleShape).background(C.card2).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = C.label, modifier = Modifier.size(20.dp))
    }
}
