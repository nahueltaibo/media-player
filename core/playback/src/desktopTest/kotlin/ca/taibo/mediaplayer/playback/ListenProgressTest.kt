package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.PlaybackProfile
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ListenProgressTest {
    private val library = openMediaLibrary(null)
    private var clock = 0L
    private val progress = ListenProgress(library, { clock })
    private val history = PlayHistory(library) { clock }
    private val episode = PodcastEpisode(MediaId("pod:ep:1"), "Episode", MediaId("pod:1"), durationMs = 600_000)
    private val entry = QueueEntry(1, episode)
    private var plays = 0

    init {
        library.upsert(episode, 1)
    }

    private fun at(ms: Long, playing: Boolean = true, ended: Boolean = false) =
        PlayerState(listOf(entry), 0, playing = playing, positionMs = ms, durationMs = 600_000, ended = ended)

    // Plays from [fromMs] to [toMs] in half-second ticks, as the player reports, with the clock following.
    private fun play(fromMs: Long, toMs: Long): List<PlaybackProgress> {
        val saved = mutableListOf<PlaybackProgress>()
        var position = fromMs
        while (position <= toMs) {
            val state = at(position)
            progress.onState(state)?.let(saved::add)
            if (history.onState(state)) plays++
            position += 500
            clock += 500
        }
        return saved
    }

    @Test
    fun savesEveryTenSecondsWhilePlaying() {
        progress.onState(at(0))
        val saved = play(0, 35_000)
        assertEquals(listOf(10_000L, 20_000L, 30_000L), saved.map { it.positionMs })
    }

    @Test
    fun savesOnPauseAndWhenAnotherItemStarts() {
        progress.onState(at(0))
        play(0, 4_000)
        assertEquals(4_200L, progress.onState(at(4_200, playing = false))?.positionMs)
        progress.onState(at(4_200))
        play(4_200, 7_200)
        val other = PodcastEpisode(MediaId("pod:ep:2"), "Next", MediaId("pod:1"))
        assertNull(progress.onState(PlayerState(listOf(QueueEntry(2, other)), 0, playing = true)))
        assertEquals(7_200L, library.progress(episode.id)?.positionMs)
    }

    @Test
    fun theEndSavesItAsPlayedFromTheStart() {
        progress.onState(at(590_000))
        val saved = progress.onState(at(600_000, playing = false, ended = true))
        assertEquals(PlaybackProgress(0, 600_000, true, clock), saved)
        assertEquals(0, ListenProgress.startAt(saved, PlaybackProfile.Podcast))
    }

    @Test
    fun resumeRewindsThreeSecondsAndStaysWithinThirteenOfTheStop() {
        progress.onState(at(0))
        play(0, 47_500)
        // The app is killed here: the last save was at 40 s.
        val resumed = ListenProgress.startAt(library.progress(episode.id), PlaybackProfile.Podcast)
        assertEquals(37_000, resumed)
        assertTrue(47_500 - resumed <= 13_000)
        assertEquals(0, ListenProgress.startAt(PlaybackProgress(2_000, null, false, 0), PlaybackProfile.Podcast))
    }

    @Test
    fun itRecordsNoPlaysOfItsOwn() {
        progress.onState(at(0))
        play(0, 600_000)
        progress.onState(at(600_000, playing = false, ended = true))
        assertEquals(listOf(episode.id), library.recentlyPlayed().map { it.id })
        assertEquals(1, plays)
    }

    @Test
    fun aReplayAfterTheEndCountsASecondPlay() {
        play(0, 600_000)
        history.onState(at(600_000, playing = false, ended = true))
        // Played again from the start, as the episode row does once it is played.
        play(0, 600_000)
        assertEquals(2, plays)
    }

    @Test
    fun musicIsntFollowed() {
        val track = QueueEntry(3, Track(MediaId("local:track:1"), "Song", null, null, null, null, durationMs = 200_000))
        progress.onState(PlayerState(listOf(track), 0, playing = true))
        clock += 20_000
        assertNull(progress.onState(PlayerState(listOf(track), 0, playing = false, positionMs = 20_000)))
        assertNull(library.progress(track.item.id))
    }
}
