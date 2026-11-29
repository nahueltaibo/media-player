package ca.taibo.mediaplayer.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackProfileTest {
    private val show = MediaId("tmdb:tv:1399")

    @Test
    fun theCatalogEntryPicksTheProfile() {
        val book = Book(MediaId("ol:OL1M"), "Dune", author = "Frank Herbert")
        val episode = Episode(MediaId("tmdb:ep:1"), "Pilot", show, seasonNumber = 1, episodeNumber = 1)
        assertEquals(MediaKind.Audiobook, book.profile.kind)
        assertEquals(MediaKind.Video, episode.profile.kind)
        assertTrue(book.profile.speedOnPlayer)
        assertFalse(episode.profile.shuffleAndRepeat)
    }

    @Test
    fun episodesCountDownButMoviesStop() {
        val movie = Movie(MediaId("tmdb:movie:603"), "The Matrix")
        val episode = Episode(MediaId("tmdb:ep:1"), "Pilot", show, seasonNumber = 1, episodeNumber = 1)
        assertEquals(NextItem.Stop, movie.profile.nextAfter(movie))
        assertEquals(NextItem.Countdown, episode.profile.nextAfter(episode))
    }

    @Test
    fun musicCountsAsPlayedAtHalfOrFourMinutes() {
        val music = PlaybackProfile.Music
        assertFalse(music.isPlayed(positionMs = 100_000, durationMs = 300_000))
        assertTrue(music.isPlayed(positionMs = 150_000, durationMs = 300_000))
        assertTrue(music.isPlayed(positionMs = 240_000, durationMs = 1_200_000))
        assertTrue(music.isPlayed(positionMs = 240_000, durationMs = null))
    }

    @Test
    fun spokenWordNeedsNinetyFivePercent() {
        val podcast = PlaybackProfile.Podcast
        assertFalse(podcast.isPlayed(positionMs = 3_400_000, durationMs = 3_600_000))
        assertTrue(podcast.isPlayed(positionMs = 3_420_000, durationMs = 3_600_000))
        assertFalse(podcast.isPlayed(positionMs = 3_420_000, durationMs = null))
    }

    @Test
    fun blankIdsAreRefused() {
        assertFailsWith<IllegalArgumentException> { MediaId(" ") }
    }
}
