package com.g41us.ampforge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

data class Device(val id: Int, val name: String, val type: Int) {
    val external get() = type in EXTERNAL
    val bluetooth get() = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
        (Build.VERSION.SDK_INT >= 31 && (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER))

    companion object {
        val EXTERNAL = setOf(
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL,
        )
    }
}

/** Engine state shared by the service and the UI. */
object Amp {
    var on by mutableStateOf(false)
    var starting by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var inputs by mutableStateOf<List<Device>>(emptyList())
    var outputs by mutableStateOf<List<Device>>(emptyList())

    private lateinit var app: Context
    private val prefs get() = app.getSharedPreferences("audio", Context.MODE_PRIVATE)
    var inputChoice by mutableStateOf(0)    // 0 = automatic
    var outputChoice by mutableStateOf(0)
    var lowLatency by mutableStateOf(true)

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        inputChoice = prefs.getInt("in", 0)
        outputChoice = prefs.getInt("out", 0)
        lowLatency = prefs.getBoolean("low", true)
        val am = app.getSystemService(AudioManager::class.java)
        refreshDevices()
        am.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = changed()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = changed()
        }, main)
    }

    private fun changed() {
        val before = resolved()
        refreshDevices()
        if (on && resolved() != before) restart()
    }

    fun refreshDevices() {
        val am = app.getSystemService(AudioManager::class.java)
        fun list(flag: Int) = am.getDevices(flag)
            .filter { it.type != AudioDeviceInfo.TYPE_TELEPHONY && it.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE &&
                it.type != AudioDeviceInfo.TYPE_REMOTE_SUBMIX && it.type != AudioDeviceInfo.TYPE_FM_TUNER }
            .distinctBy { it.id }
            .map { Device(it.id, label(it), it.type) }
        inputs = list(AudioManager.GET_DEVICES_INPUTS)
        outputs = list(AudioManager.GET_DEVICES_OUTPUTS)
    }

    private fun label(d: AudioDeviceInfo): String {
        val product = d.productName?.toString().orEmpty()
        val kind = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone microphone"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB audio"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB-C adapter"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Headphone jack"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
            else -> "Audio device"
        }
        val local = product.isBlank() || product.equals(Build.MODEL, true) || d.type == AudioDeviceInfo.TYPE_BUILTIN_MIC ||
            d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        return if (local) kind else "$product · $kind"
    }

    /** The devices that will actually be used, after applying "automatic". */
    fun resolved(): Pair<Device?, Device?> {
        val input = inputs.firstOrNull { it.id == inputChoice }
            ?: inputs.firstOrNull { it.external } ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val output = outputs.firstOrNull { it.id == outputChoice }
            ?: outputs.firstOrNull { it.external && it.type != AudioDeviceInfo.TYPE_LINE_DIGITAL }
            ?: outputs.firstOrNull { it.bluetooth } ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        return input to output
    }

    fun saveChoices() {
        prefs.edit().putInt("in", inputChoice).putInt("out", outputChoice).putBoolean("low", lowLatency).apply()
        if (on) restart()
    }

    fun turnOn(context: Context) {
        if (on || starting) return
        starting = true
        error = null
        ContextCompat.startForegroundService(context, Intent(context, AmpService::class.java))
        startEngine()
    }

    fun turnOff(context: Context) {
        Takes.stop()
        Listen.chords = false
        Listen.stopIfIdle()
        worker.execute { Native.stop() }
        on = false
        starting = false
        context.stopService(Intent(context, AmpService::class.java))
    }

    fun restart() { if (on || starting) { starting = true; startEngine() } }

    private fun startEngine() {
        val (i, o) = resolved()
        val low = lowLatency
        worker.execute {
            val err = Native.start(i?.id ?: 0, o?.id ?: 0, low)
            main.post {
                starting = false
                if (err.isEmpty()) { on = true; error = null; Rig.reloadIr() } else {
                    on = false
                    error = err
                    app.stopService(Intent(app, AmpService::class.java))
                }
            }
        }
    }
}

