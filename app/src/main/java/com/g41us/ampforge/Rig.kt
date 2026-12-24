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
    val artistId: String? = null,
    val previewUrl: String? = null,
    val genre: String? = null,
)

/** Apple's song search first (fast, has genre and a 30 s preview); MusicBrainz if Apple fails. */
suspend fun searchSongs(query: String): List<MusicRecording> =
    try { searchItunes(query).ifEmpty { searchMusicBrainz(query) } } catch (_: Exception) { searchMusicBrainz(query) }

suspend fun searchItunes(query: String): List<MusicRecording> = withContext(Dispatchers.IO) {
    val url = "https://itunes.apple.com/search?media=music&entity=song&limit=50&term=" + URLEncoder.encode(query.trim(), "UTF-8")
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.connectTimeout = 10000; c.readTimeout = 10000
        if (c.responseCode !in 200..299) throw java.io.IOException("Song search HTTP ${c.responseCode}")
        val a = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optJSONArray("results") ?: JSONArray()
        rankRecordings(query, buildList {
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val title = o.optString("trackName").trim()
                if (title.isEmpty() || o.optString("kind") != "song") continue
                add(MusicRecording(
                    id = "it" + o.optLong("trackId"),
                    title = title,
                    artist = o.optString("artistName").ifBlank { "Unknown artist" },
                    firstReleaseDate = o.optString("releaseDate").take(10).takeIf { it.isNotBlank() },
                    durationMs = o.optInt("trackTimeMillis", 0).takeIf { it > 0 },
                    previewUrl = o.optString("previewUrl").takeIf { it.startsWith("https://") },
                    genre = o.optString("primaryGenreName").takeIf { it.isNotBlank() },
                ))
            }
        }, byDate = false)
    } finally { c.disconnect() }
}

private var lastMusicBrainzRequestAt = 0L

/** Online recording/version lookup using the public MusicBrainz metadata API. */
suspend fun searchMusicBrainz(query: String): List<MusicRecording> = withContext(Dispatchers.IO) {
    val clean = query.trim()
    require(clean.isNotEmpty()) { "Enter a song title first." }

    val luceneText = clean.replace("\\", "\\\\").replace("\"", "\\\"")
    // Exact title first, but also match "title + artist" typed together (e.g. "what once was hers").
    val words = luceneText.replace(Regex("[^\\p{L}\\p{N}\\s]"), " ").trim().split(Regex("\\s+")).filter { it.isNotBlank() }.joinToString(" ")
    val queryValue = if (words.contains(' ')) "recording:\"$luceneText\"^3 OR (recording:($words) AND artist:($words))" else "recording:\"$luceneText\""
    val encoded = URLEncoder.encode(queryValue, "UTF-8")
    val requestUrl = "https://musicbrainz.org/ws/2/recording/?query=$encoded&fmt=json&limit=50"
    var attempt = 0
    var lastTemporaryCode = 0

    while (attempt < 3) {
        val waitMs = synchronized(MusicRecording::class.java) {
            (1000L - (System.currentTimeMillis() - lastMusicBrainzRequestAt)).coerceAtLeast(0L)
        }
        if (waitMs > 0) kotlinx.coroutines.delay(waitMs)
        synchronized(MusicRecording::class.java) { lastMusicBrainzRequestAt = System.currentTimeMillis() }

        val connection = (URL(requestUrl).openConnection() as HttpURLConnection)
        var retryDelayMs: Long? = null
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 12000
            connection.readTimeout = 12000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "AmpForge/1.11 ( https://github.com/G41US/AmpForge )")
            val code = connection.responseCode
            if (code in 200..299) {
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                val recordings = JSONObject(body).optJSONArray("recordings") ?: JSONArray()
                return@withContext rankRecordings(clean, buildList {
                    for (i in 0 until recordings.length()) {
                        val item = recordings.optJSONObject(i) ?: continue
                        val credits = item.optJSONArray("artist-credit") ?: JSONArray()
                        val artistId = credits.optJSONObject(0)?.optJSONObject("artist")?.optString("id")?.takeIf { it.isNotBlank() && it != "null" }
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
                            artistId = artistId,
                        ))
                    }
                })
            }

            if (code == 429 || code in 500..599) {
                lastTemporaryCode = code
                val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                val backoff = 1000L shl attempt
                retryDelayMs = ((retryAfter?.times(1000L)) ?: backoff).coerceIn(1000L, 15000L)
            } else {
                throw java.io.IOException("Music search failed (HTTP $code). Please check your connection and try again.")
            }
        } finally {
            connection.disconnect()
        }

        attempt++
        if (attempt < 3) kotlinx.coroutines.delay(retryDelayMs ?: (1000L shl (attempt - 1)))
    }

    val serviceMessage = when (lastTemporaryCode) {
        429 -> "Music search is receiving too many requests (HTTP 429). Please wait a moment and try again."
        503 -> "Music search is temporarily unavailable (HTTP 503). Please try again in a moment."
        else -> "Music search is temporarily unavailable (HTTP $lastTemporaryCode). Please try again in a moment."
    }
    throw java.io.IOException(serviceMessage)
}

