package com.g41us.ampforge

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

// ============================================================================ Drums & metronome

private val STYLES = listOf("Metronome", "Rock", "Pop", "Afrobeats", "Highlife", "Shuffle", "Metal")

@Composable
fun DrumsCard(beat: Int) {
    var taps by remember { mutableStateOf(listOf<Long>()) }
    val on = Rig.on(P.DRUMS_ON)
    val style = Rig[P.DRUM_STYLE].toInt().coerceIn(0, STYLES.lastIndex)
    Card {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Drums & metronome", color = C.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Text("Play along in time. Not added to loops.", color = C.secondary, fontSize = 13.sp)
                }
                Toggle(on, { Rig.toggle(P.DRUMS_ON) })
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                STYLES.forEachIndexed { i, name -> Chip(name, i == style) { Rig.set(P.DRUM_STYLE, i.toFloat()) } }
            }
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RoundButton("−") { Rig.set(P.TEMPO, (Rig[P.TEMPO] - 1).coerceAtLeast(40f)) }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("${Rig[P.TEMPO].roundToInt()}", color = C.label, fontSize = 40.sp, fontWeight = FontWeight.Bold, style = Tabular)
                    Text("BPM", color = C.secondary, fontSize = 12.sp)
                }
                RoundButton("+") { Rig.set(P.TEMPO, (Rig[P.TEMPO] + 1).coerceAtMost(240f)) }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                repeat(4) { b ->
                    val lit = on && Amp.on && beat == b
                    // unslop-anything-ignore status-dot -- real status (amp pilot lamp / pedal LED / beat), not decoration
                    Box(Modifier.padding(horizontal = 6.dp).size(12.dp).clip(CircleShape)
                        .background(if (lit) (if (b == 0) C.orange else C.label) else C.card3))
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                PillButton("Tap tempo", {
                    val now = System.currentTimeMillis()
                    taps = (taps.filter { now - it < 2500 } + now).takeLast(5)
                    if (taps.size >= 2) {
                        val avg = (taps.last() - taps.first()) / (taps.size - 1).toFloat()
                        Rig.set(P.TEMPO, (60000f / avg).roundToInt().toFloat().coerceIn(40f, 240f))
                    }
                }, tint = C.label)
                Spacer(Modifier.weight(1f))
                Knob("Level", Rig[P.DRUM_LEVEL], { Rig.set(P.DRUM_LEVEL, it) }, default = 6f, accent = C.orange, size = 48.dp)
            }
            if (on && !Amp.on) Text("Turn the amp on to hear the drums.", color = C.secondary, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        }
    }
}

@Composable
private fun RoundButton(label: String, onClick: () -> Unit) {
    Box(Modifier.size(52.dp).clip(CircleShape).background(C.card2).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Text(label, color = C.label, fontSize = 26.sp, fontWeight = FontWeight.Medium)
    }
}

// ============================================================================ Stage mode

object Stage {
    var open by mutableStateOf(false)

    /** The gig setlist, in order, saved on the phone. */
    val custom = mutableStateListOf<String>()
    private var loaded = false

    fun load(context: android.content.Context) {
        if (loaded) return
        loaded = true
        prefs = context.getSharedPreferences("rig", android.content.Context.MODE_PRIVATE)
        prefs?.getString("setlist", null)?.let { s -> val a = org.json.JSONArray(s); for (i in 0 until a.length()) custom += a.getString(i) }
    }
    private var prefs: android.content.SharedPreferences? = null
    fun saveCustom() { prefs?.edit()?.putString("setlist", org.json.JSONArray(custom.toList()).toString())?.apply() }

    /** Your setlist if you made one; otherwise your presets, then the ones used most recently. */
    fun setlist(): List<Preset> {
        val all = Rig.userPresets + Rig.builtInPresets
        if (custom.isNotEmpty()) return custom.mapNotNull { n -> all.firstOrNull { it.name == n } }.ifEmpty { Rig.stylePresets }
        val recent = Rig.recent.mapNotNull { n -> all.firstOrNull { it.name == n } }
        return (Rig.userPresets + recent).distinctBy { it.name }.ifEmpty { Rig.stylePresets }
    }

    /** MIDI Program Change n picks setlist slot n. */
    fun select(n: Int) { setlist().getOrNull(n)?.let { Rig.apply(it) } }

