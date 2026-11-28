package com.g41us.ampforge

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Preset(val name: String, val values: FloatArray, val model: String? = null, val ir: String? = null, val builtIn: Boolean = false,
                  val artist: String? = null, val category: String = "Mine")

/** The current rig: every knob, the loaded neural model and cab IR. Survives restarts. */
object Rig {
    val values = mutableStateListOf<Float>().apply { addAll(P.DEFAULTS.toList()) }
    var modelName by mutableStateOf<String?>(null)
    var irName by mutableStateOf<String?>(null)
    var presetName by mutableStateOf("Classic Crunch")
    var userPresets = mutableStateListOf<Preset>()
    var message by mutableStateOf<String?>(null)
    var learning by mutableStateOf(false)
    val noiseFloor: Float? get() = prefs.getFloat("noiseFloor", 1f).takeIf { it < 0f }

    /** Listens to 2 s of the guitar sitting still, then sets the gate just above that noise. */
    fun learnNoise() {
        if (learning) return
        if (!Amp.on) { message = "Turn the amp on first."; return }
        learning = true
        Native.learnNoise()
        scope.launch {
            kotlinx.coroutines.delay(300)
            var db = Native.learnedNoise()
            while (db > 0f) { kotlinx.coroutines.delay(100); db = Native.learnedNoise() }
            learning = false
            prefs.edit().putFloat("noiseFloor", db).apply()
            val t = (db + 6f).coerceIn(-90f, -20f)
            set(P.GATE_ON, 1f)
            set(P.GATE_THRESH, Math.round(t).toFloat())
            message = "Noise gate set to ${Math.round(t)} dB for your rig."
        }
    }

