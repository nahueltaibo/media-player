package ca.taibo.mediaplayer.ui.app

import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.engine.EpisodeDetail
import ca.taibo.mediaplayer.engine.SeasonDetail
import ca.taibo.mediaplayer.engine.SeasonSummary
import ca.taibo.mediaplayer.engine.ShowDetail
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShowStateTest {
    private val show = MediaId("local:show:1")

    private fun ep(season: Int, n: Int) = Episode(MediaId("local:ep:$season:$n"), "E$n", show, season, n, durationMs = 3_000_000)

    private fun watched(at: Long = 1) = PlaybackProgress(0, 3_000_000, played = true, updatedAtMs = at)

    private fun summary(n: Int, episodes: Int) = SeasonSummary(n, "Season $n", episodes, null, null, null)

    private fun detail(vararg seasons: SeasonSummary) =
        ShowDetail(7, "Show", null, 2020, null, null, null, emptyList(), emptyList(), null, seasons.toList())

    private fun season(n: Int, episodes: Int) = SeasonDetail(
        70L + n, n, "Season $n", null, null,
        (1..episodes).map { EpisodeDetail(it.toLong(), n, it, "T$it", null, null, null, 40, emptyList()) },
    )

    @Test
    fun opensOnTheSeasonPlayWouldStart() {
        val episodes = listOf(ep(1, 1), ep(2, 1))
        val view = ShowView(listOf(1, 2), episodes, mapOf(episodes[0].id to watched()), null, picked = null)
        assertEquals(2, view.season)
        assertEquals(listOf(episodes[1]), view.inSeason)
    }

    @Test
    fun thePickedSeasonWins() {
        val episodes = listOf(ep(1, 1), ep(2, 1))
        assertEquals(1, ShowView(listOf(1, 2), episodes, mapOf(episodes[0].id to watched()), null, picked = 1).season)
    }

    @Test
    fun aShowOnlyTmdbHasOpensOnItsFirstRegularSeason() {
        val view = ShowView(emptyList(), emptyList(), emptyMap(), detail(summary(0, 2), summary(1, 8)), picked = null)
        assertNull(view.next)
        assertEquals(1, view.season)
        assertEquals(8, view.listed?.episodeCount)
        assertEquals("1 season · 8 episodes", view.counts)
    }

    @Test
    fun countsSayHowManyAreOnTheDevice() {
        val view = ShowView(listOf(1), listOf(ep(1, 1), ep(1, 2)), emptyMap(), detail(summary(1, 8), summary(2, 8)), picked = null)
        assertEquals("2 seasons · 16 episodes · 2 on this device", view.counts)
    }

    @Test
    fun withoutTmdbTheLibraryIsCounted() {
        assertEquals("1 season · 1 episode", ShowView(listOf(1), listOf(ep(1, 1)), emptyMap(), null, picked = null).counts)
    }

    @Test
    fun gapsShowUntilTmdbFillsThem() {
        val view = ShowView(listOf(1), listOf(ep(1, 1), ep(1, 3)), emptyMap(), detail(summary(1, 4)), picked = null)
        assertEquals(listOf("E2"), view.gaps(null))
        assertEquals(4, view.episodeCount(null))
        val loaded = season(1, 4)
        assertEquals(emptyList(), view.gaps(loaded))
        assertEquals(4, view.episodeCount(loaded))
        assertEquals(listOf(1, 2, 3, 4), view.rows(loaded).map { it.number })
    }

    @Test
    fun aSeasonIsWatchedWhenEveryFileIs() {
        val episodes = listOf(ep(1, 1), ep(1, 2))
        val one = mapOf(episodes[0].id to watched())
        assertFalse(ShowView(listOf(1), episodes, one, null, picked = 1).allWatched)
        assertTrue(ShowView(listOf(1), episodes, one + (episodes[1].id to watched()), null, picked = 1).allWatched)
        assertFalse(ShowView(listOf(1, 2), episodes, one, null, picked = 2).allWatched)
    }

    @Test
    fun aLoadedSeasonIsNotFetchedAgain() = runTest {
        var calls = 0
        val loads = SeasonLoads { _, n -> season(n, 3).also { calls++ } }
        assertIs<Load.Loading>(loads[1])
        loads.load(7, 1)
        loads.load(7, 1)
        assertEquals(1, calls)
        assertEquals(3, assertIs<Load.Done<SeasonDetail>>(loads[1]).value.episodes.size)
    }

    @Test
    fun aFailedSeasonSaysWhyAndLoadsAgain() = runTest {
        var fail = true
        val loads = SeasonLoads { _, n -> if (fail) throw IllegalStateException("offline") else season(n, 1) }
        loads.load(7, 1)
        assertEquals("offline", assertIs<Load.Failed>(loads[1]).message)
        fail = false
        loads.load(7, 1)
        assertIs<Load.Done<SeasonDetail>>(loads[1])
    }
}