/** "Kiss It Better x Purple Rain" → ["Kiss It Better", "Purple Rain"]; one song → just that song. */
fun mashupParts(query: String): List<String> =
    query.split(Regex("\\s+(?:x|vs\\.?|&|\\+|mashup)\\s+", RegexOption.IGNORE_CASE)).map { it.trim() }.filter { it.isNotEmpty() }

/**
 * The song you typed first (title match), then the artist you typed, then oldest release so
 * originals beat covers. Unrelated titles are dropped when real matches exist. One row per song + artist.
 */
/** byDate: MusicBrainz has no popularity, so oldest = original; Apple's own order is already by popularity. */
fun rankRecordings(query: String, list: List<MusicRecording>, byDate: Boolean = true): List<MusicRecording> {
    fun norm(x: String) = x.lowercase().substringBefore(" (").filter { it.isLetterOrDigit() }
    val q = norm(query)
    fun titleScore(r: MusicRecording): Int { val t = norm(r.title); return when { t.isEmpty() -> 2; t == q || q.startsWith(t) -> 0; t.contains(q) -> 1; else -> 2 } }
    val unique = list.distinctBy { norm(it.title) + "|" + it.artist.lowercase() }
    val good = unique.filter { titleScore(it) < 2 }
    return (if (good.size >= 3) good else unique)
        .sortedWith(compareBy<MusicRecording>(
            { titleScore(it) },
            { val a = norm(it.artist); if (a.length >= 4 && q.removePrefix(norm(it.title)).contains(a)) 0 else 1 },
            { if (byDate) it.firstReleaseDate ?: "9999" else "" },
        ))
        .take(25)
}

data class OnlineToneEntry(
    val id: String,
    val title: String,
    val artist: String,
    val part: String,
    val recordingMbid: String?,
    val description: String,
    val parameters: Map<String, Float>,
)

private const val ONLINE_TONE_LIBRARY_URL = "https://raw.githubusercontent.com/G41US/AmpForge/main/tone-library.json"

/** Downloads the editable, community/team-maintained AmpForge tone catalog. */
suspend fun fetchOnlineToneLibrary(): List<OnlineToneEntry> = withContext(Dispatchers.IO) {
    val connection = (URL(ONLINE_TONE_LIBRARY_URL).openConnection() as HttpURLConnection)
    try {
        connection.connectTimeout = 12000
        connection.readTimeout = 12000
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", "AmpForge/1.4.7 (https://github.com/G41US/AmpForge)")
        val code = connection.responseCode
        if (code !in 200..299) throw java.io.IOException("Tone library returned HTTP $code")
        val root = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        val tones = root.optJSONArray("tones") ?: JSONArray()
        buildList {
            for (i in 0 until tones.length()) {
                val item = tones.optJSONObject(i) ?: continue
                val p = item.optJSONObject("parameters") ?: continue
                val params = mutableMapOf<String, Float>()
                val keys = p.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = p.optDouble(key, Double.NaN)
                    if (value.isFinite()) params[key] = value.toFloat()
                }
                val title = item.optString("title").trim()
                val artist = item.optString("artist").trim()
                if (title.isNotEmpty() && artist.isNotEmpty() && params.isNotEmpty()) add(OnlineToneEntry(
                    id = item.optString("id", "$title-$artist"),
                    title = title,
                    artist = artist,
                    part = item.optString("part", "Full tone"),
                    recordingMbid = item.optString("recordingMbid").takeIf { it.isNotBlank() },
                    description = item.optString("description"),
                    parameters = params,
                ))
            }
        }
    } finally {
        connection.disconnect()
    }
}

