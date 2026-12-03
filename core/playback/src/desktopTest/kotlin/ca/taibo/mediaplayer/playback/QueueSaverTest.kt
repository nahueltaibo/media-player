package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class QueueSaverTest {
    private var clock = 0L
    private val saver = QueueSaver(openMediaLibrary(null), now = { clock })
    private fun entry(n: Long) = QueueEntry(n, Track(MediaId("local:track:$n"), "T$n", null, null, null, null))
    private val queue = listOf(entry(1), entry(2))

    @Test
    fun queueChangesRewriteTheItems() {
        assertIs<QueueSaver.Write.Queue>(saver.decide(PlayerState(queue, 0, playing = true)))
        clock += 1_000
        assertNull(saver.decide(PlayerState(queue, 0, playing = true, positionMs = 1_000)))
        assertIs<QueueSaver.Write.Queue>(saver.decide(PlayerState(queue + entry(3), 0, playing = true)))
    }

    @Test
    fun positionIsSavedEveryFiveSecondsAndOnPause() {
        saver.decide(PlayerState(queue, 0, playing = true))
        clock += 5_000
        val write = assertIs<QueueSaver.Write.Position>(saver.decide(PlayerState(queue, 1, playing = true, positionMs = 5_000)))
        assertEquals(1, write.position.index)
        clock += 100
        assertIs<QueueSaver.Write.Position>(saver.decide(PlayerState(queue, 1, playing = false, positionMs = 5_100)))
    }

    @Test
    fun anEmptyQueueSavesNothingUntilOneWasSaved() {
        assertNull(saver.decide(PlayerState()))
        saver.decide(PlayerState(queue, 0))
        val cleared = assertIs<QueueSaver.Write.Queue>(saver.decide(PlayerState()))
        assertEquals(emptyList(), cleared.items)
    }

    private val episode = QueueEntry(9, PodcastEpisode(MediaId("pod:ep:1"), "Episode", MediaId("pod:1")))

    @Test
    fun aSpokenItemClearsTheSavedMusicOnce() {
        saver.decide(PlayerState(queue, 0, playing = true))
        val cleared = assertIs<QueueSaver.Write.Queue>(saver.decide(PlayerState(listOf(episode), 0, playing = true)))
        assertEquals(emptyList(), cleared.items)
        clock += 60_000
        assertNull(saver.decide(PlayerState(listOf(episode), 0, playing = false, positionMs = 60_000)))
        // Music afterwards is saved again.
        assertIs<QueueSaver.Write.Queue>(saver.decide(PlayerState(queue, 0, playing = true)))
    }

    @Test
    fun aSpokenItemAtStartUpClearsAQueueFromTheLastRun() {
        val cleared = assertIs<QueueSaver.Write.Queue>(saver.decide(PlayerState(listOf(episode), 0)))
        assertEquals(emptyList(), cleared.items)
    }
}
