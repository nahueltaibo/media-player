package ca.taibo.mediaplayer.playback

import kotlin.test.Test
import kotlin.test.assertEquals

class EpisodeDateTest {
    @Test
    fun thisYearsDatesLeaveTheYearOut() {
        val june3 = 1_748_944_800_000L
        assertEquals("Jun 3", episodeDate(june3, june3 + 30L * 86_400_000))
        assertEquals("Jun 3, 2025", episodeDate(june3, june3 + 365L * 86_400_000))
        assertEquals("Feb 29, 2024", episodeDate(1_709_164_800_000L, june3))
        assertEquals("Dec 31, 1969", episodeDate(-1L, june3))
    }
}