    private lateinit var app: Context
    private val prefs get() = app.getSharedPreferences("rig", Context.MODE_PRIVATE)

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        prefs.getString("values", null)?.let { s ->
            val a = JSONArray(s)
            for (i in 0 until minOf(a.length(), P.COUNT)) values[i] = a.getDouble(i).toFloat()
        }
        values[P.MUTE] = 0f
        modelName = prefs.getString("model", null)?.takeIf { modelFile(it).exists() }
        irName = prefs.getString("ir", null)?.takeIf { irFile(it).exists() }
        presetName = prefs.getString("preset", presetName) ?: presetName
        prefs.getString("presets", null)?.let { s ->
            val a = JSONArray(s)
            for (i in 0 until a.length()) userPresets += presetFromJson(a.getJSONObject(i))
        }
        pushAll()
    }

    operator fun get(id: Int) = values[id]
    fun on(id: Int) = values[id] > 0.5f

    fun set(id: Int, v: Float) {
        if (values[id] == v) return
        values[id] = v
        Native.setParam(id, v)
        if (id != P.MUTE) save()
    }

    fun toggle(id: Int) = set(id, if (on(id)) 0f else 1f)

    /** Sends everything to the engine, including the model and IR files. */
    fun pushAll() {
        for (i in 0 until P.COUNT) Native.setParam(i, values[i])
        val m = modelName?.let { modelFile(it).path }
        val ir = irName?.let { irFile(it).path }
        scope.launch(Dispatchers.IO) {
            m?.let { Native.loadNam(it) }
            ir?.let { Native.loadIr(it) }
        }
    }

    /** Re-sends the IR after the engine restarts at a new sample rate. */
    fun reloadIr() { irName?.let { n -> scope.launch(Dispatchers.IO) { Native.loadIr(irFile(n).path) } } }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    var loading by mutableStateOf(false)

    private fun save() {
        prefs.edit()
            .putString("values", JSONArray(values.map { it.toDouble() }).toString())
            .putString("model", modelName)
            .putString("ir", irName)
            .putString("preset", presetName)
            .apply()
    }

    // ---------------------------------------------------------------- presets
    private const val CLEAN = 0f; private const val CRUNCH = 1f; private const val LEAD = 2f; private const val METAL = 3f

    /** Song tones: our best match for the recorded guitar sound, not official artist presets. */
    val songPresets: List<Preset> = listOf(
        song("Back in Black", "AC/DC", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.MID to 6.5f, P.TREBLE to 6.5f, P.PRESENCE to 6f, P.CAB_TYPE to 2f, P.REV_MIX to 1.5f),
        song("Thunderstruck", "AC/DC", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.MID to 7f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f, P.REV_MIX to 2f),
        song("Smoke on the Water", "Deep Purple", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.MID to 7f, P.TREBLE to 5.5f, P.CAB_TYPE to 2f, P.REV_MIX to 2f),
        song("Paranoid", "Black Sabbath", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6f, P.TREBLE to 4.5f, P.CAB_TYPE to 2f),
        song("Purple Haze", "Jimi Hendrix", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 9f, P.DRIVE_TONE to 6f, P.CAB_TYPE to 2f, P.REV_MIX to 2f),
        song("Sweet Child O' Mine", "Guns N' Roses", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6.5f, P.MID to 6.5f, P.TREBLE to 6f, P.CAB_TYPE to 2f,
            P.DELAY_ON to 1f, P.DELAY_TIME to 350f, P.DELAY_FB to 2f, P.DELAY_MIX to 2f, P.REV_MIX to 2.5f),
        song("Hotel California", "Eagles", P.AMP_MODEL to LEAD, P.AMP_GAIN to 5.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.CAB_TYPE to 1f,
            P.DELAY_ON to 1f, P.DELAY_TIME to 380f, P.DELAY_FB to 3f, P.DELAY_MIX to 2.5f, P.REV_MIX to 3f),
        song("Comfortably Numb (solo)", "Pink Floyd", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.DRIVE_TONE to 5.5f, P.CAB_TYPE to 2f,
            P.DELAY_ON to 1f, P.DELAY_TIME to 440f, P.DELAY_FB to 4f, P.DELAY_MIX to 3f, P.REV_SIZE to 8f, P.REV_MIX to 4f),
        song("Smooth", "Santana", P.AMP_MODEL to LEAD, P.AMP_GAIN to 7f, P.MID to 7f, P.TREBLE to 4.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.CAB_TYPE to 2f, P.REV_MIX to 2.5f),
        song("Smells Like Teen Spirit", "Nirvana", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 9f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 6f, P.DRIVE_TONE to 4f, P.BASS to 6f, P.MID to 4f, P.CAB_TYPE to 2f),
        song("Come As You Are", "Nirvana", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_RATE to 3f, P.CHORUS_DEPTH to 7f, P.CHORUS_MIX to 6f, P.CAB_TYPE to 2f),
        song("Seven Nation Army", "The White Stripes", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 9f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 8f, P.BASS to 7f, P.TREBLE to 4f, P.CAB_TYPE to 2f),
        song("Enter Sandman", "Metallica", P.AMP_MODEL to METAL, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 0f, P.DRIVE_LEVEL to 8f, P.DRIVE_TONE to 6f,
            P.BASS to 6.5f, P.MID to 3f, P.TREBLE to 6.5f, P.GATE_THRESH to -55f, P.CAB_TYPE to 2f, P.REV_MIX to 0.5f),
        song("Master of Puppets", "Metallica", P.AMP_MODEL to METAL, P.AMP_GAIN to 7.5f, P.BASS to 7f, P.MID to 2.5f, P.TREBLE to 7f, P.GATE_THRESH to -50f, P.CAB_TYPE to 2f, P.REV_MIX to 0.5f),
        song("Sultans of Swing", "Dire Straits", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5.5f, P.MID to 6f, P.TREBLE to 6.5f, P.PRESENCE to 6.5f, P.CAB_TYPE to 1f, P.REV_MIX to 2.5f),
        song("Every Breath You Take", "The Police", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_RATE to 2f, P.CHORUS_DEPTH to 6f, P.CHORUS_MIX to 5f,
            P.DELAY_ON to 1f, P.DELAY_TIME to 330f, P.DELAY_FB to 2f, P.DELAY_MIX to 2f, P.CAB_TYPE to 0f, P.REV_MIX to 2.5f),
        song("Under the Bridge", "Red Hot Chili Peppers", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.CAB_TYPE to 0f, P.REV_MIX to 3f),
        song("Wonderwall", "Oasis", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 3.5f, P.TREBLE to 7f, P.CAB_TYPE to 0f, P.REV_MIX to 2f),
        song("Johnny B. Goode", "Chuck Berry", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 4.5f, P.TREBLE to 6.5f, P.CAB_TYPE to 0f, P.REV_MIX to 3f),
    )

        song("Wish You Were Here", "Pink Floyd", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.TREBLE to 6f, P.CAB_TYPE to 1f, P.REV_MIX to 3f),
        song("Another Brick in the Wall (solo)", "Pink Floyd", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6.5f, P.MID to 7f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 2.5f, P.REV_MIX to 3f),
        song("Money", "Pink Floyd", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.MID to 7f, P.CAB_TYPE to 2f),
        song("Layla", "Derek and the Dominos", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("Wonderful Tonight", "Eric Clapton", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.DELAY_ON to 1f, P.DELAY_TIME to 360f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("Tears in Heaven", "Eric Clapton", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6.5f, P.CAB_TYPE to 0f, P.REV_MIX to 3.5f),
        song("Pride and Joy", "Stevie Ray Vaughan", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 7f, P.TREBLE to 6f, P.CAB_TYPE to 1f),
        song("Texas Flood", "Stevie Ray Vaughan", P.AMP_MODEL to LEAD, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 7f, P.REV_MIX to 3f),
        song("Little Wing", "Jimi Hendrix", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 5f, P.CHORUS_MIX to 3f, P.REV_MIX to 4f),
        song("The Wind Cries Mary", "Jimi Hendrix", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.TREBLE to 5f, P.REV_MIX to 3f),
        song("Voodoo Child (Slight Return)", "Jimi Hendrix", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 8f, P.TREBLE to 6f, P.CAB_TYPE to 2f),
        song("Beat It (solo)", "Michael Jackson", P.AMP_MODEL to LEAD, P.AMP_GAIN to 7f, P.MID to 6.5f, P.DELAY_ON to 1f, P.DELAY_TIME to 380f, P.DELAY_MIX to 2f, P.REV_MIX to 2.5f),
        song("Billie Jean", "Michael Jackson", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.CAB_TYPE to 0f),
        song("Rebel Rebel", "David Bowie", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.MID to 6f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("Are You Gonna Go My Way", "Lenny Kravitz", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("Mr. Brightside", "The Killers", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("Use Somebody", "Kings of Leon", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 400f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("Californication", "Red Hot Chili Peppers", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.CAB_TYPE to 1f, P.REV_MIX to 2.5f),
        song("Scar Tissue", "Red Hot Chili Peppers", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.DELAY_ON to 1f, P.DELAY_TIME to 330f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("Snow (Hey Oh)", "Red Hot Chili Peppers", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.CAB_TYPE to 1f),
        song("Basket Case", "Green Day", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 5.5f, P.TREBLE to 6f, P.CAB_TYPE to 2f),
        song("American Idiot", "Green Day", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 5f, P.CAB_TYPE to 2f),
        song("Californication (lead)", "Red Hot Chili Peppers", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 360f, P.DELAY_MIX to 2.5f),
        song("Boulevard of Broken Dreams", "Green Day", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("Zombie", "The Cranberries", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.BASS to 6.5f, P.MID to 5f, P.CAB_TYPE to 2f),
        song("Creep", "Radiohead", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 6f, P.TREBLE to 6f, P.CAB_TYPE to 2f),
        song("High and Dry", "Radiohead", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6.5f, P.REV_MIX to 3f),
        song("Do I Wanna Know?", "Arctic Monkeys", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.BASS to 6f, P.MID to 6f, P.CAB_TYPE to 2f),
        song("R U Mine?", "Arctic Monkeys", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 6f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("Take Me Out", "Franz Ferdinand", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("Seven Nation Army (live lead)", "The White Stripes", P.AMP_MODEL to LEAD, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 6f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("Killing in the Name", "Rage Against the Machine", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.BASS to 6f, P.MID to 4f, P.CAB_TYPE to 2f),
        song("Everlong", "Foo Fighters", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("The Pretender", "Foo Fighters", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 6f, P.TREBLE to 6f, P.CAB_TYPE to 2f),
        song("Nothing Else Matters", "Metallica", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("Fade to Black (solo)", "Metallica", P.AMP_MODEL to LEAD, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 3f, P.REV_MIX to 3f),
        song("Nothing Else Matters (lead)", "Metallica", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 380f, P.DELAY_MIX to 2f),
        song("The Trooper", "Iron Maiden", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 0f, P.DRIVE_LEVEL to 8f, P.MID to 5.5f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("Fear of the Dark", "Iron Maiden", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 0f, P.DRIVE_LEVEL to 8f, P.MID to 5f, P.CAB_TYPE to 2f),
        song("Crazy Train", "Ozzy Osbourne", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 1f, P.DRIVE_LEVEL to 8f, P.MID to 5.5f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("Sweet Home Alabama", "Lynyrd Skynyrd", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5f, P.MID to 6.5f, P.TREBLE to 6.5f, P.CAB_TYPE to 1f, P.REV_MIX to 2f),
        song("Free Bird (solo)", "Lynyrd Skynyrd", P.AMP_MODEL to LEAD, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 7f, P.DELAY_ON to 1f, P.DELAY_TIME to 360f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("The Boys of Summer", "Don Henley", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 5f, P.CHORUS_MIX to 4f, P.DELAY_ON to 1f, P.DELAY_TIME to 380f, P.DELAY_MIX to 2f),
        song("Africa", "Toto", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 5f, P.CHORUS_MIX to 4f, P.CAB_TYPE to 0f, P.REV_MIX to 2.5f),
        song("Rosanna", "Toto", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.CAB_TYPE to 1f),
        song("Purple Rain", "Prince", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.DELAY_ON to 1f, P.DELAY_TIME to 450f, P.DELAY_MIX to 3f, P.REV_SIZE to 8f, P.REV_MIX to 4f),
        song("The Thrill Is Gone", "B.B. King", P.AMP_MODEL to LEAD, P.AMP_GAIN to 5.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 7f, P.TREBLE to 5f, P.REV_MIX to 3f),
        song("Crossroads", "Cream", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 7f, P.CAB_TYPE to 2f),
        song("La Grange", "ZZ Top", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6f, P.TREBLE to 6f, P.CAB_TYPE to 2f),
        song("Reptilia", "The Strokes", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 5f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("Last Nite", "The Strokes", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 2f),
        song("Plug In Baby", "Muse", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 7f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("Hysteria", "Muse", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 6f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("The Man Who Sold the World", "David Bowie", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6f, P.CAB_TYPE to 2f),
        song("Ain't No Sunshine", "Bill Withers", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 5.5f, P.CAB_TYPE to 0f, P.REV_MIX to 2f),
        song("Is This Love", "Bob Marley", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.MID to 6f, P.TREBLE to 5.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Three Little Birds", "Bob Marley", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 0f, P.REV_MIX to 2f),
        song("No Woman No Cry", "Bob Marley", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.MID to 6f, P.REV_MIX to 3f),
        song("Oye Como Va", "Santana", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.CAB_TYPE to 1f),
        song("Bamboleo", "Gipsy Kings", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.TREBLE to 6.5f, P.CAB_TYPE to 1f, P.REV_MIX to 2.5f),
        song("Jerusalema", "Master KG", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Essence", "Wizkid", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 3.5f, P.TREBLE to 6.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 300f, P.DELAY_MIX to 2f),
        song("Ye", "Burna Boy", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.MID to 5.5f, P.TREBLE to 6f, P.CAB_TYPE to 0f),
        song("Fall", "Davido", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("African Queen", "2Baba", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.MID to 6f, P.TREBLE to 5.5f, P.REV_MIX to 3f),
    val stylePresets: List<Preset> = listOf(
        style("Glass Clean", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6.5f, P.PRESENCE to 6f, P.CAB_TYPE to 0f, P.REV_MIX to 3f, P.REV_SIZE to 6f),
        style("Highlife Sparkle", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 7f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.CAB_TYPE to 0f, P.REV_MIX to 2f),
        style("Afrobeats Pluck", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 3.5f, P.MID to 6f, P.TREBLE to 7f, P.DELAY_ON to 1f, P.DELAY_TIME to 180f, P.DELAY_FB to 1f, P.DELAY_MIX to 2f, P.CAB_TYPE to 1f, P.REV_MIX to 1.5f),
        style("Funk Rhythm", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.BASS to 4f, P.MID to 6f, P.TREBLE to 7f, P.GATE_THRESH to -55f, P.CAB_TYPE to 1f, P.REV_MIX to 1f),
        style("Country Twang", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.TREBLE to 7.5f, P.PRESENCE to 6.5f, P.DELAY_ON to 1f, P.DELAY_TIME to 120f, P.DELAY_FB to 1f, P.DELAY_MIX to 3f, P.CAB_TYPE to 0f),
        style("Classic Crunch"),
        style("Blues Breaker", P.AMP_GAIN to 4.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.DRIVE_TONE to 6f, P.DRIVE_LEVEL to 6.5f, P.CAB_TYPE to 1f, P.MID to 6f),
        style("Rock Rhythm", P.AMP_GAIN to 7.5f, P.MID to 6f, P.TREBLE to 6f, P.CAB_TYPE to 2f, P.REV_MIX to 1.5f),
        style("Lead Solo", P.AMP_MODEL to LEAD, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.DRIVE_LEVEL to 8f,
            P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_FB to 3f, P.DELAY_MIX to 2.5f, P.REV_MIX to 2.5f),
        style("Modern Metal", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 0f, P.DRIVE_TONE to 6f, P.DRIVE_LEVEL to 8f,
            P.GATE_THRESH to -55f, P.BASS to 6f, P.MID to 3.5f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f, P.REV_MIX to 0.5f),
        style("Djent", P.AMP_MODEL to METAL, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 0f, P.DRIVE_LEVEL to 9f, P.DRIVE_TONE to 7f,
            P.GATE_THRESH to -48f, P.BASS to 5.5f, P.MID to 3f, P.TREBLE to 7f, P.PRESENCE to 7f, P.CAB_TYPE to 2f, P.REV_MIX to 0f),
        style("Shoegaze Wall", P.AMP_MODEL to LEAD, P.AMP_GAIN to 8f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 7f, P.CHORUS_MIX to 5f,
            P.DELAY_ON to 1f, P.DELAY_TIME to 500f, P.DELAY_FB to 6f, P.DELAY_MIX to 4f, P.REV_SIZE to 9f, P.REV_MIX to 7f),
        style("Ambient Swells", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 600f, P.DELAY_FB to 6f, P.DELAY_MIX to 4f,
            P.REV_SIZE to 9f, P.REV_MIX to 6f, P.CAB_TYPE to 0f),
    )

    val builtInPresets get() = songPresets + stylePresets

    private fun values(overrides: Array<out Pair<Int, Float>>): FloatArray {
        val v = P.DEFAULTS.copyOf()
        for ((k, x) in overrides) v[k] = x
        return v
    }

    private fun song(name: String, artist: String, vararg o: Pair<Int, Float>) = Preset(name, values(o), builtIn = true, artist = artist, category = "Songs")
    private fun style(name: String, vararg o: Pair<Int, Float>) = Preset(name, values(o), builtIn = true, category = "Styles")

    fun apply(p: Preset) {
        val keep = setOf(P.INPUT_GAIN, P.MASTER, P.MUTE, P.LOOP_LEVEL, P.HUM_CUT, P.DEHISS, P.GATE_THRESH)
        for (i in 0 until P.COUNT) if (i !in keep) set(i, p.values[i])
        // The gate follows your rig's measured noise, never going below what the preset asks for.
        val floor = noiseFloor
        set(P.GATE_THRESH, if (floor != null) maxOf(p.values[P.GATE_THRESH], floor + 6f) else p.values[P.GATE_THRESH])
        scope.launch {
            if (p.model != null && modelFile(p.model).exists() && p.model != modelName) setModel(p.model)
            if (p.ir != null && irFile(p.ir).exists() && p.ir != irName) setIr(p.ir)
            if (p.values[P.CAB_TYPE] == P.CAB_CUSTOM.toFloat() && irName == null) set(P.CAB_TYPE, 2f)
        }
        presetName = p.name
        save()
    }

    fun saveCurrentAs(name: String) {
        val p = Preset(name.trim().ifEmpty { "My Rig" }, values.toFloatArray(), modelName, irName)
        userPresets.removeAll { it.name == p.name }
        userPresets.add(0, p)
        presetName = p.name
        savePresets()
        save()
    }

    fun deletePreset(p: Preset) { userPresets.remove(p); savePresets() }

    private fun savePresets() {
        val a = JSONArray()
        for (p in userPresets) a.put(JSONObject().apply {
            put("name", p.name)
            put("values", JSONArray(p.values.map { it.toDouble() }))
            put("model", p.model ?: JSONObject.NULL)
            put("ir", p.ir ?: JSONObject.NULL)
        })
        prefs.edit().putString("presets", a.toString()).apply()
    }

    private fun presetFromJson(o: JSONObject): Preset {
        val v = P.DEFAULTS.copyOf()
        val a = o.getJSONArray("values")
        for (i in 0 until minOf(a.length(), P.COUNT)) v[i] = a.getDouble(i).toFloat()
        return Preset(o.getString("name"), v, o.optString("model").takeIf { o.has("model") && !o.isNull("model") },
            o.optString("ir").takeIf { o.has("ir") && !o.isNull("ir") })
    }

    // ---------------------------------------------------------------- model and IR library
    private fun dir(name: String) = File(app.filesDir, name).apply { mkdirs() }
    fun modelFile(name: String) = File(dir("models"), name)
    fun irFile(name: String) = File(dir("irs"), name)
    fun models() = dir("models").listFiles()?.map { it.name }?.sorted().orEmpty()
    fun irs() = dir("irs").listFiles()?.map { it.name }?.sorted().orEmpty()

    suspend fun setModel(name: String?) {
        if (name == null) { Native.unloadNam(); modelName = null; save(); return }
        loading = true
        val r = withContext(Dispatchers.IO) { Native.loadNam(modelFile(name).path) }
        loading = false
        if (r.startsWith("!")) { message = r.drop(1); return }
        if (r.isNotEmpty()) message = r
        modelName = name
        set(P.AMP_MODEL, P.MODEL_NEURAL.toFloat())
        save()
    }

    suspend fun setIr(name: String) {
        val r = withContext(Dispatchers.IO) { Native.loadIr(irFile(name).path) }
        if (r.isNotEmpty()) { message = r; return }
        irName = name
        set(P.CAB_TYPE, P.CAB_CUSTOM.toFloat())
        save()
    }

    fun deleteModel(name: String) {
        if (modelName == name) { Native.unloadNam(); modelName = null; save() }
        modelFile(name).delete()
    }
    fun deleteIr(name: String) {
        if (irName == name) { irName = null; set(P.CAB_TYPE, 2f) }
        irFile(name).delete()
    }

    /** Copies a picked file into the library. Returns the stored name, or null with [message] set. */
    suspend fun import(context: Context, uri: Uri, kind: String): String? = withContext(Dispatchers.IO) {
        val ext = if (kind == "models") ".nam" else ".wav"
        var name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "file$ext"
        if (!name.endsWith(ext, ignoreCase = true)) {
            message = if (kind == "models") "Pick a .nam amp model file." else "Pick a .wav cab IR file."
            return@withContext null
        }
        name = name.replace(Regex("[^A-Za-z0-9._ -]"), "_")
        val target = File(dir(kind), name)
        try {
            context.contentResolver.openInputStream(uri)?.use { i -> target.outputStream().use { i.copyTo(it) } }
                ?: throw IllegalStateException()
            name
        } catch (_: Exception) {
            target.delete()
            message = "Couldn't read that file."
            null
        }
    }
}
