package ca.taibo.mediaplayer.player

import androidx.media3.common.MediaMetadata
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ItemPlaybackTest {
    private val episode = PodcastEpisode(MediaId("pod:ep:1"), "Episode 1", MediaId("pod:1"), podcastTitle = "Radiolab")
    private val track = Track(MediaId("local:track:1"), "Song", null, "Artist", null, "Album")

    @Test
    fun anEpisodePlaysAtItsSpeedAsSpeechWithSkipButtons() {
        val playback = ItemPlayback.of(episode, 1.5f, skipSilence = true)
        assertEquals(ItemPlayback(1.5f, speech = true, skipSilence = true, skipButtons = true), playback)
        assertFalse(ItemPlayback.of(episode, 1.5f, skipSilence = false).skipSilence)
        assertEquals(1f, ItemPlayback.of(episode, null, skipSilence = false).speed)
        assertTrue(ItemPlayback.of(Book(MediaId("book:1"), "Book", null), 2f, skipSilence = false).speech)
    }

    @Test
    fun musicAfterAnEpisodePlaysAtNormalSpeedWithoutSkipSilence() {
        assertEquals(ItemPlayback.Music, ItemPlayback.of(track, 1.5f, skipSilence = true))
        assertEquals(1f, ItemPlayback.Music.speed)
        assertEquals(ItemPlayback.Music, ItemPlayback.of(null, null, skipSilence = true))
    }

    @Test
    fun anEpisodeIsQueuedWithItsSpeedAndPodcastName() {
        val queueItems = QueueItems({ "https://host/${it.id.value}.mp3" }, { null })
        val item = queueItems.items(listOf(episode), speed = 1.5f).single()
        assertEquals(1.5f, queueItems.speed(item.mediaId))
        assertEquals(episode, queueItems.entry(item.mediaId)?.item)
        assertEquals(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE, item.mediaMetadata.mediaType)
        assertEquals("Radiolab", item.mediaMetadata.artist)
        queueItems.setSpeed(item.mediaId, 2f)
        assertEquals(2f, queueItems.speed(item.mediaId))
        val music = queueItems.items(listOf(track)).single()
        assertNull(queueItems.speed(music.mediaId))
        assertEquals(MediaMetadata.MEDIA_TYPE_MUSIC, music.mediaMetadata.mediaType)
    }
}