/** Fetches artist genre tags only when the user requests a generated tone. */
suspend fun fetchMusicBrainzArtistGenres(artistId: String?): List<String> = withContext(Dispatchers.IO) {
    if (artistId.isNullOrBlank()) return@withContext emptyList()
    val waitMs = synchronized(MusicRecording::class.java) {
        (1100L - (System.currentTimeMillis() - lastMusicBrainzRequestAt)).coerceAtLeast(0L)
    }
    if (waitMs > 0) kotlinx.coroutines.delay(waitMs)
    synchronized(MusicRecording::class.java) { lastMusicBrainzRequestAt = System.currentTimeMillis() }
    val connection = (URL("https://musicbrainz.org/ws/2/artist/$artistId?inc=genres&fmt=json").openConnection() as HttpURLConnection)
    try {
        connection.connectTimeout = 10000
        connection.readTimeout = 10000
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", "AmpForge/1.4.7 (https://github.com/G41US/AmpForge)")
        if (connection.responseCode !in 200..299) return@withContext emptyList()
        val genres = JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).optJSONArray("genres") ?: JSONArray()
        (0 until genres.length()).mapNotNull { genres.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }
    } finally {
        connection.disconnect()
    }
}

private fun normalizedToneText(value: String) = value.lowercase().filter(Char::isLetterOrDigit)

private fun normalizedArtistText(value: String): String =
    normalizedToneText(value.substringBefore(" feat").substringBefore(" ft.").substringBefore(" featuring "))

/** Prefer recording MBID, then match title and artist robustly across recording credits/version suffixes. */
fun findOnlineTone(entries: List<OnlineToneEntry>, recording: MusicRecording): OnlineToneEntry? {
    entries.firstOrNull { it.recordingMbid?.isNotBlank() == true && it.recordingMbid == recording.id }?.let { return it }
    val title = normalizedToneText(recording.title)
    val artist = normalizedArtistText(recording.artist)
    if (title.isBlank() || artist.isBlank()) return null
    return entries.firstOrNull { tone ->
        val toneTitle = normalizedToneText(tone.title)
        val toneArtist = normalizedArtistText(tone.artist)
        val titleMatches = toneTitle == title ||
            (toneTitle.length >= 6 && title.length >= 6 && (toneTitle.contains(title) || title.contains(toneTitle)))
        val artistMatches = toneArtist == artist ||
            (toneArtist.length >= 5 && artist.length >= 5 && (toneArtist.contains(artist) || artist.contains(toneArtist)))
        titleMatches && artistMatches
    }
}

fun onlineTonePreset(tone: OnlineToneEntry): Preset {
    val values = P.DEFAULTS.copyOf()
    val ids = mapOf(
        "inputGain" to P.INPUT_GAIN, "gateOn" to P.GATE_ON, "gateThresh" to P.GATE_THRESH,
        "driveOn" to P.DRIVE_ON, "driveGain" to P.DRIVE_GAIN, "driveTone" to P.DRIVE_TONE, "driveLevel" to P.DRIVE_LEVEL,
        "ampOn" to P.AMP_ON, "ampModel" to P.AMP_MODEL, "ampGain" to P.AMP_GAIN, "bass" to P.BASS, "mid" to P.MID,
        "treble" to P.TREBLE, "presence" to P.PRESENCE, "ampVol" to P.AMP_VOL, "cabOn" to P.CAB_ON, "cabType" to P.CAB_TYPE,
        "delayOn" to P.DELAY_ON, "delayTime" to P.DELAY_TIME, "delayFb" to P.DELAY_FB, "delayMix" to P.DELAY_MIX,
        "revOn" to P.REV_ON, "revSize" to P.REV_SIZE, "revDamp" to P.REV_DAMP, "revMix" to P.REV_MIX,
        "master" to P.MASTER, "chorusOn" to P.CHORUS_ON, "chorusRate" to P.CHORUS_RATE,
        "chorusDepth" to P.CHORUS_DEPTH, "chorusMix" to P.CHORUS_MIX, "humCut" to P.HUM_CUT, "dehiss" to P.DEHISS,
    )
    tone.parameters.forEach { (key, value) -> ids[key]?.let { values[it] = value } }
    return Preset("${tone.title} · ${tone.part}", values, builtIn = true, artist = tone.artist, category = "Songs")
}

/**
 * Creates a labeled starter tone from artist genre tags and AmpForge's amp/effect controls.
 * This is a rules-based approximation, not audio analysis or an official artist preset.
 */