/** Keeps the amp running with the screen off; Android silences background microphones otherwise. */
class AmpService : Service() {
    companion object {
        const val EXTRA_PROJECTION = "projection"
        const val EXTRA_CODE = "code"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel("amp", "Amp running", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = NotificationCompat.Builder(this, "amp")
            .setSmallIcon(R.drawable.ic_stat_amp)
            .setContentTitle("AmpForge is on")
            .setContentText(Rig.presetName)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        val consent = intent?.getParcelableExtra<Intent>(EXTRA_PROJECTION)
        try {
            val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                (if (consent != null) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
            if (Build.VERSION.SDK_INT >= 30) startForeground(1, n, type) else startForeground(1, n)
        } catch (_: Exception) {
            if (consent == null) stopSelf() else Listen.failed()
            return START_NOT_STICKY
        }
        // Android requires the projection to be fetched only after the service is a media-projection foreground service.
        if (consent != null) Listen.started(this, intent.getIntExtra(EXTRA_CODE, 0), consent)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

/** Volume keys and Bluetooth page-turner pedals drive the looper while enabled. */
object Footswitch {
    var enabled by mutableStateOf(false)
        private set
    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.getSharedPreferences("audio", Context.MODE_PRIVATE)
        enabled = prefs?.getBoolean("footswitch", false) ?: false
    }

    fun set(on: Boolean) { enabled = on; prefs?.edit()?.putBoolean("footswitch", on)?.apply() }

    private val MAIN = setOf(android.view.KeyEvent.KEYCODE_VOLUME_UP, android.view.KeyEvent.KEYCODE_PAGE_DOWN,
        android.view.KeyEvent.KEYCODE_DPAD_RIGHT, android.view.KeyEvent.KEYCODE_MEDIA_NEXT, android.view.KeyEvent.KEYCODE_SPACE)
    private val STOP = setOf(android.view.KeyEvent.KEYCODE_VOLUME_DOWN, android.view.KeyEvent.KEYCODE_PAGE_UP,
        android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS)

    /** Returns true when the key was used. */
    fun handle(e: android.view.KeyEvent): Boolean {
        // On stage the footswitch always steps through presets.
        if (Stage.open) {
            val d = when (e.keyCode) { in MAIN -> 1; in STOP -> -1; else -> return false }
            if (e.action == android.view.KeyEvent.ACTION_DOWN && e.repeatCount == 0) Stage.step(d)
            return true
        }
        if (!enabled || !Amp.on) return false
        val cmd = when (e.keyCode) { in MAIN -> 1; in STOP -> 2; else -> return false }
        if (e.action == android.view.KeyEvent.ACTION_DOWN && e.repeatCount == 0) Native.looper(cmd)
        return true
    }
}

/** Recordings of what you play, saved as WAV in the app's files and shared through the share sheet. */
object Takes {
    var recording by mutableStateOf(false)
        private set
    var seconds by mutableStateOf(0f)
    var last by mutableStateOf<java.io.File?>(null)
    private var file: java.io.File? = null
    private var withBacking_ = false

    fun dir(context: Context) = java.io.File(context.filesDir, "recordings").apply { mkdirs() }
    fun list(context: Context) = dir(context).listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()

    fun toggle(context: Context) = if (recording) stop() else start(context)

    private fun start(context: Context) {
        if (!Amp.on) { Rig.message = "Turn the amp on first."; return }
        if (Backing.loaded) Listen.request(context) { ok ->
            if (!ok) Rig.message = "Recording your guitar only."
            begin(context, ok)
        } else begin(context, false)
    }

    private fun begin(context: Context, withBacking: Boolean): Boolean {
        val name = "AmpForge " + java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.US).format(java.util.Date()) + ".wav"
        val f = java.io.File(dir(context), name)
        if (!Native.recStart(f.path, withBacking)) { Rig.message = "Couldn't start recording."; return false }
        file = f; recording = true; last = null; withBacking_ = withBacking; Listen.heard = false
        return true
    }

    fun stop() {
        if (!recording) return
        val secs = Native.recStop()
        recording = false; seconds = 0f
        Listen.stopIfIdle()
        val f = file ?: return
        if (secs < 0.5f) { f.delete(); Rig.message = "Recording too short."; return }
        if (withBacking_ && !Listen.heard) Rig.message = "The backing came through silent, so only your guitar was recorded. Start the video playing, then record."
        saving = true
        compressTake(f) { m4a -> saving = false; last = m4a ?: f }
    }

    var saving by mutableStateOf(false)

    /** Length in seconds for the recordings list. */
    fun length(f: java.io.File): Int = try {
        android.media.MediaMetadataRetriever().run {
            setDataSource(f.path)
            val ms = extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            release(); (ms / 1000).toInt()
        }
    } catch (_: Exception) { 0 }

    fun mime(f: java.io.File) = when (f.extension) { "mp4" -> "video/mp4"; "m4a" -> "audio/mp4"; else -> "audio/wav" }

    fun share(context: Context, f: java.io.File) {
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.updates", f)
        val send = Intent(Intent.ACTION_SEND).setType(mime(f)).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, "Share recording"))
    }