    fun step(delta: Int) {
        val list = setlist()
        val i = list.indexOfFirst { it.name == Rig.presetName }
        Rig.apply(list[((if (i < 0) 0 else i + delta) % list.size + list.size) % list.size])
    }
}

@Composable
fun StageScreen() {
    androidx.activity.compose.BackHandler { Stage.open = false }
    val list = remember(Rig.userPresets.size, Rig.recent.size, Stage.custom.toList()) { Stage.setlist() }
    val current = list.firstOrNull { it.name == Rig.presetName }
    Column(
        Modifier.fillMaxSize().background(Color.Black).clickable(enabled = false) {}
            .windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.clip(RoundedCornerShape(6.dp)).background(C.red).padding(horizontal = 8.dp, vertical = 3.dp)) {
                Text("LIVE", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Black)
            }
            Spacer(Modifier.width(10.dp))
            Text(if (Amp.on) "Amp on" else "Amp off", color = if (Amp.on) C.green else C.secondary, fontSize = 14.sp)
            Spacer(Modifier.weight(1f))
            if (!Amp.on) { PowerButton(); Spacer(Modifier.width(10.dp)) }
            PillButton("Setlist", { SetlistEdit.open = true }, tint = C.label)
            Spacer(Modifier.width(10.dp))
            Box(Modifier.size(44.dp).clip(CircleShape).background(C.card2).clickable { Stage.open = false }, contentAlignment = Alignment.Center) {
                Icon(Icons.close, "Exit stage mode", tint = C.label, modifier = Modifier.size(20.dp))
            }
        }
        Spacer(Modifier.height(20.dp))
        Text(Rig.presetName, color = C.label, fontSize = 44.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(listOfNotNull(current?.artist, AMPS[Rig[P.AMP_MODEL].toInt().coerceIn(0, 4)].name).joinToString(" · "), color = C.orange, fontSize = 17.sp)
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BigButton("Previous", Modifier.weight(1f), back = true) { Stage.step(-1) }
            BigButton("Next", Modifier.weight(1f)) { Stage.step(1) }
        }
        Text("Footswitch or MIDI pedal: volume up / page down = next, volume down / page up = previous",
            color = C.tertiary, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp))
        // unslop-anything-ignore unvirtualized-list -- stage setlist is capped at your presets + 12 recent
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            list.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { p ->
                        val on = p.name == Rig.presetName
                        Column(
                            Modifier.weight(1f).height(84.dp).clip(RoundedCornerShape(16.dp))
                                .background(if (on) C.orange else C.card).clickable { Rig.apply(p) }.padding(12.dp),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(p.name, color = if (on) Color.Black else C.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (p.artist != null) Text(p.artist, color = if (on) Color(0xAA000000) else C.secondary, fontSize = 12.sp, maxLines = 1)
                        }
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun BigButton(label: String, modifier: Modifier, back: Boolean = false, onClick: () -> Unit) {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    Row(
        modifier.height(96.dp).clip(RoundedCornerShape(20.dp)).background(C.card2)
            .clickable { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm); onClick() },
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        if (back) Icon(Icons.chevron, null, tint = C.label, modifier = Modifier.size(22.dp).rotate(180f).padding(end = 0.dp))
        if (back) Spacer(Modifier.width(8.dp))
        Text(label, color = C.label, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        if (!back) { Spacer(Modifier.width(8.dp)); Icon(Icons.chevron, null, tint = C.label, modifier = Modifier.size(22.dp)) }
    }
}

// ============================================================================ Video

object VideoTake {
    var open by mutableStateOf(false)
    var recording by mutableStateOf(false)
    var saving by mutableStateOf(false)
}

@Composable
fun VideoScreen() {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    var front by remember { mutableStateOf(true) }
    var capture by remember { mutableStateOf<VideoCapture<Recorder>?>(null) }
    var active by remember { mutableStateOf<Recording?>(null) }
    var started by remember { mutableLongStateOf(0L) }
    var elapsed by remember { mutableIntStateOf(0) }
    val preview = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    LaunchedEffect(Unit) { if (!granted) askCamera.launch(Manifest.permission.CAMERA) }
    androidx.activity.compose.BackHandler { if (!VideoTake.recording) VideoTake.open = false }

    DisposableEffect(granted, front) {
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            if (!granted) return@addListener
            val provider = future.get()
            val p = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
            val vc = VideoCapture.withOutput(Recorder.Builder().setQualitySelector(QualitySelector.from(Quality.HD)).build())
            // Use the other camera if the wanted one is missing (some tablets have no front camera).
            val wanted = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            val other = if (front) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
            val selector = listOf(wanted, other).firstOrNull { runCatching { provider.hasCamera(it) }.getOrDefault(false) }
            if (selector == null) { Rig.message = "No camera found."; VideoTake.open = false; return@addListener }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(owner, selector, p, vc)
                capture = vc
            } catch (e: Exception) {
                Rig.message = "Couldn't open the camera."
                VideoTake.open = false
            }
        }, ContextCompat.getMainExecutor(ctx))
        onDispose { runCatching { future.get().unbindAll() } }
    }
    LaunchedEffect(VideoTake.recording) {
        while (VideoTake.recording) { elapsed = ((System.currentTimeMillis() - started) / 1000).toInt(); delay(250) }
    }

    fun start(withBacking: Boolean) {
        val vc = capture ?: return
        val tmpVideo = File(ctx.cacheDir, "take.mp4")
        val tmpAudio = File(ctx.cacheDir, "take.wav")
        // Picture has no sound track: the amp's own output is laid in afterwards so it is studio-clean.
        active = vc.output.prepareRecording(ctx, FileOutputOptions.Builder(tmpVideo).build())
            .start(ContextCompat.getMainExecutor(ctx)) { e ->
                when (e) {
                    is VideoRecordEvent.Start -> {
                        Native.recStart(tmpAudio.path, withBacking)
                        started = System.currentTimeMillis(); VideoTake.recording = true
                    }
                    is VideoRecordEvent.Finalize -> {
                        Native.recStop()
                        VideoTake.recording = false
                        Listen.stopIfIdle()
                        if (e.hasError()) { Rig.message = "Video failed to save."; return@start }
                        VideoTake.saving = true
                        Thread {
                            val name = "AmpForge " + java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.US).format(java.util.Date()) + ".mp4"
                            val out = File(Takes.dir(ctx), name)
                            val ok = runCatching { Mux.combine(tmpVideo, tmpAudio, out) }.isSuccess
                            tmpVideo.delete(); tmpAudio.delete()
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                VideoTake.saving = false
                                if (ok) { Takes.last = out; VideoTake.open = false } else { out.delete(); Rig.message = "Couldn't put the video together." }
                            }
                        }.start()
                    }
                    else -> Unit
                }
            }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (granted) AndroidView({ preview }, Modifier.fillMaxSize())
        else Text("AmpForge needs the camera to record video.", color = C.label, fontSize = 16.sp, textAlign = TextAlign.Center,
            modifier = Modifier.align(Alignment.Center).padding(32.dp))
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircleIcon(Icons.close, "Close") { if (!VideoTake.recording) VideoTake.open = false }
                Spacer(Modifier.weight(1f))
                if (VideoTake.recording) Box(Modifier.clip(RoundedCornerShape(8.dp)).background(C.red).padding(horizontal = 10.dp, vertical = 4.dp)) {
                    Text("%d:%02d".format(elapsed / 60, elapsed % 60), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, style = Tabular)
                }
                Spacer(Modifier.weight(1f))
                CircleIcon(Icons.restart, "Flip camera") { if (!VideoTake.recording) front = !front }
            }
            Spacer(Modifier.weight(1f))
            val hint = when { VideoTake.saving -> "Saving video…"; !Amp.on -> "Turn the amp on so your guitar is in the video."; else -> null }
            if (hint != null) Box(Modifier.fillMaxWidth().padding(bottom = 12.dp), contentAlignment = Alignment.Center) {
                Text(hint, color = Color.White, fontSize = 14.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0xAA000000)).padding(horizontal = 12.dp, vertical = 6.dp))
            }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(
                    Modifier.size(78.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.25f)).clickable(enabled = granted && !VideoTake.saving) {
                        when {
                            VideoTake.recording -> { active?.stop(); active = null }
                            !Amp.on -> Rig.message = "Turn the amp on first."
                            Takes.recording -> Rig.message = "Stop the audio recording first."
                            Backing.loaded -> Listen.request(ctx) { ok -> start(ok) }
                            else -> start(false)
                        }
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(if (VideoTake.recording) 30.dp else 60.dp).clip(if (VideoTake.recording) RoundedCornerShape(6.dp) else CircleShape).background(C.red))
                }
            }
        }
    }
}