fun generateClosestTone(recording: MusicRecording, genres: List<String>): Preset {
    val hints = (genres + recording.artist + recording.title).joinToString(" ").lowercase()
    val values = P.DEFAULTS.copyOf()
    fun set(id: Int, value: Float) { values[id] = value }
    val metal = listOf("metal", "metalcore", "death", "thrash", "djent", "hardcore", "nu metal").any { it in hints }
    val blues = listOf("blues", "soul blues", "electric blues").any { it in hints }
    val country = listOf("country", "americana", "bluegrass", "western").any { it in hints }
    val ambient = listOf("shoegaze", "dream pop", "ambient", "post-rock", "ethereal").any { it in hints }
    val pop = listOf("pop", "r&b", "soul", "funk", "disco").any { it in hints }
    val rock = listOf("rock", "punk", "grunge", "alternative", "indie").any { it in hints }
    val model = when {
        metal -> 3f
        blues || ambient -> 2f
        rock -> 1f
        else -> 0f
    }
    set(P.AMP_ON, 1f); set(P.CAB_ON, 1f); set(P.AMP_MODEL, model)
    set(P.AMP_GAIN, when { metal -> 7.2f; blues -> 5.3f; rock -> 6.2f; country -> 4.3f; else -> 3.8f })
    set(P.BASS, if (metal) 6.1f else 5.2f)
    set(P.MID, when { metal -> 4.2f; blues -> 7f; rock -> 6f; else -> 5.5f })
    set(P.TREBLE, if (metal || rock) 6.2f else 5.8f)
    set(P.PRESENCE, if (metal) 6.4f else 5.2f)
    set(P.CAB_TYPE, if (metal || rock) 2f else 1f)
    set(P.DRIVE_ON, if (metal || rock || blues) 1f else 0f)
    set(P.DRIVE_GAIN, when { metal -> 1.5f; blues -> 3f; rock -> 3.8f; else -> 2f })
    set(P.DRIVE_LEVEL, if (metal) 8f else 6.5f)
    set(P.DRIVE_TONE, if (metal) 6f else 5.3f)
    set(P.GATE_ON, if (metal) 1f else 0f)
    set(P.GATE_THRESH, if (metal) -52f else -62f)
    set(P.CHORUS_ON, if (ambient || pop) 1f else 0f)
    set(P.CHORUS_RATE, if (ambient) 2.2f else 2.8f)
    set(P.CHORUS_DEPTH, if (ambient) 6f else 3.5f)
    set(P.CHORUS_MIX, if (ambient) 4.5f else 2.5f)
    set(P.DELAY_ON, if (ambient || blues) 1f else 0f)
    set(P.DELAY_TIME, if (blues) 420f else 380f)
    set(P.DELAY_FB, 2.5f); set(P.DELAY_MIX, if (ambient) 3.5f else 2f)
    set(P.REV_ON, 1f); set(P.REV_SIZE, if (ambient) 7f else 5f)
    set(P.REV_DAMP, 4f); set(P.REV_MIX, if (ambient) 4.5f else if (country) 3.2f else 2.5f)
    val genreLabel = genres.take(2).joinToString(", ").ifBlank { "general style cues" }
    return Preset("${recording.title} · Generated starter", values, builtIn = true,
        artist = "${recording.artist} · approximate ($genreLabel)", category = "Songs")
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
    /** Last presets used, newest first; feeds the stage-mode setlist. */
    val recent = mutableStateListOf<String>()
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
        prefs.getString("recent", null)?.let { s -> val a = JSONArray(s); for (i in 0 until a.length()) recent += a.getString(i) }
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

    /** For continuous controllers (phone tilt, expression pedal): no prefs write on every move. */
    fun setLive(id: Int, v: Float) { values[id] = v; Native.setParam(id, v) }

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
        // Community amp settings point to moderate gain and a clear, edge-of-breakup guitar; studio amp is not confirmed.
        song("Dangerous Woman", "Ariana Grande", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.BASS to 5.5f, P.MID to 6.5f, P.TREBLE to 6.5f, P.PRESENCE to 6f, P.CAB_TYPE to 1f, P.REV_ON to 1f, P.REV_SIZE to 5f, P.REV_DAMP to 4f, P.REV_MIX to 2.5f),
        song("Dangerous Woman (Solo)", "Ariana Grande", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 4.5f, P.BASS to 5.5f, P.MID to 6.5f, P.TREBLE to 6.5f, P.PRESENCE to 6f, P.CAB_TYPE to 2f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 2f, P.DRIVE_TONE to 5.5f, P.DRIVE_LEVEL to 6f, P.REV_ON to 1f, P.REV_SIZE to 5f, P.REV_DAMP to 4f, P.REV_MIX to 2.5f),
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
        song("Nothing Else Matters (clean)", "Metallica", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("Fade to Black (solo)", "Metallica", P.AMP_MODEL to LEAD, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.DELAY_ON to 1f, P.DELAY_TIME to 420f, P.DELAY_MIX to 3f, P.REV_MIX to 3f),
        song("The Trooper", "Iron Maiden", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 0f, P.DRIVE_LEVEL to 8f, P.MID to 5.5f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("Fear of the Dark", "Iron Maiden", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 0f, P.DRIVE_LEVEL to 8f, P.MID to 5f, P.CAB_TYPE to 2f),
        song("Crazy Train", "Ozzy Osbourne", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 1f, P.DRIVE_LEVEL to 8f, P.MID to 5.5f, P.TREBLE to 6.5f, P.CAB_TYPE to 2f),
        song("Sweet Home Alabama", "Lynyrd Skynyrd", P.AMP_MODEL to CRUNCH, P.AMP_GAIN to 5f, P.MID to 6.5f, P.TREBLE to 6.5f, P.CAB_TYPE to 1f, P.REV_MIX to 2f),
        song("Free Bird (solo)", "Lynyrd Skynyrd", P.AMP_MODEL to LEAD, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 4f, P.MID to 7f, P.DELAY_ON to 1f, P.DELAY_TIME to 360f, P.DELAY_MIX to 2f, P.REV_MIX to 3f),
        song("The Boys of Summer", "Don Henley", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 5f, P.CHORUS_MIX to 4f, P.DELAY_ON to 1f, P.DELAY_TIME to 380f, P.DELAY_MIX to 2f),
        song("Africa", "Toto", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4.5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 5f, P.CHORUS_MIX to 4f, P.CAB_TYPE to 0f, P.REV_MIX to 2.5f),
        song("Rosanna", "Toto", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 5f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.CAB_TYPE to 1f),
        song("Kiss It Better", "Rihanna", P.AMP_MODEL to LEAD, P.AMP_GAIN to 5.5f, P.BASS to 4.5f, P.MID to 6.5f, P.TREBLE to 6f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 3f, P.DRIVE_LEVEL to 6f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 4f, P.CHORUS_MIX to 3f, P.DELAY_ON to 1f, P.DELAY_TIME to 380f, P.DELAY_FB to 3f, P.DELAY_MIX to 3f, P.REV_SIZE to 8f, P.REV_MIX to 4.5f),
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
        song("The Unforgiven (clean verse)", "Metallica", P.AMP_MODEL to CLEAN, P.AMP_GAIN to 4f, P.CHORUS_ON to 1f, P.CHORUS_DEPTH to 3f, P.CHORUS_MIX to 2f, P.REV_MIX to 3f),
        song("The Unforgiven (heavy chorus)", "Metallica", P.AMP_MODEL to METAL, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 0f, P.DRIVE_LEVEL to 8f, P.BASS to 6.5f, P.MID to 4f, P.TREBLE to 6f, P.GATE_THRESH to -55f, P.CAB_TYPE to 2f, P.REV_MIX to 1f),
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
        song("Numb", "Linkin Park", P.AMP_MODEL to METAL, P.AMP_GAIN to 6.5f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 0f, P.DRIVE_LEVEL to 8f, P.MID to 5.5f, P.CAB_TYPE to 2f),
        song("In the End", "Linkin Park", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 0f, P.DRIVE_LEVEL to 8f, P.MID to 5f, P.CAB_TYPE to 2f),
        song("What I've Done", "Linkin Park", P.AMP_MODEL to METAL, P.AMP_GAIN to 7f, P.DRIVE_ON to 1f, P.DRIVE_GAIN to 0f, P.DRIVE_LEVEL to 8f, P.TREBLE to 6f, P.CAB_TYPE to 2f),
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
        // unslop-anything-ignore sparkle-icon -- preset name 'Highlife Sparkle', not an icon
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
        val keep = setOf(P.INPUT_GAIN, P.MASTER, P.MUTE, P.LOOP_LEVEL, P.HUM_CUT, P.DEHISS, P.GATE_THRESH, P.DRUMS_ON, P.DRUM_STYLE, P.TEMPO, P.DRUM_LEVEL, P.WAH_TILT)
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
        recent.remove(p.name); recent.add(0, p.name)
        while (recent.size > 12) recent.removeAt(recent.lastIndex)
        prefs.edit().putString("recent", JSONArray(recent.toList()).toString()).apply()
        save()
    }

    /** Saves the current rig, or the given values (a shared or matched tone), as a preset and switches to it. */
    fun saveCurrentAs(name: String, v: FloatArray? = null) {
        if (v != null) for (i in 0 until P.COUNT) if (i != P.INPUT_GAIN && i != P.MASTER && i != P.MUTE) set(i, v[i])
        val p = Preset(name.trim().ifEmpty { "My Rig" }, values.toFloatArray(), if (v == null) modelName else null, if (v == null) irName else null)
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
