package com.g41us.ampforge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Profiles measured from real 30 s song previews with the app's own analyser (chords.h). */
class ToneProfileTest {
    private val puppets = floatArrayOf(41.020f, 29.457f, 23.387f, 31.759f, 25.197f, 0.370f)
    private val nirvana = floatArrayOf(48.593f, 44.039f, 45.761f, 44.540f, 38.523f, 0.338f)
    private val kiss = floatArrayOf(42.296f, 41.644f, 42.000f, 38.160f, 31.894f, 0.176f)
    private val redbone = floatArrayOf(36.085f, 32.842f, 31.158f, 21.351f, 10.921f, 0.029f)
    private fun base(model: Float) = P.DEFAULTS.copyOf().also { it[P.AMP_MODEL] = model; it[P.AMP_GAIN] = 4f }

    @Test fun heavySongsGetHighGainAndScoopedMids() {
        val v = toneFromProfile(base(1f), puppets)
        assertEquals(3f, v[P.AMP_MODEL])
        assertTrue(v[P.AMP_GAIN] >= 7f)
        assertTrue("mids scooped", v[P.MID] <= 3f)
        assertEquals(3f, toneFromProfile(base(1f), nirvana)[P.AMP_MODEL])
    }

    @Test fun lighterSongsKeepTheGenreAmp() {
        assertEquals(2f, toneFromProfile(base(2f), kiss)[P.AMP_MODEL])
        val r = toneFromProfile(base(0f), redbone)
        assertEquals(0f, r[P.AMP_MODEL])
        assertTrue("dark recording, low treble", r[P.TREBLE] < 5f)
        for (k in listOf(P.BASS, P.MID, P.TREBLE, P.PRESENCE)) assertTrue(r[k] in 2f..8.5f)
    }
}