@Composable
private fun CircleIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clip(CircleShape).background(Color(0x66000000)).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = Color.White, modifier = Modifier.size(20.dp))
    }
}

/** Joins the camera's silent video with the amp's WAV, encoding the audio to AAC. */
object Mux {
    /** video == null writes an audio-only .m4a. */
    fun combine(video: File?, wav: File, out: File) {
        val ex = MediaExtractor()
        var vFormat: MediaFormat? = null
        if (video != null) {
            ex.setDataSource(video.path)
            val vIndex = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/") }
            ex.selectTrack(vIndex)
            vFormat = ex.getTrackFormat(vIndex)
        }
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        if (vFormat?.containsKey(MediaFormat.KEY_ROTATION) == true) muxer.setOrientationHint(vFormat.getInteger(MediaFormat.KEY_ROTATION))

        val raf = RandomAccessFile(wav, "r")
        val header = ByteArray(44).also { raf.readFully(it) }
        val rate = ByteBuffer.wrap(header, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 2).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        val info = MediaCodec.BufferInfo()
        val chunk = ByteArray(8192)
        var framesIn = 0L
        var inputDone = false
        var aTrack = -1
        while (true) {
            if (!inputDone) {
                val i = enc.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val buf = enc.getInputBuffer(i)!!
                    val n = raf.read(chunk, 0, minOf(chunk.size, buf.capacity()))
                    val pts = framesIn * 1_000_000L / rate
                    if (n <= 0) { enc.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                    else { buf.put(chunk, 0, n); enc.queueInputBuffer(i, 0, n, pts, 0); framesIn += n / 4 }
                }
            }
            val o = enc.dequeueOutputBuffer(info, 10_000)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                aTrack = muxer.addTrack(enc.outputFormat)
                val vTrack = vFormat?.let { muxer.addTrack(it) } ?: -1
                muxer.start()
                // Whole picture track first; MP4 does not need the two interleaved.
                val vb = ByteBuffer.allocate(4 * 1024 * 1024)
                val vi = MediaCodec.BufferInfo()
                while (vTrack >= 0) {
                    val size = ex.readSampleData(vb, 0)
                    if (size < 0) break
                    val key = (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    vi.set(0, size, ex.sampleTime, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(vTrack, vb, vi)
                    ex.advance()
                }
            } else if (o >= 0) {
                val data = enc.getOutputBuffer(o)!!
                if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && aTrack >= 0) muxer.writeSampleData(aTrack, data, info)
                enc.releaseOutputBuffer(o, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
        }
        enc.stop(); enc.release(); raf.close(); ex.release()
        muxer.stop(); muxer.release()
    }
}

// ============================================================================ Chords

private val NOTE_NAMES = listOf("C", "C♯", "D", "E♭", "E", "F", "F♯", "G", "A♭", "A", "B♭", "B")
fun chordName(code: Int) = if (code < 0) "–" else NOTE_NAMES[code % 12] + if (code >= 12) "m" else ""

/** Big current chord with the last few behind it, read from the backing track. */
@Composable
fun ChordStrip() {
    var current by remember { mutableIntStateOf(-1) }
    var history by remember { mutableStateOf(listOf<Int>()) }
    LaunchedEffect(Unit) {
        var last = -2
        while (true) {
            val c = Native.chord()
            // Accept a chord only when two reads in a row agree, so passing notes don't flicker.
            if (c == last && c >= 0 && c != current) {
                if (current >= 0) history = (history + current).takeLast(5)
                current = c
            }
            last = c
            delay(180)
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(12.dp)).background(C.card).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        history.forEach { Text(chordName(it), color = C.tertiary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(end = 12.dp)) }
        Spacer(Modifier.weight(1f))
        Text(if (current < 0) "Listening…" else chordName(current), color = C.orange, fontSize = if (current < 0) 16.sp else 34.sp, fontWeight = FontWeight.Bold)
    }
}

/** YouTube's own player keeps the pitch when slowed (preservesPitch). */
fun setYoutubeSpeed(webView: android.webkit.WebView, rate: Float) {
    webView.evaluateJavascript("(function(){var v=document.querySelector('video');if(!v)return false;v.preservesPitch=true;v.playbackRate=$rate;return true;})()") {}
}
