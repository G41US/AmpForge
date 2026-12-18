package com.g41us.ampforge

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.compose.animation.togetherWith
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private var pendingStart = false
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true && pendingStart) Amp.turnOn(this)
        else if (granted[Manifest.permission.RECORD_AUDIO] == false) Amp.error = "AmpForge needs microphone access to hear your guitar."
        pendingStart = false
    }

    private val projectionConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        Listen.onConsent(this, result.resultCode, result.data)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        Rig.init(this)
        Amp.init(this)
        Footswitch.init(this)
        Stage.load(this)
        runCatching { Midi.init(this) }
        Listen.ask = {
            val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
            projectionConsent.launch(mpm.createScreenCaptureIntent())
        }
        setContent { App(::ensurePermission) }
    }

    /** Returns true when the mic can be used now; otherwise asks and starts once granted. */
    private fun ensurePermission(): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true
        pendingStart = true
        val ask = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) ask += Manifest.permission.POST_NOTIFICATIONS
        permissions.launch(ask.toTypedArray())
        return false
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
        Footswitch.handle(event) || super.dispatchKeyEvent(event)

    override fun onResume() {
        super.onResume()
        Amp.refreshDevices()
    }
}

object PermissionGate { var check: () -> Boolean = { true } }

private data class Tab(val title: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)

private val TABS = listOf(Tab("Rig", Icons.rig), Tab("Practice", Icons.tuner), Tab("Studio", Icons.camera),
    Tab("Presets", Icons.presets), Tab("Settings", Icons.settings))

@Composable
fun App(ensurePermission: () -> Boolean) {
    PermissionGate.check = ensurePermission
    var tab by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(Backing.request) { if (Backing.request != null) Jam.open = true }
    val r = remember { Readings() }
    val buf = remember { FloatArray(6) }
    val loop = remember { FloatArray(4) }

    LaunchedEffect(Unit) {
        while (true) {
            Native.poll(buf, tab == 1 && PracticeTab.section == 0)
            r.hz = buf[0]; r.level = buf[1]; r.inPeak = buf[2]; r.outPeak = buf[3]; r.load = buf[4]; r.latency = buf[5]
            if (Takes.recording) Takes.seconds = Native.recSeconds()
            r.beat = Native.drumBeat()
            Native.looperPoll(loop)
            r.loopState = loop[0].toInt(); r.loopPos = loop[1]; r.loopLen = loop[2]; r.loopUndo = loop[3] > 0.5f
            if (Native.takeDisconnected() && Amp.on) Amp.restart()
            delay(40)
        }
    }
    // Mute only while the tuner is on screen.
    LaunchedEffect(tab, PracticeTab.section, Tuner.mute) { Rig.set(P.MUTE, if (tab == 1 && PracticeTab.section == 0 && Tuner.mute) 1f else 0f) }

    val density = LocalDensity.current
    val top = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal).asPaddingValues()
    val nav = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val barHeight = 56.dp
    val pad = PaddingValues(top = top.calculateTopPadding(), bottom = barHeight + nav)

    val ctx = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Rig.on(P.WAH_ON) && Rig.on(P.WAH_TILT)) { Tilt.update(ctx, Rig.on(P.WAH_ON) && Rig.on(P.WAH_TILT)) }

    Box(Modifier.fillMaxSize().background(C.bg)) {
        androidx.compose.animation.AnimatedContent(tab, transitionSpec = {
            androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(180)) togetherWith
                androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120))
        }, label = "tab") { t ->
            when (t) {
                0 -> RigScreen(pad, r)
                1 -> PracticeScreen(pad, r)
                2 -> StudioScreen(pad)
                3 -> PresetsScreen(pad)
                else -> SettingsScreen(pad, r)
            }
        }
        // Solid strip behind the status bar so scrolled content never sits under the clock and icons.
        Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(top.calculateTopPadding()).background(C.bg))
        // iOS tab bar
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0xF2121214))) {
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(C.sep))
            Row(Modifier.fillMaxWidth().height(barHeight)) {
                TABS.forEachIndexed { i, t ->
                    val on = i == tab
                    Column(
                        Modifier.weight(1f).fillMaxWidth().clickable(remember { MutableInteractionSource() }, null) { tab = i }
                            .padding(top = 7.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(t.icon, t.title, tint = if (on) C.orange else Color(0xFF8E8E93), modifier = Modifier.size(25.dp))
                        Text(t.title, color = if (on) C.orange else Color(0xFF8E8E93), fontSize = 10.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
            Spacer(Modifier.height(nav))
        }
        Overlay(Jam.open) { JamScreen() }
        Overlay(Stage.open) { StageScreen() }
        Overlay(VideoTake.open) { VideoScreen() }
        Overlay(SetlistEdit.open) { SetlistEditor() }
        Overlay(ToneBrowser.open) { ToneBrowserScreen() }
        SavedTakeCard(Modifier.align(Alignment.BottomCenter).padding(bottom = barHeight + nav + 10.dp).padding(horizontal = 12.dp))
        Rig.message?.let { msg ->
            LaunchedEffect(msg) { delay(3500); Rig.message = null }
            Box(Modifier.align(Alignment.TopCenter).padding(pad).padding(16.dp).clip(RoundedCornerShape(14.dp)).background(C.card2)
                .clickable { Rig.message = null }.padding(14.dp)) {
                Text(msg, color = C.label, fontSize = 14.sp)
            }
        }
        Splash()
    }
}

/** Full-screen pages slide up from the bottom, like iOS sheets. */
@Composable
private fun Overlay(visible: Boolean, content: @Composable () -> Unit) {
    androidx.compose.animation.AnimatedVisibility(
        visible,
        enter = androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(260)) { it / 6 } + androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(200)),
        exit = androidx.compose.animation.slideOutVertically(androidx.compose.animation.core.tween(200)) { it / 6 } + androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(160)),
    ) { content() }
}
