package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayHistoryTest {
    private val library = openMediaLibrary(null)
    private val history = PlayHistory(library) { 1 }
    private val song = Track(MediaId("local:track:1"), "Song", null, null, null, null, durationMs = 200_000)
    private val entry = QueueEntry(1, song)

    private fun at(ms: Long, e: QueueEntry = entry) = PlayerState(listOf(e), 0, playing = true, positionMs = ms, durationMs = 200_000)

    @Test
    fun countsOnceAtHalfway() {
        library.upsert(song, 1)
        library.addSource(song.id, StoredSource(MediaSource.UserFile("/music/song.mp3"), 1, pinned = false, addedAtMs = 1))
        assertFalse(history.onState(at(50_000)))
        assertTrue(history.onState(at(100_000)))
        assertFalse(history.onState(at(150_000)))
        assertEquals(listOf(song.id), library.recentlyPlayed().map { it.id })
    }

    @Test
    fun aRestartCountsAgain() {
        assertTrue(history.onState(at(120_000)))
        assertFalse(history.onState(at(500)))
        assertTrue(history.onState(at(110_000)))
    }

    @Test
    fun theSameTrackQueuedTwiceCountsTwice() {
        assertTrue(history.onState(at(120_000)))
        assertTrue(history.onState(at(120_000, QueueEntry(2, song))))
    }

    @Test
    fun aBookCountsInItsLastThirtySeconds() {
        val book = Book(MediaId("local:book:1"), "Book", "Author", durationMs = 1_000_000)
        val e = QueueEntry(5, book)
        fun at(ms: Long) = PlayerState(listOf(e), 0, playing = true, positionMs = ms, durationMs = 1_000_000)
        assertFalse(history.onState(at(500_000)))
        assertFalse(history.onState(at(960_000)))
        assertTrue(history.onState(at(975_000)))
        assertFalse(history.onState(at(990_000)))
    }
}
