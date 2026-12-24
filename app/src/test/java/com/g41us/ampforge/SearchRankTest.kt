package com.g41us.ampforge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchRankTest {
    private fun r(t: String, a: String, d: String?) = MusicRecording(t + a + d, t, a, d, null)

    @Test fun originalBeforeCoversWhenArtistTyped() {
        val list = listOf(r("What Once Was", "Some Cover Band", "2021"), r("What Once Was", "Her's", "2017"), r("What Once Was (slowed)", "Lofi Kid", "2022"))
        assertEquals("Her's", rankRecordings("what once was hers", list).first().artist)
    }

    @Test fun exactTitleOldestFirstAndDeduped() {
        val list = listOf(r("Halo", "Cover", "2015"), r("Halo (live)", "Beyoncé", "2009"), r("Halo", "Beyoncé", "2008"), r("Halo", "Beyoncé", "2010"))
        val out = rankRecordings("halo", list)
        assertEquals("Beyoncé", out.first().artist)
        assertEquals(2, out.size)
    }

    @Test fun artistNameAloneDoesNotWin() {
        val list = listOf(r("Rain", "KISS", "1997"), r("Kiss It Better", "Rihanna", "2016"), r("KISS Talks", "KISS", "1999"), r("Kiss It Better", "Cover", "2018"), r("Kiss It Better", "Other", "2019"))
        val out = rankRecordings("kiss it better", list)
        assertEquals("Rihanna", out.first().artist)
        assertTrue(out.none { it.title == "Rain" || it.title == "KISS Talks" })
    }

    @Test fun mashupSplits() {
        assertEquals(listOf("kiss it better", "purple rain"), mashupParts("kiss it better x purple rain"))
        assertEquals(listOf("Boxer"), mashupParts("Boxer"))
        assertEquals(listOf("a song", "b song"), mashupParts("a song VS b song"))
    }
}

class PopularityOrderTest {
    @Test fun appleOrderKeptForSameTitle() {
        val list = listOf(MusicRecording("1", "Kiss It Better", "Rihanna", "2016", null), MusicRecording("2", "Kiss It Better", "Lisa Tingle", "1999", null))
        org.junit.Assert.assertEquals("Rihanna", rankRecordings("kiss it better", list, byDate = false).first().artist)
    }
}