    fun play(context: Context, f: java.io.File) {
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.updates", f)
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime(f)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { context.startActivity(view) } catch (_: Exception) { share(context, f) }
    }
}

/**
 * One capture of the backing track, shared by recordings and chord display, so Android's
 * screen-recording prompt is shown once and both features use the same session.
 */
object Listen {
    /** Set by MainActivity: shows Android's screen-recording prompt. */
    var ask: (() -> Unit)? = null
    var chords by mutableStateOf(false)
    var active by mutableStateOf(false)
        private set
    /** Set once real (non-silent) backing audio arrives, so an empty capture can be reported. */
    @Volatile var heard = false
    private var capture: BackingCapture? = null
    private var waiting: ((Boolean) -> Unit)? = null

    /** Calls back with true once the backing is being captured, false if the user declined. */
    fun request(context: Context, onReady: (Boolean) -> Unit) {
        if (active) return onReady(true)
        val prompt = ask ?: return onReady(false)
        waiting = onReady
        prompt()
    }

    fun onConsent(context: Context, code: Int, data: Intent?) {
        if (data == null || code != android.app.Activity.RESULT_OK) return finish(false)
        ContextCompat.startForegroundService(context, Intent(context, AmpService::class.java)
            .putExtra(AmpService.EXTRA_CODE, code).putExtra(AmpService.EXTRA_PROJECTION, data))
    }

    /** Called by AmpService once it is a media-projection foreground service. */
    fun started(service: Service, code: Int, data: Intent) {
        try {
            val mpm = service.getSystemService(android.media.projection.MediaProjectionManager::class.java)
            val projection = mpm.getMediaProjection(code, data) ?: return failed()
            capture = BackingCapture(projection).also { it.start() }
            active = true
            finish(true)
        } catch (_: Exception) {
            failed()
        }
    }

    fun failed() { Rig.message = "Couldn't capture the backing track."; finish(false) }

    private fun finish(ok: Boolean) { val w = waiting; waiting = null; w?.invoke(ok) }

    fun stopIfIdle() {
        if (Takes.recording || VideoTake.recording || chords) return
        capture?.stop(); capture = null; active = false
    }
}

/** Captures this app's own media playback (the YouTube backing in the WebView), not the amp itself. */
class BackingCapture(private val projection: android.media.projection.MediaProjection) {
    @Volatile private var running = false
    private var thread: Thread? = null

    @android.annotation.SuppressLint("MissingPermission")  // RECORD_AUDIO is granted before the amp can turn on
    fun start() {
        projection.registerCallback(object : android.media.projection.MediaProjection.Callback() {}, Handler(Looper.getMainLooper()))
        val config = android.media.AudioPlaybackCaptureConfiguration.Builder(projection)
            // No UID filter: WebView can play from a helper process with its own UID, which a filter would miss.
            // The amp plays as USAGE_GAME, so leaving it out stops the guitar being recorded twice.
            .addMatchingUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(android.media.AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = android.media.AudioFormat.Builder()
            .setEncoding(android.media.AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(48000)
            .setChannelMask(android.media.AudioFormat.CHANNEL_IN_STEREO).build()
        val rec = android.media.AudioRecord.Builder().setAudioFormat(format).setAudioPlaybackCaptureConfig(config).build()
        running = true
        thread = Thread {
            val buf = FloatArray(960 * 2)
            rec.startRecording()
            while (running) {
                val n = rec.read(buf, 0, buf.size, android.media.AudioRecord.READ_BLOCKING)
                if (n > 0) {
                    if (!Listen.heard) for (i in 0 until n) if (kotlin.math.abs(buf[i]) > 1e-4f) { Listen.heard = true; break }
                    Native.recPushBacking(buf, n / 2)
                    if (Listen.chords) Native.chordPush(buf, n / 2)
                }
            }
            rec.stop(); rec.release()
        }.apply { priority = Thread.MAX_PRIORITY; start() }
    }

    fun stop() {
        running = false
        thread?.join(500)
        projection.stop()
    }
}
