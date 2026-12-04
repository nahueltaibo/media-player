package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.PlaybackProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BookPlaybackTest {
    private val library = openMediaLibrary(null)
    private var clock = 0L
    private val bookId = MediaId("local:book:1")
    private val chapters = listOf(Chapter("One", 0), Chapter("Two A", 20_000), Chapter("Two B", 30_000), Chapter("Three", 40_000))
    private val book = Book(bookId, "Book", "Author", chapters, 60_000)
    private val parts = (0..2).map { BookPart(MediaId("local:part:$it"), "Part $it", bookId, "Book", "Author", it, 20_000) }
    private val queue = parts.mapIndexed { i, p -> QueueEntry(10L + i, p) }

    init {
        library.upsert(book, 1)
        parts.forEach { library.upsert(it, 1) }
    }

    private fun at(part: Int, ms: Long, playing: Boolean = true, ended: Boolean = false) =
        PlayerState(queue, part, playing = playing, positionMs = ms, durationMs = 20_000, ended = ended)

    @Test
    fun theStateKnowsWhereItIsInTheBook() {
        val state = at(2, 5_000)
        assertEquals(parts, state.bookParts)
        assertEquals(45_000, state.bookPositionMs)
        assertEquals(60_000, state.bookDurationMs)
        assertEquals(ListenTarget(bookId, 45_000, 60_000, PlaybackProfile.Audiobook), state.listenTarget())
        assertNull(PlayerState().bookPositionMs)
    }

    @Test
    fun progressIsTheBooksAndAPartChangeSavesNothing() {
        val progress = ListenProgress(library, { clock }, everyMs = 10_000)
        assertNull(progress.onState(at(0, 15_000)))
        clock += 2_000
        assertNull(progress.onState(at(0, 17_000)))
        // The next part starts: the same book, so no save.
        clock += 1_000
        assertNull(progress.onState(at(1, 0)))
        clock += 9_000
        val saved = progress.onState(at(1, 9_000))
        assertEquals(PlaybackProgress(29_000, 60_000, false, clock), saved)
        assertEquals(29_000, library.progress(bookId)?.positionMs)
        assertNull(library.progress(parts[1].id))
        // Pausing saves too.
        clock += 1_000
        assertEquals(29_500, progress.onState(at(1, 9_500, playing = false))?.positionMs)
    }

    @Test
    fun aPauseAtAPartsStartIsSavedAsTheBooksPlace() {
        val progress = ListenProgress(library, { clock })
        progress.onState(at(0, 15_000))
        clock += 1_000
        progress.onState(at(0, 19_900))
        // The next part starts and the sleep timer pauses it there.
        progress.onState(at(1, 0))
        clock += 500
        assertEquals(20_000, progress.onState(at(1, 0, playing = false))?.positionMs)
    }

    @Test
    fun aPauseBeforeAResumedPartReportsItsPlaceSavesNothing() {
        val progress = ListenProgress(library, { clock })
        // Resuming 5 s into the second part: the player shows the part at 0 first.
        progress.onState(at(1, 0))
        clock += 300
        assertNull(progress.onState(at(1, 0, playing = false)))
        assertNull(library.progress(bookId))
        // Once it reports where it is, pauses save.
        progress.onState(at(1, 5_000))
        clock += 500
        assertEquals(25_500, progress.onState(at(1, 5_500, playing = false))?.positionMs)
    }

    @Test
    fun playingABookAgainAfterItsEndSavesItsPlaceAgain() {
        val progress = ListenProgress(library, { clock })
        progress.onState(at(2, 19_000))
        clock += 1_000
        assertEquals(true, progress.onState(at(2, 20_000, playing = false, ended = true))?.played)
        // Played again from the start, with a new queue of the same parts.
        clock += 5_000
        val again = queue.map { it.copy(key = it.key + 100) }
        progress.onState(PlayerState(again, 0, playing = true, positionMs = 0, durationMs = 20_000))
        clock += 10_000
        val saved = progress.onState(PlayerState(again, 0, playing = true, positionMs = 10_000, durationMs = 20_000))
        assertEquals(PlaybackProgress(10_000, 60_000, false, clock), saved)
        // Play on an ended episode's own queue restarts it too.
        val episode = ca.taibo.mediaplayer.model.PodcastEpisode(MediaId("pod:ep:9"), "E", MediaId("pod:9"), durationMs = 600_000)
        library.upsert(episode, 1)
        fun ep(ms: Long, playing: Boolean = true, ended: Boolean = false) =
            PlayerState(listOf(QueueEntry(7, episode)), 0, playing = playing, positionMs = ms, durationMs = 600_000, ended = ended)
        val progress2 = ListenProgress(library, { clock })
        progress2.onState(ep(599_000))
        clock += 1_000
        assertEquals(true, progress2.onState(ep(600_000, playing = false, ended = true))?.played)
        clock += 1_000
        progress2.onState(ep(0))
        clock += 30_000
        progress2.onState(ep(30_000))
        clock += 1_000
        assertEquals(31_000, progress2.onState(ep(31_000, playing = false))?.positionMs)
        assertEquals(false, library.progress(episode.id)?.played)
    }

    @Test
    fun markingTheBookFinishedWhilePlayingIsntOverwritten() {
        val progress = ListenProgress(library, { clock })
        progress.onState(at(0, 5_000))
        clock += 1_000
        library.setPlayed(bookId, true, clock)
        clock += 10_000
        assertNull(progress.onState(at(0, 15_000)))
        assertNull(progress.onState(at(0, 15_500, playing = false)))
        assertEquals(true, library.progress(bookId)?.played)
    }

    @Test
    fun aPartInAMixedQueueSavesNothing() {
        val song = ca.taibo.mediaplayer.model.Track(MediaId("local:track:1"), "Song", null, null, null, null)
        val state = PlayerState(queue + QueueEntry(99, song), 1, playing = true, positionMs = 5_000, durationMs = 20_000)
        assertNull(state.bookPositionMs)
        assertNull(state.listenTarget())
        val history = PlayHistory(library) { clock }
        assertEquals(false, history.onState(state.copy(positionMs = 20_000)))
    }

    @Test
    fun aFinishedBookCountsOnePlay() {
        val history = PlayHistory(library) { clock }
        var plays = 0
        for (part in 0..2) {
            var ms = 0L
            while (ms <= 20_000) {
                if (history.onState(at(part, ms))) plays++
                ms += 500
            }
        }
        assertEquals(1, plays)
        assertEquals(listOf(bookId), library.recentlyPlayed().map { it.id })
    }

    @Test
    fun aBookIsPlayedOnlyInItsLastThirtySeconds() {
        val progress = ListenProgress(library, { clock })
        progress.onState(at(1, 0))
        clock += 1_000
        // The last 30 s of this 60 s book start at 30 s, across the parts.
        assertEquals(false, progress.onState(at(1, 9_000, playing = false))?.played)
        progress.onState(at(1, 9_000))
        clock += 1_000
        assertEquals(true, progress.onState(at(1, 10_000, playing = false))?.played)
    }

    @Test
    fun aBookHasItsOwnSpeed() {
        val settings = ListenSettings(library)
        settings.setSpeed(bookId, 1.5f)
        assertEquals(1.5f, settings.speedFor(parts[2]))
        assertEquals(1.5f, settings.speedFor(book))
        assertEquals(1f, settings.speedFor(book.copy(id = MediaId("local:book:2"))))
    }

    @Test
    fun controlsMoveByChapterAcrossParts() {
        val player = FakePlayer()
        val controls = BookControls(player, chapters)
        player.mutable.value = at(0, 5_000)
        controls.nextChapter()
        assertEquals("seekToEntry 11 0", player.calls.last())
        controls.nextChapter()
        assertEquals("seekTo 10000", player.calls.last())
        // Just past a chapter's start, previous goes to the one before.
        player.mutable.value = at(1, 11_000)
        controls.previousChapter()
        assertEquals("seekTo 0", player.calls.last())
        player.mutable.value = at(1, 1_000)
        controls.previousChapter()
        assertEquals("seekToEntry 10 0", player.calls.last())
        controls.seek(45_000)
        assertEquals("seekToEntry 12 5000", player.calls.last())
        player.mutable.value = at(2, 5_000, playing = false)
        controls.playChapter(1)
        assertEquals(listOf("seekToEntry 11 0", "play"), player.calls.takeLast(2))
        assertTrue(player.state.value.playing)
    }
}
