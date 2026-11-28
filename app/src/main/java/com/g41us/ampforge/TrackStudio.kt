package com.g41us.ampforge

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

enum class TrackPart(val label: String) {
    DRUMS("Drums"), BASS("Bass"), RHYTHM("Rhythm guitar"), LEAD("Lead guitar"), KEYS("Keys / other")
}

/** User-imported, multi-stem practice tracks. Audio remains on the user's device. */
object TrackStudio {
    data class Stem(val part: TrackPart, var uri: String? = null, var enabled: Boolean = true, var volume: Float = 1f)
    data class SongTracks(val title: String, val stems: MutableList<Stem> = TrackPart.values().map { Stem(it) }.toMutableList())

    private lateinit var app: Context
    private val prefs get() = app.getSharedPreferences("track_studio", Context.MODE_PRIVATE)
    val songs = mutableStateListOf<SongTracks>()
    var selectedSong by mutableStateOf("")
    var playing by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    private val players = mutableListOf<MediaPlayer>()

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        prefs.getString("library", null)?.let { json ->
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val song = SongTracks(o.getString("title"))
                val stems = o.optJSONArray("stems")
                if (stems != null) for (j in 0 until minOf(stems.length(), song.stems.size)) {
                    val s = stems.getJSONObject(j)
                    song.stems[j].uri = s.optString("uri").takeIf { it.isNotBlank() }
                    song.stems[j].enabled = s.optBoolean("enabled", true)
                    song.stems[j].volume = s.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f)
                }
                songs += song
            }
        }
    }

    fun song(title: String): SongTracks {
        songs.firstOrNull { it.title == title }?.let { return it }
        return SongTracks(title).also { songs += it; selectedSong = title; save() }
    }

    fun assign(title: String, part: TrackPart, uri: Uri) {
        val s = song(title).stems[part.ordinal]
        s.uri = uri.toString()
        try { app.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        save()
        message = "${part.label} track added"
    }

    fun toggle(title: String, part: TrackPart, enabled: Boolean) {
        song(title).stems[part.ordinal].enabled = enabled
        save()
        if (playing) play()
    }

    fun volume(title: String, part: TrackPart, value: Float) {
        song(title).stems[part.ordinal].volume = value.coerceIn(0f, 1f)
        save()
        players.getOrNull(part.ordinal)?.setVolume(value, value)
    }

    fun play() {
        stop()
        val song = songs.firstOrNull { it.title == selectedSong } ?: return
        val active = song.stems.filter { it.enabled && it.uri != null }
        if (active.isEmpty()) { message = "Import at least one stem for this song."; return }
        var prepared = 0
        var failed = false
        val pending = mutableListOf<MediaPlayer>()
        for (stem in active) {
            try {
                val p = MediaPlayer()
                p.setDataSource(app, Uri.parse(stem.uri))
                p.setVolume(stem.volume, stem.volume)
                p.isLooping = true
                p.setOnPreparedListener {
                    pending += p
                    prepared++
                    if (prepared == active.size && !failed) {
                        pending.forEach { it.start() }
                        playing = true
                    }
                }
                p.setOnErrorListener { _, _, _ -> failed = true; message = "Couldn't play one of the imported audio files."; true }
                p.prepareAsync()
                players += p
            } catch (_: Exception) { failed = true; message = "Couldn't open a track file." }
        }
    }

    fun stop() {
        playing = false
        players.forEach { try { it.stop() } catch (_: Exception) {}; try { it.release() } catch (_: Exception) {} }
        players.clear()
    }

    private fun save() {
        val arr = JSONArray()
        songs.forEach { song -> arr.put(JSONObject().apply {
            put("title", song.title)
            val stems = JSONArray()
            song.stems.forEach { stem -> stems.put(JSONObject().apply {
                put("uri", stem.uri ?: "")
                put("enabled", stem.enabled)
                put("volume", stem.volume.toDouble())
            }) }
            put("stems", stems)
        }) }
        prefs.edit().putString("library", arr.toString()).apply()
    }
}
