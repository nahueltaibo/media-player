package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull

class QueueSnapshotTest {
    private fun entry(n: Long) = QueueEntry(n, Track(MediaId("local:track:$n"), "T$n", null, null, null, null))

    @Test
    fun anEmptyQueueHasNothingToHandOver() {
        assertNull(PlayerState().snapshot())
    }

    @Test
    fun keepsThePlayingOrderPositionAndModes() {
        val shuffled = listOf(entry(3), entry(1), entry(2))
        val state = PlayerState(shuffled, 1, playing = true, positionMs = 42_000, shuffle = true, repeat = RepeatMode.All)
        val snapshot = state.snapshot()!!
        assertEquals(listOf("T3", "T1", "T2"), snapshot.tracks.map { it.title })
        assertEquals(1, snapshot.index)
        assertEquals(42_000, snapshot.positionMs)
        assertEquals(true, snapshot.shuffle)
        assertEquals(RepeatMode.All, snapshot.repeat)
        assertEquals(true, snapshot.playing)
    }

    @Test
    fun aSpokenQueueHasNothingToHandOver() {
        val episode = QueueEntry(9, PodcastEpisode(MediaId("pod:ep:1"), "Episode", MediaId("pod:1")))
        val state = PlayerState(listOf(episode), 0, playing = true, positionMs = 1_000)
        assertTrue(state.spoken)
        assertNull(state.snapshot())
        assertFalse(PlayerState(listOf(entry(1)), 0).spoken)
    }
}
