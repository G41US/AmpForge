package com.g41us.ampforge

import org.junit.Assert.assertEquals
import org.junit.Test

class SearchRankTest {
    private fun r(t: String, a: String, d: String?) = MusicRecording(t + a, t, a, d, null)

    @Test fun originalBeforeCoversWhenArtistTyped() {
        val list = listOf(r("What Once Was", "Some Cover Band", "2021"), r("What Once Was", "Her's", "2017"), r("What Once Was (slowed)", "Lofi Kid", "2022"))
        assertEquals("Her's", rankRecordings("what once was hers", list).first().artist)
    }

    @Test fun exactTitleOldestFirstAndDeduped() {
        val list = listOf(r("Halo", "Cover", "2015"), r("Halo (live)", "Beyoncé", "2009"), r("Halo", "Beyoncé", "2008"), r("Halo", "Beyoncé", "2010"))
        val out = rankRecordings("halo", list)
        assertEquals("Beyoncé", out.first().artist)
        assertEquals(3, out.size)
    }
}
