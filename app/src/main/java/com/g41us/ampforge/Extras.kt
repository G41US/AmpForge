package com.g41us.ampforge

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiReceiver
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlin.math.atan2
import kotlin.math.log10

// ============================================================================ Wah by phone tilt

/** Phone flat = heel down (dark), phone upright = toe down (bright). */
object Tilt : SensorEventListener {
    private var sm: SensorManager? = null
    private var on = false

    fun update(context: Context, wanted: Boolean) {
        if (wanted == on) return
        val manager = sm ?: context.getSystemService(SensorManager::class.java).also { sm = it }
        val sensor = manager.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        if (wanted) manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME) else manager.unregisterListener(this)
        on = wanted
    }

    override fun onSensorChanged(e: SensorEvent) {
        val deg = Math.toDegrees(atan2(e.values[1].toDouble(), e.values[2].toDouble())).toFloat()  // 0 flat .. 90 upright
        Rig.setLive(P.WAH_POS, ((deg - 10f) / 60f).coerceIn(0f, 1f))
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

// ============================================================================ Auto input level

/** Listens to 2 s of hard strumming and sets the input so peaks land around -6 dB. */
fun autoLevel() {
    if (!Amp.on) { Rig.message = "Turn the amp on, then strum hard."; return }
    Rig.message = "Strum hard for 2 seconds…"
    Native.learnNoise()  // same 2 s peak measurement the noise gate uses
    Rig.scope.launch {
        delay(300)
        var db = Native.learnedNoise()
        while (db > 0f) { delay(100); db = Native.learnedNoise() }
        if (db < -60f) { Rig.message = "Didn't hear the guitar. Check the iRig cable and try again."; return@launch }
        val raw = db - Rig[P.INPUT_GAIN]
        val gain = (-6f - raw).coerceIn(-12f, 24f)
        Rig.set(P.INPUT_GAIN, Math.round(gain).toFloat())
        Rig.message = "Input set to %+d dB.".format(Math.round(gain))
    }
}

// ============================================================================ Share tones

/** Tones travel as text: works in any chat app, no server needed. */
object ToneShare {
    private const val TAG = "AMPFORGE1:"
    private val TOKEN = Regex("AMPFORGE1:([A-Za-z0-9_-]+)")

    fun share(context: Context, name: String, values: List<Float>) {
        val json = JSONObject().put("n", name).put("v", JSONArray(values.map { it.toDouble() })).toString()
        val code = Base64.encodeToString(json.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val text = "My AmpForge tone \"$name\". Copy this whole message, then open AmpForge → Presets → Mine → Paste tone.\n$TAG$code"
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share tone"))
    }

    /** Reads a shared tone from the clipboard, checks it, and saves it to My presets. */
    fun paste(context: Context) {
        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        val code = TOKEN.find(text)?.groupValues?.get(1) ?: run { Rig.message = "Copy a shared AmpForge tone first."; return }
        try {
            val o = JSONObject(String(Base64.decode(code, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)))
            val name = o.getString("n").take(40).ifBlank { "Shared tone" }
            val a = o.getJSONArray("v")
            val v = P.DEFAULTS.copyOf()
            // Untrusted input: only finite numbers, clamped to each control's range.
            for (i in 0 until minOf(a.length(), P.COUNT)) {
                val x = a.getDouble(i).toFloat()
                if (x.isFinite()) v[i] = x.coerceIn(-100f, 2000f)
            }
            v[P.MUTE] = 0f
            Rig.saveCurrentAs(name, v)
            Rig.message = "Added \"$name\" to My presets."
        } catch (_: Exception) {
            Rig.message = "That tone code is damaged. Ask for it to be shared again."
        }
    }
}

// ============================================================================ MIDI footswitches

/**
 * USB MIDI pedals: Program Change picks a setlist slot; CC 80/81 = next/previous preset;
 * CC 82/83 = looper button/stop; CC 4 or 11 (expression) = wah position.
 */
object Midi {
    var devices by mutableStateOf(listOf<String>())
    private val open = mutableListOf<MidiDevice>()
    private val main = Handler(Looper.getMainLooper())

    fun init(context: Context) {
        val mm = context.getSystemService(MidiManager::class.java) ?: return
        @Suppress("DEPRECATION") mm.devices.forEach { connect(mm, it) }
        @Suppress("DEPRECATION")
        mm.registerDeviceCallback(object : MidiManager.DeviceCallback() {
            override fun onDeviceAdded(info: MidiDeviceInfo) = connect(mm, info)
            override fun onDeviceRemoved(info: MidiDeviceInfo) { devices = devices - name(info); open.removeAll { it.info.id == info.id } }
        }, main)
    }

    private fun name(info: MidiDeviceInfo) = info.properties.getString(MidiDeviceInfo.PROPERTY_NAME) ?: "MIDI device"

    private fun connect(mm: MidiManager, info: MidiDeviceInfo) {
        if (info.outputPortCount == 0) return
        mm.openDevice(info, { dev ->
            dev ?: return@openDevice
            open += dev
            dev.openOutputPort(0)?.connect(Receiver)
            devices = devices + name(info)
        }, main)
    }

    private object Receiver : MidiReceiver() {
        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            var i = offset
            val end = offset + count
            while (i < end) {
                val status = msg[i].toInt() and 0xF0
                when {
                    status == 0xC0 && i + 1 < end -> { val n = msg[i + 1].toInt() and 0x7F; main.post { Stage.select(n) }; i += 2 }
                    status == 0xB0 && i + 2 < end -> {
                        val cc = msg[i + 1].toInt() and 0x7F
                        val v = msg[i + 2].toInt() and 0x7F
                        main.post { control(cc, v) }
                        i += 3
                    }
                    else -> i++
                }
            }
        }
    }

    private fun control(cc: Int, v: Int) {
        val pressed = v >= 64
        when (cc) {
            80 -> if (pressed) Stage.step(1)
            81 -> if (pressed) Stage.step(-1)
            82 -> if (pressed) Native.looper(1)
            83 -> if (pressed) Native.looper(2)
            4, 11 -> { if (!Rig.on(P.WAH_ON)) Rig.set(P.WAH_ON, 1f); Rig.setLive(P.WAH_POS, v / 127f) }
        }
    }
}

// ============================================================================ Tone match

/** Listens to the playing backing track and builds the closest built-in amp setting. */
object ToneMatch {
    var running by mutableStateOf(false)

    fun start(context: Context, song: String) {
        if (running) return
        if (!Amp.on) { Rig.message = "Turn the amp on first."; return }
        Listen.request(context) { ok ->
            if (!ok) { Rig.message = "Tone match needs the screen-recording prompt allowed."; return@request }
            Listen.chords = true  // feeds the analyser
            running = true
            Rig.message = "Listening to the song for 8 seconds…"
            Rig.scope.launch {
                val sum = FloatArray(6)
                val snap = FloatArray(6)
                var n = 0
                repeat(32) {
                    delay(250)
                    if (Native.toneProfile(snap)) { for (k in 0..5) sum[k] += snap[k]; n++ }
                }
                running = false
                if (n < 8) { Rig.message = "The song was too quiet to match. Start the video, then try again."; return@launch }
                for (k in 0..5) sum[k] /= n
                val v = matchValues(sum)
                val name = "Matched · ${song.take(30)}"
                Rig.saveCurrentAs(name, v)
                Rig.message = "Approximate match saved to My presets as \"$name\"."
            }
        }
    }

    fun matchValues(p: FloatArray): FloatArray = toneFromProfile(P.DEFAULTS.copyOf().also { it[P.REV_MIX] = 2f }, p)
}

/**
 * Adjusts a genre-based starting tone with what the real recording sounds like.
 * Calibrated on full-mix song previews: noise-like upper mids (flatness ≥ 0.30) only show up
 * with heavy distortion (Metallica 0.37, Nirvana 0.34); clean and crunch songs overlap (0.03–0.18)
 * because vocals and cymbals dominate, so below that the genre decides the amp and gain.
 * EQ always follows the recording (Master of Puppets → scooped mids).
 */
fun toneFromProfile(base: FloatArray, p: FloatArray): FloatArray {
    val v = base.copyOf()
    fun knob(x: Float) = Math.round(x.coerceIn(2f, 8.5f) * 2) / 2f
    if (p[5] >= 0.30f) {
        v[P.AMP_MODEL] = 3f
        v[P.AMP_GAIN] = (7f + (p[5] - 0.30f) * 20).coerceAtMost(9f)
        v[P.GATE_ON] = 1f; v[P.CHORUS_ON] = 0f
    }
    val mid = p[2]
    v[P.BASS] = knob(5 + (p[0] - mid - 6) * 0.3f)
    v[P.MID] = knob(5 + (mid - (p[1] + p[3]) / 2) * 0.4f)
    v[P.TREBLE] = knob(5 + (p[3] - mid + 4) * 0.3f)
    v[P.PRESENCE] = knob(5 + (p[4] - mid + 10) * 0.25f)
    v[P.CAB_TYPE] = when (v[P.AMP_MODEL].toInt()) { 0 -> 0f; 1 -> 1f; else -> 2f }
    return v
}

/** Downloads a song's 30 s preview and measures it: [bass, lowMid, mid, treble, presence dB, flatness]. */
suspend fun songProfile(ctx: Context, url: String): FloatArray? = withContext(Dispatchers.IO) {
    if (!Native.loaded) return@withContext null
    val file = File(ctx.cacheDir, "preview.m4a")
    try {
        (URL(url).openConnection() as HttpURLConnection).run {
            connectTimeout = 10000; readTimeout = 20000
            inputStream.use { i -> file.outputStream().use { i.copyTo(it) } }
            disconnect()
        }
        val pcm = decodeToStereo48k(file) ?: return@withContext null
        val sum = FloatArray(6); val snap = FloatArray(6); var n = 0
        val hop = 12000
        var i = 0
        while (i + hop <= pcm.size / 2) {
            Native.chordPush(pcm.copyOfRange(2 * i, 2 * (i + hop)), hop)
            if (Native.toneProfile(snap)) { for (k in 0..5) sum[k] += snap[k]; n++ }
            i += hop
        }
        if (n < 10) null else FloatArray(6) { sum[it] / n }
    } catch (_: Exception) { null } finally { file.delete() }
}

/** Decodes any audio file to interleaved stereo float at 48 kHz (linear resampling is plenty for spectrum bands). */
private fun decodeToStereo48k(file: File): FloatArray? {
    val ex = android.media.MediaExtractor().apply { setDataSource(file.path) }
    val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)!!.startsWith("audio/") } ?: return null
    ex.selectTrack(track)
    val fmt = ex.getTrackFormat(track)
    val codec = android.media.MediaCodec.createDecoderByType(fmt.getString(android.media.MediaFormat.KEY_MIME)!!)
    codec.configure(fmt, null, null, 0); codec.start()
    var rate = fmt.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
    var ch = fmt.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
    val out = java.io.ByteArrayOutputStream()
    val info = android.media.MediaCodec.BufferInfo()
    var inDone = false
    try {
        while (true) {
            if (!inDone) {
                val ib = codec.dequeueInputBuffer(10000)
                if (ib >= 0) {
                    val n = ex.readSampleData(codec.getInputBuffer(ib)!!, 0)
                    if (n < 0) { codec.queueInputBuffer(ib, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                    else { codec.queueInputBuffer(ib, 0, n, ex.sampleTime, 0); ex.advance() }
                }
            }
            val ob = codec.dequeueOutputBuffer(info, 10000)
            if (ob == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                rate = codec.outputFormat.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
                ch = codec.outputFormat.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
            } else if (ob >= 0) {
                val b = codec.getOutputBuffer(ob)!!
                val bytes = ByteArray(info.size); b.get(bytes); out.write(bytes)
                codec.releaseOutputBuffer(ob, false)
                if (info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
    } finally { codec.stop(); codec.release(); ex.release() }
    val sb = java.nio.ByteBuffer.wrap(out.toByteArray()).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    val frames = sb.remaining() / ch
    if (frames == 0) return null
    val outFrames = (frames.toLong() * 48000 / rate).toInt()
    val res = FloatArray(outFrames * 2)
    for (j in 0 until outFrames) {
        val pos = j.toDouble() * rate / 48000
        val i0 = pos.toInt().coerceAtMost(frames - 1); val i1 = (i0 + 1).coerceAtMost(frames - 1); val t = (pos - i0).toFloat()
        for (c in 0..1) {
            val cc = if (ch == 1) 0 else c
            res[2 * j + c] = (sb.get(i0 * ch + cc) * (1 - t) + sb.get(i1 * ch + cc) * t) / 32768f
        }
    }
    return res
}

// ============================================================================ Tone3000 model browser

object ToneBrowser { var open by mutableStateOf(false) }

/** tone3000.com inside the app; downloaded .nam / .wav / .zip files go straight into the library. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ToneBrowserScreen() {
    val ctx = LocalContext.current
    var status by remember { mutableStateOf("") }
    val web = remember {
        WebView(ctx).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = WebViewClient()
            setBackgroundColor(android.graphics.Color.BLACK)
            loadUrl("https://www.tone3000.com/search?gear=amp")
        }
    }
    DisposableEffect(Unit) {
        web.setDownloadListener { url, ua, disposition, mime, _ ->
            if (!url.startsWith("http")) { status = "That download link can't be saved here. Try the file's direct Download button."; return@setDownloadListener }
            status = "Downloading…"
            Rig.scope.launch {
                status = try {
                    withContext(Dispatchers.IO) { importDownload(ctx, url, ua, disposition, mime) }
                } catch (e: Exception) { "Download failed: ${e.message ?: "network error"}" }
            }
        }
        onDispose { web.destroy() }
    }
    androidx.activity.compose.BackHandler { if (web.canGoBack()) web.goBack() else ToneBrowser.open = false }
    Column(Modifier.fillMaxSize().background(C.bg).clickable(enabled = false) {}.windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(C.card2).clickable { ToneBrowser.open = false }, contentAlignment = Alignment.Center) {
                Icon(Icons.close, "Close", tint = C.label, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Get amp models", color = C.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text(status.ifEmpty { "Downloads go straight into your library" }, color = if (status.startsWith("Added")) C.green else C.secondary,
                    fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        AndroidView({ web }, Modifier.fillMaxWidth().weight(1f))
    }
}

private fun importDownload(ctx: Context, url: String, ua: String?, disposition: String?, mime: String?): String {
    val conn = URL(url).openConnection() as HttpURLConnection
    conn.setRequestProperty("User-Agent", ua ?: "AmpForge")
    CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
    conn.connectTimeout = 15_000; conn.readTimeout = 60_000
    val name = URLUtil.guessFileName(url, disposition, mime).replace(Regex("[^A-Za-z0-9._ -]"), "_")
    val tmp = File(ctx.cacheDir, "download.bin")
    conn.inputStream.use { i -> tmp.outputStream().use { i.copyTo(it) } }
    conn.disconnect()
    val added = mutableListOf<String>()
    fun keep(entryName: String, bytes: () -> java.io.InputStream) {
        val clean = File(entryName).name.replace(Regex("[^A-Za-z0-9._ -]"), "_")
        val dir = when { clean.endsWith(".nam", true) -> "models"; clean.endsWith(".wav", true) -> "irs"; else -> return }
        val target = File(File(ctx.filesDir, dir).apply { mkdirs() }, clean)
        bytes().use { i -> target.outputStream().use { i.copyTo(it) } }
        added += clean
    }
    val isZip = tmp.inputStream().use { val h = ByteArray(2); it.read(h) == 2 && h[0] == 'P'.code.toByte() && h[1] == 'K'.code.toByte() }
    if (isZip) {
        ZipInputStream(tmp.inputStream()).use { z ->
            var e = z.nextEntry
            while (e != null) {
                if (!e.isDirectory) keep(e.name) { object : java.io.FilterInputStream(z) { override fun close() {} } }
                e = z.nextEntry
            }
        }
    } else keep(name) { tmp.inputStream() }
    tmp.delete()
    return if (added.isEmpty()) "No amp model (.nam) or cab IR (.wav) in that download."
    else "Added ${added.joinToString(", ") { it.substringBeforeLast('.') }}. Pick it in Amp → Neural."
}

// ============================================================================ Setlist editor

object SetlistEdit { var open by mutableStateOf(false) }

@Composable
fun SetlistEditor() {
    var query by remember { mutableStateOf("") }
    val list = Stage.custom
    androidx.activity.compose.BackHandler { SetlistEdit.open = false }
    Column(Modifier.fillMaxSize().background(C.bg).clickable(enabled = false) {}.windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Setlist", color = C.label, fontSize = 28.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            PillButton("Done", { Stage.saveCustom(); SetlistEdit.open = false }, filled = true)
        }
        Text("Songs in the order you'll play them. Stage mode and footswitches follow this list.", color = C.secondary, fontSize = 13.sp,
            modifier = Modifier.padding(top = 4.dp, bottom = 12.dp))
        // unslop-anything-ignore unvirtualized-list -- capped at 40 rows
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            if (list.isEmpty()) Text("Empty: stage mode uses your presets and recent ones until you add songs.", color = C.secondary, fontSize = 14.sp)
            else Card {
                Column {
                    list.forEachIndexed { i, name ->
                        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("${i + 1}", color = C.secondary, fontSize = 15.sp, style = Tabular, modifier = Modifier.width(28.dp))
                            Text(name, color = C.label, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            SmallIcon(Icons.chevron, "Move up", Modifier.rotate(-90f)) { if (i > 0) { list.add(i - 1, list.removeAt(i)) } }
                            SmallIcon(Icons.chevron, "Move down", Modifier.rotate(90f)) { if (i < list.lastIndex) { list.add(i + 1, list.removeAt(i)) } }
                            SmallIcon(Icons.trash, "Remove") { list.removeAt(i) }
                        }
                    }
                }
            }
            SectionTitle("Add songs")
            BasicTextField(query, { query = it.take(60) }, singleLine = true, textStyle = TextStyle(color = C.label, fontSize = 16.sp),
                cursorBrush = SolidColor(C.orange),
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.card).padding(12.dp),
                decorationBox = { inner -> if (query.isEmpty()) Text("Search presets", color = C.tertiary, fontSize = 16.sp); inner() })
            Spacer(Modifier.height(8.dp))
            val all = (Rig.userPresets + Rig.builtInPresets).distinctBy { it.name }
            val q = query.trim().lowercase()
            all.filter { q.isEmpty() || it.name.lowercase().contains(q) || it.artist.orEmpty().lowercase().contains(q) }.take(40).forEach { p ->
                Row(Modifier.fillMaxWidth().clickable { if (p.name !in list) list.add(p.name) }.padding(horizontal = 4.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p.name, color = C.label, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (p.artist != null) Text(p.artist, color = C.secondary, fontSize = 13.sp, maxLines = 1)
                    }
                    Icon(if (p.name in list) Icons.check else Icons.plus, if (p.name in list) "In setlist" else "Add",
                        tint = if (p.name in list) C.green else C.orange, modifier = Modifier.size(22.dp))
                }
            }
        }
    }
}

@Composable
private fun SmallIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = C.secondary, modifier = modifier.size(18.dp))
    }
}

/** Saves a finished WAV as AAC (about a tenth of the size), deleting the WAV once it is safe. */
fun compressTake(wav: File, done: (File?) -> Unit) {
    Thread {
        val out = File(wav.parentFile, wav.nameWithoutExtension + ".m4a")
        val ok = runCatching { Mux.combine(null, wav, out) }.isSuccess && out.length() > 0
        if (ok) wav.delete() else out.delete()
        Handler(Looper.getMainLooper()).post { done(if (ok) out else null) }
    }.start()
}


// ============================================================================ Launch

/** Pilot lamp warms up, then the name: about a second, once per launch. */
@Composable
fun Splash() {
    var show by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(true) }
    val warm = remember { androidx.compose.animation.core.Animatable(0f) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        if (!show) return@LaunchedEffect
        warm.animateTo(1f, androidx.compose.animation.core.tween(700, easing = androidx.compose.animation.core.FastOutSlowInEasing))
        delay(350)
        show = false
    }
    androidx.compose.animation.AnimatedVisibility(show, enter = androidx.compose.animation.EnterTransition.None,
        exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(300))) {
        Box(Modifier.fillMaxSize().background(C.bg).clickable(enabled = false) {}, contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val w = warm.value
                androidx.compose.foundation.Canvas(Modifier.size(72.dp)) {
                    drawCircle(C.orange.copy(alpha = 0.35f * w), size.minDimension / 2)
                    drawCircle(androidx.compose.ui.graphics.lerp(androidx.compose.ui.graphics.Color(0xFF3A1A08), C.orange, w), size.minDimension * 0.16f)
                }
                Spacer(Modifier.height(18.dp))
                Text("AmpForge", color = C.label.copy(alpha = ((w - 0.3f) / 0.7f).coerceIn(0f, 1f)), fontSize = 30.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}
