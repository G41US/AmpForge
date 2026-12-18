package com.g41us.ampforge

/** Bridge to the C++ audio engine (app/src/main/cpp). */
object Native {
    /** False if the engine library failed to load (e.g. unsupported CPU); the UI still works. */
    val loaded: Boolean = try { System.loadLibrary("ampforge"); true } catch (_: Throwable) { false }

    /** Returns "" when audio started, otherwise a readable error. */
    fun start(inputId: Int, outputId: Int, lowLatency: Boolean): String =
        if (loaded) nStart(inputId, outputId, lowLatency) else "The audio engine isn't available on this device."
    fun stop() { if (loaded) nStop() }
    fun isRunning() = loaded && nIsRunning()
    fun takeDisconnected() = loaded && nTakeDisconnected()
    fun setParam(id: Int, value: Float) { if (loaded) nSetParam(id, value) }

    /** "!message" on failure, otherwise "" or a warning note. */
    fun loadNam(path: String): String = if (loaded) nLoadNam(path) else "!The audio engine isn't available."
    fun unloadNam() { if (loaded) nUnloadNam() }

    /** "" on success, else an error. */
    fun loadIr(path: String): String = if (loaded) nLoadIr(path) else "The audio engine isn't available."

    /** Fills [hz, level, inPeak, outPeak, cpuLoad, latencyMs]. */
    fun poll(out: FloatArray, wantPitch: Boolean) { if (loaded) nPoll(out, wantPitch) }
    fun describe(): String = if (loaded) nDescribe() else ""

    /** Records the final output (amp, effects, looper) to a WAV file. */
    fun recStart(path: String, withBacking: Boolean) = loaded && nRecStart(path, withBacking)
    fun recPushBacking(stereo: FloatArray, frames: Int) { if (loaded) nRecPushBacking(stereo, frames) }
    fun recStop(): Float = if (loaded) nRecStop() else 0f
    fun recSeconds(): Float = if (loaded) nRecSeconds() else 0f

    /** Backing-track audio for chord recognition; chord() returns -1 or 0..11 major, 12..23 minor. */
    fun chordPush(stereo: FloatArray, frames: Int) { if (loaded) nChordPush(stereo, frames) }
    fun chord(): Int = if (loaded) nChord() else -1
    /** Backing tone snapshot: [bass, lowMid, mid, treble, presence (dB), flatness 0..1]; false on silence. */
    fun toneProfile(out: FloatArray) = loaded && nToneProfile(out)
    fun drumBeat(): Int = if (loaded) nDrumBeat() else 0

    /** Measures 2 s of idle input. learnedNoise() returns 1 while measuring, then the floor in dB. */
    fun learnNoise() { if (loaded) nLearnNoise() }
    fun learnedNoise(): Float = if (loaded) nLearnedNoise() else -96f

    /** Looper commands: 1 = main button, 2 = stop/play, 3 = undo, 4 = clear. */
    fun looper(cmd: Int) { if (loaded) nLooper(cmd) }
    /** Fills [state, position 0..1, length seconds, canUndo]. State: 0 empty, 1 rec, 2 play, 3 dub, 4 stopped. */
    fun looperPoll(out: FloatArray) { if (loaded) nLooperPoll(out) }

    @JvmStatic private external fun nStart(inputId: Int, outputId: Int, lowLatency: Boolean): String
    @JvmStatic private external fun nStop()
    @JvmStatic private external fun nIsRunning(): Boolean
    @JvmStatic private external fun nTakeDisconnected(): Boolean
    @JvmStatic private external fun nSetParam(id: Int, value: Float)
    @JvmStatic private external fun nLoadNam(path: String): String
    @JvmStatic private external fun nUnloadNam()
    @JvmStatic private external fun nLoadIr(path: String): String
    @JvmStatic private external fun nPoll(out: FloatArray, wantPitch: Boolean)
    @JvmStatic private external fun nDescribe(): String
    @JvmStatic private external fun nRecStart(path: String, backing: Boolean): Boolean
    @JvmStatic private external fun nRecPushBacking(stereo: FloatArray, frames: Int)
    @JvmStatic private external fun nRecStop(): Float
    @JvmStatic private external fun nRecSeconds(): Float
    @JvmStatic private external fun nChordPush(stereo: FloatArray, frames: Int)
    @JvmStatic private external fun nChord(): Int
    @JvmStatic private external fun nToneProfile(out: FloatArray): Boolean
    @JvmStatic private external fun nDrumBeat(): Int
    @JvmStatic private external fun nLearnNoise()
    @JvmStatic private external fun nLearnedNoise(): Float
    @JvmStatic private external fun nLooper(cmd: Int)
    @JvmStatic private external fun nLooperPoll(out: FloatArray)
}

/** Parameter ids, identical to the enum in chain.h. */
object P {
    const val INPUT_GAIN = 0
    const val GATE_ON = 1; const val GATE_THRESH = 2
    const val DRIVE_ON = 3; const val DRIVE_GAIN = 4; const val DRIVE_TONE = 5; const val DRIVE_LEVEL = 6
    const val AMP_ON = 7; const val AMP_MODEL = 8; const val AMP_GAIN = 9; const val BASS = 10; const val MID = 11
    const val TREBLE = 12; const val PRESENCE = 13; const val AMP_VOL = 14
    const val CAB_ON = 15; const val CAB_TYPE = 16
    const val DELAY_ON = 17; const val DELAY_TIME = 18; const val DELAY_FB = 19; const val DELAY_MIX = 20
    const val REV_ON = 21; const val REV_SIZE = 22; const val REV_DAMP = 23; const val REV_MIX = 24
    const val MASTER = 25
    const val MUTE = 26
    const val CHORUS_ON = 27; const val CHORUS_RATE = 28; const val CHORUS_DEPTH = 29; const val CHORUS_MIX = 30
    const val LOOP_LEVEL = 31
    const val HUM_CUT = 32
    const val DEHISS = 33
    const val DRUMS_ON = 34; const val DRUM_STYLE = 35; const val TEMPO = 36; const val DRUM_LEVEL = 37
    const val WAH_ON = 38; const val WAH_POS = 39; const val WAH_TILT = 40
    const val OCT_ON = 41; const val OCT_SUB = 42; const val OCT_UP = 43; const val OCT_FUZZ = 44
    const val COMP_ON = 45; const val COMP_SUSTAIN = 46; const val COMP_LEVEL = 47
    const val PHASER_ON = 48; const val PHASER_RATE = 49; const val PHASER_DEPTH = 50
    const val TREM_ON = 51; const val TREM_RATE = 52; const val TREM_DEPTH = 53
    const val DUAL_ON = 54; const val AMP_B = 55; const val AMP_B_GAIN = 56; const val DUAL_MODE = 57; const val DUAL_BLEND = 58
    const val COUNT = 59

    val DEFAULTS = floatArrayOf(
        6f,
        1f, -62f,
        0f, 4f, 5f, 6f,
        1f, 1f, 5f, 5f, 5f, 6f, 5f, 6f,
        1f, 2f,
        0f, 380f, 3f, 3f,
        1f, 5f, 4f, 2f,
        -6f,
        0f,
        0f, 3f, 5f, 5f,
        7f,
        1f,
        6f,
        0f, 1f, 100f, 6f,
        0f, 0.5f, 0f,
        0f, 6f, 0f, 5f,
        0f, 5f, 5f,
        0f, 3f, 6f,
        0f, 4f, 5f,
        0f, 0f, 5f, 1f, 5f,
    )

    const val MODEL_NEURAL = 4
    const val CAB_CUSTOM = 3
}
