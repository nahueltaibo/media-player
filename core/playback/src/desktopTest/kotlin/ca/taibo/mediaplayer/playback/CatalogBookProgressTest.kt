package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.ProgressStore
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.PlaybackProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A book found in a torrent: its parts start with estimated lengths, which the player corrects as they play. */
class CatalogBookProgressTest {
    private val library = openMediaLibrary(null)
    private var clock = 0L
    private val bookId = MediaId("ol:work:OL1W")
    private val parts = (0..2).map { BookPart(MediaId("ol:part:OL1W:$it"), "Part $it", bookId, "Book", "Author", it, 60_000) }
    private val player = FakePlayer()
    private val progress = ListenProgress(library, { clock })

    init {
        library.upsert(Book(bookId, "Book", "Author", parts.mapIndexed { i, p -> Chapter(p.title, i * 60_000L) }, 180_000), 1)
        parts.forEach { library.upsert(it, 1) }
        player.mutable.value = PlayerState(parts.mapIndexed { i, p -> QueueEntry(10L + i, p) }, 0, playing = true)
    }

    // What ListenProgress.follow does with each state the player reports.
    private fun report(index: Int, positionMs: Long, durationMs: Long?, playing: Boolean = true, ended: Boolean = false) {
        clock += 500
        val state = player.state.value.copy(index = index, positionMs = positionMs, durationMs = durationMs, playing = playing, ended = ended)
        player.mutable.value = state
        progress.onState(state)
        progress.measure(state)?.let { (id, ms) -> player.updatePartDuration(id, ms) }
    }

    private fun stored(n: Int) = library.item(parts[n].id) as BookPart

    @Test
    fun resumeLandsInTheRightPartAfterRealLengthsReplaceEstimates() {
        report(0, 0, null)
        report(0, 1_000, 75_000)
        assertEquals(75_000L, stored(0).durationMs)
        assertEquals(75_000L, player.state.value.bookParts!![0].durationMs, "the queue counts the real length")
        assertEquals(listOf(0L, 75_000L, 135_000L), (library.item(bookId) as Book).chapters.map { it.startMs })

        report(1, 0, null)
        report(1, 1_000, 50_000)
        report(1, 30_000, 50_000)
        report(1, 30_000, 50_000, playing = false)
        assertEquals(105_000L, library.progress(bookId)?.positionMs)

        // The app is killed and the book plays again from what the library holds.
        val timeline = BookTimeline((0..2).map { stored(it).durationMs ?: 0 }, emptyList())
        val start = ListenProgress.startAt(library.progress(bookId), PlaybackProfile.Audiobook)
        assertEquals(PartPosition(1, 27_000), timeline.locate(start))
    }

    @Test
    fun aCatalogBookIsPlayedOnlyAtTheEndOfItsLastPart() {
        // 95% of the estimated total, but in the middle part, whose real length isn't known yet.
        report(1, 1_000, null)
        report(1, 111_000, null)
        report(1, 111_000, null, playing = false)
        assertFalse(library.progress(bookId)!!.played)

        report(2, 1_000, 61_000)
        report(2, 59_000, 61_000)
        report(2, 59_000, 61_000, playing = false)
        assertTrue(library.progress(bookId)!!.played, "within the last part's own end")
    }

    @Test
    fun theQueueTakesALengthTheLibraryAlreadyHolds() {
        // Read from the cached file before the part played.
        assertTrue(library.setPartDuration(parts[0].id, 75_000))
        report(0, 0, null)
        report(0, 1_000, 75_000)
        assertEquals(75_000L, player.state.value.bookParts!![0].durationMs)
        assertEquals(1, player.calls.count { it.startsWith("updatePartDuration") })
        report(0, 2_000, 75_000)
        assertEquals(1, player.calls.count { it.startsWith("updatePartDuration") }, "nothing more once the queue agrees")
    }

    @Test
    fun aPlayerThatDoesntApplyTheLengthCausesOneWriteOnly() {
        var writes = 0
        val counting = object : ProgressStore by library {
            override fun setPartDuration(id: MediaId, durationMs: Long): Boolean {
                writes++
                return library.setPartDuration(id, durationMs)
            }
        }
        val measuring = ListenProgress(counting, { clock })
        // The queue keeps its estimate, as a player applying the length late or never would.
        repeat(5) { tick ->
            val state = player.state.value.copy(index = 0, positionMs = 1_000L + tick * 500, durationMs = 75_000)
            assertEquals(parts[0].id to 75_000L, measuring.measure(state))
        }
        assertEquals(1, writes)
        assertEquals(75_000L, stored(0).durationMs)
    }

    @Test
    fun aLengthWithinASecondOfTheEstimateIsLeftAlone() {
        report(0, 0, null)
        report(0, 1_000, 60_400)
        assertEquals(60_000L, stored(0).durationMs)
        assertNull(player.calls.firstOrNull { it.startsWith("updatePartDuration") })
    }
}
