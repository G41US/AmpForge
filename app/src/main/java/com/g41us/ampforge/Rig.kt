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
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.net.URL


data class MusicRecording(
    val id: String,
    val title: String,
    val artist: String,
    val firstReleaseDate: String?,
    val durationMs: Int?,
)

private var lastMusicBrainzRequestAt = 0L

/** Online recording/version lookup using the public MusicBrainz metadata API. */
suspend fun searchMusicBrainz(query: String): List<MusicRecording> = withContext(Dispatchers.IO) {
    val clean = query.trim()
    require(clean.isNotEmpty()) { "Enter a song title first." }
    val waitMs = synchronized(MusicRecording::class.java) {
        (1000L - (System.currentTimeMillis() - lastMusicBrainzRequestAt)).coerceAtLeast(0L)
    }
    if (waitMs > 0) kotlinx.coroutines.delay(waitMs)
    synchronized(MusicRecording::class.java) { lastMusicBrainzRequestAt = System.currentTimeMillis() }

    val luceneText = clean.replace("\\\\", "\\\\\\\\").replace("\\", "\\\\").replace("\\"", "\\\\\\\" )
    val queryValue = "recording:\\\"$luceneText\\\""
    val encoded = URLEncoder.encode(queryValue, "UTF-8")
    val connection = (URL("https://musicbrainz.org/ws/2/recording/?query=$encoded&fmt=json&limit=20").openConnection() as HttpURLConnection)
    try {
        connection.requestMethod = "GET"
        connection.connectTimeout = 12000
        connection.readTimeout = 12000
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", "AmpForge/1.4.6 (https://github.com/G41US/AmpForge)")
        val code = connection.responseCode
        if (code !in 200..299) throw java.io.IOException("Music search service returned HTTP $code")
        val body = connection.inputStream.bufferedReader().use { it.readText() }
        val recordings = JSONObject(body).optJSONArray("recordings") ?: JSONArray()
        buildList {
            for (i in 0 until recordings.length()) {
                val item = recordings.optJSONObject(i) ?: continue
                val credits = item.optJSONArray("artist-credit") ?: JSONArray()
                val artist = buildString {
                    for (j in 0 until credits.length()) {
                        val credit = credits.optJSONObject(j) ?: continue
                        val artistObject = credit.optJSONObject("artist")
                        append(credit.optString("name").ifBlank { artistObject?.optString("name").orEmpty() })
                        append(credit.optString("joinphrase"))
                    }
                }.trim()
                val title = item.optString("title").trim()
                if (title.isNotEmpty()) add(MusicRecording(
                    id = item.optString("id"),
                    title = title,
                    artist = artist.ifBlank { "Unknown artist" },
                    firstReleaseDate = item.optString("first-release-date").takeIf { it.isNotBlank() },
                    durationMs = item.optInt("length", 0).takeIf { it > 0 },
                ))
            }
        }
    } finally {
        connection.disconnect()
    }
}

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
        song("Bohemian Rhapsody (solo)", "Queen", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 7f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 2.5f, P.REV_MIX to 3f),
        song("We Will Rock You", "Queen", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.MID to 7f, P.TREBLE to 6f, P.CAB_TYPE to 2f),
        song("We Are the Champions", "Queen", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 7f, P.REV_MIX to 3f),
        song("Crazy Little Thing Called Love", "Queen", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.TREBLE to 6.5f, P.CAB_TYPE to 0f, P.REV_MIX to 2f),
        song("Another One Bites the Dust", "Queen", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.BASS to 6.5f, P.MID to 6f, P.CAB_TYPE to 1f),
        song("Killer Queen", "Queen", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.TREBLE to 6.5f, P.REV_MIX to 3f),
        song("Stairway to Heaven (solo)", "Led Zeppelin", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 7f, P.DELAY_ON to 1f, P.DELAY_TIME to 380f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("Whole Lotta Love", "Led Zeppelin", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 7f, P.CAB_TYPE to 2f),
        song("Black Dog", "Led Zeppelin", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("Rock and Roll", "Led Zeppelin", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.MID to 6.5f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("Kashmir", "Led Zeppelin", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.MID to 6f, P.BASS to 6f, P.CAB_TYPE to 2f),
        song("Ramble On", "Led Zeppelin", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.CAB_TYPE to 2f),
        song("Since I've Been Loving You", "Led Zeppelin", P.AMP_MODEL to LEAD, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 7f, P.REV_MIX to 3f),
        song("While My Guitar Gently Weeps (solo)", "The Beatles", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 7f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("Come Together", "The Beatles", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.BASS to 6.5f, P.MID to 6f, P.CAB_TYPE to 1f),
        song("Day Tripper", "The Beatles", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.TREBLE to 6f, P.CAB_TYPE to 1f),
        song("Ticket to Ride", "The Beatles", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.TREBLE to 6f, P.CAB_TYPE to 0f),
        song("Help!", "The Beatles", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.MID to 6f, P.TREBLE to 6f, P.CAB_TYPE to 1f),
        song("I Saw Her Standing There", "The Beatles", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.TREBLE to 6.5f, P.CAB_TYPE to 1f),
        song("And I Love Her", "The Beatles", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 3.5f, P.TREBLE to 5.5f, P.REV_MIX to 2f),
        song("Get Back", "The Beatles", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.MID to 6.5f, P.CAB_TYPE to 1f),
        song("A Hard Day's Night", "The Beatles", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.TREBLE to 6.5f, P.CAB_TYPE to 1f),
        song("I Feel Fine", "The Beatles", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.TREBLE to 6f, P.CAB_TYPE to 0f),
        song("Eruption", "Van Halen", P.AMP_MODEL to LEAD, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 6f, P.TREBLE to 7f, P.PRESENCE to 7f, P.CAB_TYPE to 2f),
        song("Ain't Talkin' 'Bout Love", "Van Halen", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("Panama", "Van Halen", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 6f, P.CAB_TYPE to 2f),
        song("Jump", "Van Halen", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("You Really Got Me", "The Kinks", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("Gimme Shelter", "The Rolling Stones", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 6.5f, P.CAB_TYPE to 1f),
        song("Satisfaction", "The Rolling Stones", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 1f),
        song("Angie", "The Rolling Stones", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.REV_MIX to 3f),
        song("Start Me Up", "The Rolling Stones", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.MID to 6.5f, P.TREBLE to 6f, P.CAB_TYPE to 1f),
        song("Livin' on a Prayer", "Bon Jovi", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("Wanted Dead or Alive", "Bon Jovi", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.TREBLE to 6.5f, P.REV_MIX to 3f),
        song("You Give Love a Bad Name", "Bon Jovi", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 6f, P.CAB_TYPE to 2f),
        song("Don't Stop Believin'", "Journey", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 6.5f, P.CAB_TYPE to 1f),
        song("Separate Ways", "Journey", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("More Than a Feeling", "Boston", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6.5f, P.DELAY_ON to 1f, P.DELAY_TIME to 360f, P.DELAY_MIX to 2f),
        song("Carry On Wayward Son", "Kansas", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("Free Fallin'", "Tom Petty", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 0f, P.REV_MIX to 2f),
        song("American Girl", "Tom Petty", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.TREBLE to 6.5f, P.CAB_TYPE to 1f),
        song("Mary Jane's Last Dance", "Tom Petty", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 6f, P.CAB_TYPE to 1f),
        song("Dream On (solo)", "Aerosmith", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 7f, P.REV_MIX to 3f),
        song("Walk This Way", "Aerosmith", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("Sweet Emotion", "Aerosmith", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.BASS to 6f, P.CAB_TYPE to 2f),
        song("The Final Countdown", "Europe", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("Eye of the Tiger", "Survivor", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("The Chain", "Fleetwood Mac", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.MID to 6.5f, P.CAB_TYPE to 1f),
        song("Go Your Own Way", "Fleetwood Mac", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.TREBLE to 6f, P.CAB_TYPE to 1f),
        song("Rhiannon", "Fleetwood Mac", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.REV_MIX to 3f),
        song("The Joker", "Steve Miller Band", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5f, P.MID to 6f, P.CAB_TYPE to 1f),
        song("Fly Like an Eagle", "Steve Miller Band", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("Bark at the Moon", "Ozzy Osbourne", P.AMP_MODEL to METAL, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8f, P.MID to 5f, P.TREBLE to 7f, P.CAB_TYPE to 2f),
        song("Crazy Babies", "Ozzy Osbourne", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("Holy Wars", "Megadeth", P.AMP_MODEL to METAL, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8.5f, P.MID to 5f, P.TREBLE to 7f, P.CAB_TYPE to 2f),
        song("Symphony of Destruction", "Megadeth", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("Walk", "Pantera", P.AMP_MODEL to METAL, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 9f, P.BASS to 6.5f, P.MID to 4.5f, P.CAB_TYPE to 2f),
        song("Psychosocial", "Slipknot", P.AMP_MODEL to METAL, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 9f, P.BASS to 6f, P.MID to 4f, P.CAB_TYPE to 2f),
        song("Chop Suey!", "System of a Down", P.AMP_MODEL to METAL, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8.5f, P.MID to 5f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("Toxicity", "System of a Down", P.AMP_MODEL to METAL, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8.5f, P.MID to 5f, P.CAB_TYPE to 2f),
        song("Duality", "Slipknot", P.AMP_MODEL to METAL, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 9f, P.MID to 4.5f, P.CAB_TYPE to 2f),
        song("The Unforgiven", "Metallica", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("Seek & Destroy", "Metallica", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("One (intro)", "Metallica", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("One (heavy rhythm)", "Metallica", P.AMP_MODEL to METAL, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8.5f, P.MID to 4.5f, P.CAB_TYPE to 2f),
        song("The Sound of Silence", "Simon & Garfunkel", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 3.5f, P.TREBLE to 6f, P.CAB_TYPE to 0f, P.REV_MIX to 3f),
        song("House of the Rising Sun", "The Animals", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.MID to 6f, P.REV_MIX to 3f),
        song("Bad Moon Rising", "Creedence Clearwater Revival", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5f, P.TREBLE to 6f, P.CAB_TYPE to 1f),
        song("Fortunate Son", "Creedence Clearwater Revival", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("Proud Mary", "Creedence Clearwater Revival", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.MID to 6.5f, P.CAB_TYPE to 1f),
        song("Folsom Prison Blues", "Johnny Cash", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5f, P.TREBLE to 6.5f, P.CAB_TYPE to 0f),
        song("Ring of Fire", "Johnny Cash", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 0f),
        song("Take It Easy", "Eagles", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.MID to 6f, P.TREBLE to 6.5f, P.CAB_TYPE to 1f),
        song("Lyin' Eyes", "Eagles", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.REV_MIX to 3f),
        song("Take Me Home, Country Roads", "John Denver", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.TREBLE to 6f, P.CAB_TYPE to 0f, P.REV_MIX to 2f),
        song("The Gambler", "Kenny Rogers", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 5.5f, P.CAB_TYPE to 0f),
        song("Tennessee Whiskey", "Chris Stapleton", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.MID to 6.5f, P.REV_MIX to 3f),
        song("Wagon Wheel", "Old Crow Medicine Show", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.TREBLE to 6f, P.CAB_TYPE to 0f),
        song("Friends in Low Places", "Garth Brooks", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5f, P.MID to 6f, P.TREBLE to 6f, P.CAB_TYPE to 1f),
        song("The Dance", "Garth Brooks", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.REV_MIX to 3f),
        song("Before He Cheats", "Carrie Underwood", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 6f, P.CAB_TYPE to 2f),
        song("Need You Now", "Lady A", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.DELAY_ON to 1f, P.DELAY_TIME to 380f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("The Scientist", "Coldplay", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.REV_MIX to 3.5f),
        song("Yellow", "Coldplay", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.DELAY_ON to 1f, P.DELAY_TIME to 400f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("Clocks", "Coldplay", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("Fix You (lead)", "Coldplay", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 2.5f, P.REV_MIX to 4f),
        song("Viva La Vida", "Coldplay", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.TREBLE to 6.5f, P.REV_MIX to 3f),
        song("Chasing Cars", "Snow Patrol", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 2.5f, P.REV_MIX to 3f),
        song("Wonderwall (lead)", "Oasis", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 2f),
        song("Don't Look Back in Anger", "Oasis", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.MID to 6f, P.TREBLE to 6f, P.CAB_TYPE to 1f),
        song("The Middle", "Jimmy Eat World", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("All the Small Things", "blink-182", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 5f, P.CAB_TYPE to 2f),
        song("What's My Age Again?", "blink-182", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.TREBLE to 6f, P.CAB_TYPE to 2f),
        song("Misery Business", "Paramore", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("Decode", "Paramore", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.DELAY_ON to 1f, P.DELAY_TIME to 380f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("The Only Exception", "Paramore", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.REV_MIX to 3f),
        song("Iris", "Goo Goo Dolls", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.REV_MIX to 3f),
        song("My Hero", "Foo Fighters", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6f, P.CAB_TYPE to 2f),
        song("Times Like These", "Foo Fighters", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.CAB_TYPE to 2f),
        song("Sweetness", "Jimmy Eat World", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.CAB_TYPE to 2f),
        song("The Kill", "Thirty Seconds to Mars", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("Boulevard of Broken Dreams (lead)", "Green Day", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("Kryptonite", "3 Doors Down", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 6f, P.CAB_TYPE to 2f),
        song("How You Remind Me", "Nickelback", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("Numb", "Linkin Park", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("In the End", "Linkin Park", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 5f, P.CAB_TYPE to 2f),
        song("What I've Done", "Linkin Park", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 2f),
        song("Californication (rhythm)", "Red Hot Chili Peppers", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.CAB_TYPE to 1f),
        song("Dani California", "Red Hot Chili Peppers", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("Otherside", "Red Hot Chili Peppers", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("Black Summer", "Red Hot Chili Peppers", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 6f, P.CAB_TYPE to 2f),
        song("Drive", "Incubus", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("Pardon Me", "Incubus", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("Everlong (acoustic)", "Foo Fighters", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 0f, P.REV_MIX to 3f),
        song("The Less I Know the Better", "Tame Impala", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.REV_MIX to 3f),
        song("Do I Wanna Know? (lead)", "Arctic Monkeys", P.AMP_MODEL to LEAD, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 6f, P.CAB_TYPE to 2f),
        song("505", "Arctic Monkeys", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.DELAY_ON to 1f, P.DELAY_TIME to 450f, P.DELAY_MIX to 3f, P.REV_MIX to 4f),
        song("Take Me Out (lead)", "Franz Ferdinand", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 360f, P.DELAY_MIX to 2f),
        song("Feel Good Inc.", "Gorillaz", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.MID to 6f, P.CAB_TYPE to 1f),
        song("Clint Eastwood", "Gorillaz", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.CAB_TYPE to 0f),
        song("Seven Nation Army (octave riff)", "The White Stripes", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 6f, P.BASS to 7f, P.CAB_TYPE to 2f),
        song("Bad to the Bone", "George Thorogood", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("The House Is Rockin'", "Stevie Ray Vaughan", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 7f, P.CAB_TYPE to 1f),
        song("Mary Had a Little Lamb", "Stevie Ray Vaughan", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 7f, P.TREBLE to 6f, P.CAB_TYPE to 1f),
        song("Born Under a Bad Sign", "Albert King", P.AMP_MODEL to LEAD, P.AMP_GAIN to 5.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 7f, P.REV_MIX to 2f),
        song("Pride and Joy (lead)", "Stevie Ray Vaughan", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 7f, P.REV_MIX to 2.5f),
        song("The Sky Is Crying", "Stevie Ray Vaughan", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 7f, P.REV_MIX to 3f),
        song("Wicked Game", "Chris Isaak", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 5f, P.CHORUS_MIX to 4f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 2f),
        song("Losing My Religion", "R.E.M.", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("Man on the Moon", "R.E.M.", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 0f),
        song("The One I Love", "R.E.M.", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 6f, P.CAB_TYPE to 1f),
        song("I Love Rock 'n Roll", "Joan Jett", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6f, P.CAB_TYPE to 2f),
        song("Call Me", "Blondie", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.TREBLE to 6.5f, P.CAB_TYPE to 1f),
        song("Heart of Glass", "Blondie", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.REV_MIX to 3f),
        song("The Boys Are Back in Town", "Thin Lizzy", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("Jailbreak", "Thin Lizzy", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6.5f, P.CAB_TYPE to 2f),
        song("Ace of Spades", "Motörhead", P.AMP_MODEL to METAL, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8.5f, P.MID to 5f, P.TREBLE to 7f, P.CAB_TYPE to 2f),
        song("Breaking the Law", "Judas Priest", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("Living After Midnight", "Judas Priest", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("The Number of the Beast", "Iron Maiden", P.AMP_MODEL to METAL, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8.5f, P.MID to 5f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("Run to the Hills", "Iron Maiden", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("Nothing Else Matters (clean intro)", "Metallica", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("The Day That Never Comes (lead)", "Metallica", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8f, P.MID to 5.5f, P.DELAY_ON to 1f, P.DELAY_TIME to 380f, P.DELAY_MIX to 2f),
        song("Nothing Else Matters (solo)", "Metallica", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 2.5f, P.REV_MIX to 3f),
        song("The Scientist (lead)", "Coldplay", P.AMP_MODEL to LEAD, P.AMP_GAIN to 5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.DELAY_ON to 1f, P.DELAY_TIME to 450f, P.DELAY_MIX to 2f, P.REV_MIX to 4f),
        song("A Thousand Years", "Christina Perri", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("Perfect", "Ed Sheeran", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.REV_MIX to 3f),
        song("Thinking Out Loud", "Ed Sheeran", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 5.5f, P.REV_MIX to 3f),
        song("Shape of You", "Ed Sheeran", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 3.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Bad Habits", "Ed Sheeran", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.DELAY_ON to 1f, P.DELAY_TIME to 320f, P.DELAY_MIX to 2f),
        song("Someone You Loved", "Lewis Capaldi", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.REV_MIX to 3.5f),
        song("Shallow", "Lady Gaga & Bradley Cooper", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.MID to 6f, P.REV_MIX to 3f),
        song("Rolling in the Deep", "Adele", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5f, P.MID to 6f, P.TREBLE to 6f, P.CAB_TYPE to 1f),
        song("Someone Like You", "Adele", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 3.5f, P.REV_MIX to 3f),
        song("Halo", "Beyoncé", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("Locked Out of Heaven", "Bruno Mars", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.CAB_TYPE to 1f),
        song("Treasure", "Bruno Mars", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.CAB_TYPE to 1f),
        song("Uptown Funk", "Mark Ronson ft. Bruno Mars", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.TREBLE to 6.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 2f, P.CHORUS_MIX to 2f),
        song("Get Lucky", "Daft Punk", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.CAB_TYPE to 1f),
        song("Blinding Lights", "The Weeknd", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 320f, P.DELAY_MIX to 2f),
        song("As It Was", "Harry Styles", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("Shivers", "Ed Sheeran", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Riptide", "Vance Joy", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.REV_MIX to 3f),
        song("Ho Hey", "The Lumineers", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 0f, P.REV_MIX to 2f),
        song("Ophelia", "The Lumineers", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("Stolen Dance", "Milky Chance", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f),
        song("Take on Me", "a-ha", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 5f, P.CHORUS_MIX to 4f, P.REV_MIX to 3f),
        song("Africa (lead)", "Toto", P.AMP_MODEL to LEAD, P.AMP_GAIN to 5.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.DELAY_ON to 1f, P.DELAY_TIME to 360f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("Rosanna (lead)", "Toto", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 380f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("Samba Pa Ti", "Santana", P.AMP_MODEL to LEAD, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 7f, P.REV_MIX to 3f),
        song("Europa", "Santana", P.AMP_MODEL to LEAD, P.AMP_GAIN to 5.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.MID to 7f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 2f, P.REV_MIX to 4f),
        song("Black Magic Woman", "Santana", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.MID to 7f, P.REV_MIX to 3f),
        song("Wonderful World", "Sam Cooke", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 5.5f, P.CAB_TYPE to 0f, P.REV_MIX to 2f),
        song("Knockin' on Heaven's Door", "Bob Dylan", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 0f, P.REV_MIX to 2.5f),
        song("Redemption Song", "Bob Marley", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 5.5f, P.CAB_TYPE to 0f, P.REV_MIX to 2f),
        song("Could You Be Loved", "Bob Marley", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.CAB_TYPE to 1f),
        song("Three Little Birds (lead)", "Bob Marley", P.AMP_MODEL to LEAD, P.AMP_GAIN to 5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.MID to 6f, P.REV_MIX to 2f),
        song("Diarabi", "Flavour", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.TREBLE to 6.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 2.5f),
        song("Ada Ada", "Flavour", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.MID to 6f, P.TREBLE to 6f, P.REV_MIX to 2f),
        song("Nwa Baby (Ashawo Remix)", "Flavour", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.CAB_TYPE to 1f),
        song("Personally", "P-Square", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("Do Me", "P-Square", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.TREBLE to 6f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("No One Like You", "P-Square", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.REV_MIX to 3f),
        song("African Bad Gyal", "Wizkid ft. Chris Brown", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 320f, P.DELAY_MIX to 2f),
        song("Ojuelegba", "Wizkid", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 0f, P.REV_MIX to 2.5f),
        song("Fever", "Wizkid", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("If", "Davido", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Unavailable", "Davido ft. Musa Keys", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.DELAY_ON to 1f, P.DELAY_TIME to 320f, P.DELAY_MIX to 2f),
        song("Champion Sound", "Davido & Focalistic", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.TREBLE to 6f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("On the Low", "Burna Boy", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.MID to 6f, P.TREBLE to 6f, P.CAB_TYPE to 0f),
        song("Last Last", "Burna Boy", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 2.5f),
        song("Anybody", "Burna Boy", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Love Nwantiti", "CKay", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.REV_MIX to 3f),
        song("Dumebi", "Rema", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.TREBLE to 6.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Calm Down", "Rema", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 320f, P.DELAY_MIX to 2f),
        song("Sability", "Ayra Starr", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.TREBLE to 6.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Rush", "Ayra Starr", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.DELAY_ON to 1f, P.DELAY_TIME to 300f, P.DELAY_MIX to 2f),
        song("Peru", "Fireboy DML", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Vibration", "Fireboy DML", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Jowo", "Davido", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.REV_MIX to 3f),
        song("Duduke", "Simi", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.REV_MIX to 3f),
        song("Jericho", "Simi ft. Patoranking", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Gongo Aso", "9ice", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.MID to 6f, P.TREBLE to 6f, P.CAB_TYPE to 1f),
        song("Yahooze", "Olu Maintain", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.TREBLE to 6.5f, P.CAB_TYPE to 1f),
        song("African China", "African China", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.MID to 6f, P.TREBLE to 5.5f, P.CAB_TYPE to 0f),
        song("Ifeoma", "Fally Ipupa", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Sweet Mother", "Prince Nico Mbarga", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 0f),
        song("Malaika", "Miriam Makeba", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.REV_MIX to 3f),
        song("Waka Waka", "Shakira", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Hips Don't Lie", "Shakira", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Despacito", "Luis Fonsi", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("La Bamba", "Ritchie Valens", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.TREBLE to 6.5f, P.CAB_TYPE to 0f),
        song("The Loco-Motion", "Little Eva", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.TREBLE to 6f, P.CAB_TYPE to 0f),
        song("I'm Yours", "Jason Mraz", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.REV_MIX to 3f),
        song("I'm Still Standing", "Elton John", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Your Song", "Elton John", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 3.5f, P.REV_MIX to 3f),
        song("The Boys of Summer (lead)", "Don Henley", P.AMP_MODEL to LEAD, P.AMP_GAIN to 5.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.DELAY_ON to 1f, P.DELAY_TIME to 400f, P.DELAY_MIX to 2f),
        song("Don't Fear the Reaper", "Blue Öyster Cult", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 6f, P.MID to 6.5f, P.TREBLE to 6f, P.CAB_TYPE to 1f),
        song("More Human Than Human", "White Zombie", P.AMP_MODEL to METAL, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8.5f, P.MID to 4.5f, P.CAB_TYPE to 2f),
        song("Black Hole Sun", "Soundgarden", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("Man in the Box", "Alice in Chains", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 5f, P.CAB_TYPE to 2f),
        song("Would?", "Alice in Chains", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.BASS to 6f, P.CAB_TYPE to 2f),
        song("Rooster", "Alice in Chains", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("The Beautiful People", "Marilyn Manson", P.AMP_MODEL to METAL, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_LEVEL to 8.5f, P.MID to 4.5f, P.CAB_TYPE to 2f),
        song("The Kids Aren't Alright", "The Offspring", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("Self Esteem", "The Offspring", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 2f),
        song("I Believe in a Thing Called Love", "The Darkness", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 6f, P.MID to 6f, P.CAB_TYPE to 2f),
        song("Are You Gonna Be My Girl", "Jet", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 6f, P.CAB_TYPE to 2f),
        song("Song 2", "Blur", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 6f, P.MID to 5f, P.CAB_TYPE to 2f),
        song("Parklife", "Blur", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5.5f, P.MID to 6f, P.CAB_TYPE to 1f),
        song("Feel Good Hit of the Summer", "Queens of the Stone Age", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 6f, P.MID to 5f, P.CAB_TYPE to 2f),
        song("No One Knows", "Queens of the Stone Age", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 8f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 6f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("Go with the Flow", "Queens of the Stone Age", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 7.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("Seven Nation Army (clean practice)", "The White Stripes", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 5.5f, P.CAB_TYPE to 0f),
        song("Bad Romance", "Lady Gaga", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Firework", "Katy Perry", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("Love Story", "Taylor Swift", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.REV_MIX to 2.5f),
        song("You Belong with Me", "Taylor Swift", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 0f, P.REV_MIX to 2f),
        song("Anti-Hero", "Taylor Swift", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Levitating", "Dua Lipa", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Don't Start Now", "Dua Lipa", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f),
        song("Seven Nation Army (solo tone)", "The White Stripes", P.AMP_MODEL to LEAD, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 5f, P.MID to 6f, P.CAB_TYPE to 2f),
        // Alternate recordings are distinct entries for artist/version disambiguation.
        song("Tennessee Whiskey", "George Jones", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.TREBLE to 7f, P.PRESENCE to 6.5f, P.CAB_TYPE to 0f, P.REV_MIX to 2f),
        song("Hallelujah", "Leonard Cohen", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 3.5f, P.MID to 5.5f, P.TREBLE to 5.5f, P.CAB_TYPE to 0f, P.REV_MIX to 3.5f),
        song("Hallelujah", "Jeff Buckley", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 2.5f, P.CHORUS_MIX to 1.5f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 2f, P.REV_MIX to 4f),
        song("Hurt", "Nine Inch Nails", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.MID to 6f, P.CAB_TYPE to 1f, P.REV_MIX to 1.5f),
        song("Hurt", "Johnny Cash", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 3.5f, P.TREBLE to 5.5f, P.CAB_TYPE to 0f, P.REV_MIX to 3.5f),
        song("The Sound of Silence", "Disturbed", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.MID to 6f, P.DELAY_ON to 1f, P.DELAY_TIME to 430f, P.DELAY_MIX to 2.5f, P.REV_MIX to 5f),
        song("I Will Always Love You", "Dolly Parton", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.TREBLE to 6f, P.CAB_TYPE to 0f, P.REV_MIX to 3f),
        song("I Will Always Love You", "Whitney Houston", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.DELAY_ON to 1f, P.DELAY_TIME to 400f, P.DELAY_MIX to 2f, P.REV_MIX to 4f),
    )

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
