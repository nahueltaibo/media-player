package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WatchNextTest {
    private val show = MediaId("local:show:1")
    private fun ep(season: Int, n: Int) = Episode(MediaId("local:ep:$season:$n"), "E$n", show, season, n, durationMs = 3_000_000)

    private val e1 = ep(1, 1)
    private val e2 = ep(1, 2)
    private val e3 = ep(1, 3)
    private val s2e1 = ep(2, 1)
    private val all = listOf(s2e1, e3, e1, e2)

    private fun watched(at: Long) = PlaybackProgress(0, 3_000_000, played = true, updatedAtMs = at)
    private fun midway(at: Long, ms: Long = 600_000) = PlaybackProgress(ms, 3_000_000, played = false, updatedAtMs = at)

    @Test
    fun theButtonFollowsWhatWasWatched() {
        assertEquals("Play S1:E1", nextToWatch(all, emptyMap())?.label)
        assertEquals("Resume S1:E1", nextToWatch(all, mapOf(e1.id to midway(1)))?.label)
        assertEquals(600_000L, nextToWatch(all, mapOf(e1.id to midway(1)))?.startMs)
        assertEquals("Play S1:E2", nextToWatch(all, mapOf(e1.id to watched(1)))?.label)
        assertEquals("Play S2:E1", nextToWatch(all, mapOf(e1.id to watched(1), e3.id to watched(2)))?.label)
        assertEquals("Play S1:E2", nextToWatch(all, all.filter { it != e2 }.associate { it.id to watched(1) })?.label)
        assertEquals("Play S1:E1", nextToWatch(all, all.associate { it.id to watched(1) })?.label)
        assertNull(nextToWatch(emptyList(), emptyMap()))
    }

    @Test
    fun theNextEpisodeCrossesSeasons() {
        assertEquals(e2, episodeAfter(all, e1))
        assertEquals(s2e1, episodeAfter(all, e3))
        assertNull(episodeAfter(all, s2e1))
    }

    @Test
    fun gapsAreNamed() {
        assertEquals(listOf("E3"), missingEpisodes(listOf(1, 2, 4)))
        assertEquals(listOf("E1", "E5–E7"), missingEpisodes(listOf(2, 3, 4, 8)))
        assertEquals(emptyList(), missingEpisodes(listOf(1, 2, 3)))
    }

    @Test
    fun timeLeftRoundsUp() {
        assertEquals("12 min left", timeLeft(0, 11 * 60_000 + 1))
        assertEquals("1 h 5 min left", timeLeft(0, 65 * 60_000))
        assertNull(timeLeft(0, null))
    }
}
