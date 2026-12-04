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
        try {
            if (Build.VERSION.SDK_INT >= 30) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(1, n)
        } catch (_: Exception) {
            stopSelf()
        }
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

    fun dir(context: Context) = java.io.File(context.filesDir, "recordings").apply { mkdirs() }
    fun list(context: Context) = dir(context).listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()

    fun toggle(context: Context) = if (recording) stop() else start(context)

    private fun start(context: Context) {
        if (!Amp.on) { Rig.message = "Turn the amp on first."; return }
        val name = "AmpForge " + java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.US).format(java.util.Date()) + ".wav"
        val f = java.io.File(dir(context), name)
        if (!Native.recStart(f.path)) { Rig.message = "Couldn't start recording."; return }
        file = f; recording = true; last = null
    }

    fun stop() {
        if (!recording) return
        val secs = Native.recStop()
        recording = false; seconds = 0f
        val f = file ?: return
        if (secs < 0.5f) { f.delete(); Rig.message = "Recording too short."; return }
        last = f
    }

    fun share(context: Context, f: java.io.File) {
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.updates", f)
        val send = Intent(Intent.ACTION_SEND).setType("audio/wav").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, "Share recording"))
    }

    fun play(context: Context, f: java.io.File) {
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.updates", f)
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "audio/wav").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { context.startActivity(view) } catch (_: Exception) { share(context, f) }
    }
}
