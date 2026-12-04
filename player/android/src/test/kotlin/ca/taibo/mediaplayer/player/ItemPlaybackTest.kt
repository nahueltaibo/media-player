package ca.taibo.mediaplayer.player

import androidx.media3.common.MediaMetadata
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ItemPlaybackTest {
    private val part = BookPart(MediaId("local:book:1:part:0"), "Part 1", MediaId("local:book:1"), "The Hobbit", "Tolkien", 0)
    private val track = Track(MediaId("local:track:1"), "Song", null, "Artist", null, "Album")

    @Test
    fun aBookPartPlaysAtItsSpeedAsSpeechWithSkipButtons() {
        val playback = ItemPlayback.of(part, 1.5f, skipSilence = true)
        assertEquals(ItemPlayback(1.5f, speech = true, skipSilence = true, skipButtons = true), playback)
        assertFalse(ItemPlayback.of(part, 1.5f, skipSilence = false).skipSilence)
        assertEquals(1f, ItemPlayback.of(part, null, skipSilence = false).speed)
        assertTrue(ItemPlayback.of(Book(MediaId("book:1"), "Book", null), 2f, skipSilence = false).speech)
    }

    @Test
    fun musicAfterABookPlaysAtNormalSpeedWithoutSkipSilence() {
        assertEquals(ItemPlayback.Music, ItemPlayback.of(track, 1.5f, skipSilence = true))
        assertEquals(1f, ItemPlayback.Music.speed)
        assertEquals(ItemPlayback.Music, ItemPlayback.of(null, null, skipSilence = true))
    }

    @Test
    fun aBookPartIsQueuedWithItsSpeedAndBookName() {
        val queueItems = QueueItems({ "/books/${it.id.value}.mp3" }, { null })
        val item = queueItems.items(listOf(part), speed = 1.5f).single()
        assertEquals(1.5f, queueItems.speed(item.mediaId))
        assertEquals(part, queueItems.entry(item.mediaId)?.item)
        assertEquals(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER, item.mediaMetadata.mediaType)
        assertEquals("The Hobbit", item.mediaMetadata.title)
        assertEquals("Tolkien", item.mediaMetadata.artist)
        queueItems.setSpeed(item.mediaId, 2f)
        assertEquals(2f, queueItems.speed(item.mediaId))
        val music = queueItems.items(listOf(track)).single()
        assertNull(queueItems.speed(music.mediaId))
        assertEquals(MediaMetadata.MEDIA_TYPE_MUSIC, music.mediaMetadata.mediaType)
    }
}
