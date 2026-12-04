package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SleepTimerTest {
    private val player = FakePlayer()
    private val logged = mutableListOf<String>()
    private val bookId = MediaId("local:book:1")
    // Three 20 s parts; the second holds two chapters, the first ending mid-part.
    private val chapters = listOf(Chapter("One", 0), Chapter("Two A", 20_000), Chapter("Two B", 30_000), Chapter("Three", 40_000))
    private val queue = (0..2).map { QueueEntry(10L + it, BookPart(MediaId("local:part:$it"), "P$it", bookId, "Book", null, it, 20_000)) }

    private fun at(part: Int, ms: Long, playing: Boolean = true, speed: Float = 1f) =
        PlayerState(queue, part, playing = playing, positionMs = ms, durationMs = 20_000, speed = speed)

    private fun TestScope.timer(stored: List<Chapter> = emptyList()) =
        SleepTimer(player, backgroundScope, { testScheduler.currentTime }, { logged += it }, chaptersOf = { stored }, io = StandardTestDispatcher(testScheduler))

    @Test
    fun aTimedOptionPausesWhenItRunsOut() = runTest {
        val timer = timer()
        player.mutable.value = at(0, 0)
        timer.set(SleepOption.Minutes(5))
        assertEquals(SleepState(SleepOption.Minutes(5), 300_000), timer.state.value)
        advanceTimeBy(299_999)
        assertTrue(player.calls.isEmpty())
        advanceTimeBy(2)
        assertEquals(listOf("pause"), player.calls)
        assertNull(timer.state.value)
        assertEquals("sleep timer paused (5 min) at 0", logged.last())
    }

    @Test
    fun aPausedBookIsntStartedAgain() = runTest {
        val timer = timer()
        player.mutable.value = at(0, 0, playing = false)
        timer.set(SleepOption.Minutes(5))
        advanceTimeBy(300_001)
        assertTrue(player.calls.isEmpty())
        assertNull(timer.state.value)
    }

    @Test
    fun theEndOfAChapterMidPartIsWaitedOutAtTheSpeed() = runTest {
        val timer = timer()
        // 2 s into the second part, chapter Two A ends 8 s of book later: 4 s at 2x.
        player.mutable.value = at(1, 2_000, speed = 2f)
        timer.set(SleepOption.EndOfChapter, chapters)
        runCurrent()
        advanceTimeBy(3_000)
        assertTrue(player.calls.isEmpty())
        player.mutable.value = at(1, 9_900, speed = 2f)
        advanceTimeBy(1_001)
        assertEquals(listOf("pause"), player.calls)
        assertNull(timer.state.value)
    }

    @Test
    fun theEndOfAChapterAtAPartsEndPausesThroughThePlayer() = runTest {
        val timer = timer()
        player.mutable.value = at(1, 12_000)
        timer.set(SleepOption.EndOfChapter, chapters)
        runCurrent()
        assertEquals(listOf("pauseAtEnd true"), player.calls)
        player.mutable.value = at(1, 12_500)
        runCurrent()
        assertEquals(SleepOption.EndOfChapter, timer.state.value?.option)
        // The player paused itself at the part's end, as desktop does by loading the next part paused.
        player.mutable.value = at(2, 0, playing = false)
        runCurrent()
        assertNull(timer.state.value)
        assertEquals(listOf("pauseAtEnd true"), player.calls)
        assertEquals("sleep timer paused (End of chapter) at 40000", logged.last())
    }

    @Test
    fun aSeekIntoAnotherChapterMovesTheTarget() = runTest {
        val timer = timer()
        player.mutable.value = at(1, 12_000)
        timer.set(SleepOption.EndOfChapter, chapters)
        runCurrent()
        // Back to the first chapter, which ends with the first part: disarmed, then armed for that part.
        player.mutable.value = at(0, 5_000)
        runCurrent()
        assertEquals(listOf("pauseAtEnd true", "pauseAtEnd false", "pauseAtEnd true"), player.calls)
    }

    @Test
    fun aBookOffersTheEndOfItsChapterAndMusicTheTimedOptionsOnly() {
        player.mutable.value = at(0, 0)
        assertEquals(SleepOption.timed + SleepOption.EndOfChapter, SleepOption.choicesFor(player.state.value))
        val track = Track(MediaId("local:track:1"), "Song", null, null, null, null)
        player.mutable.value = PlayerState(listOf(QueueEntry(1, track)), 0, playing = true)
        assertEquals(SleepOption.timed, SleepOption.choicesFor(player.state.value))
    }

    @Test
    fun aBookPlayedWithoutItsPartsOffersTheTimedOptionsOnly() {
        val book = Book(bookId, "Book", null, chapters)
        player.mutable.value = PlayerState(listOf(QueueEntry(1, book)), 0, playing = true)
        assertTrue(player.state.value.spoken)
        assertNull(player.state.value.bookParts)
        assertEquals(SleepOption.timed, SleepOption.choicesFor(player.state.value))
    }

    @Test
    fun cancellingStopsTheTimerAndThePauseAtTheEnd() = runTest {
        val timer = timer()
        player.mutable.value = at(1, 12_000)
        assertEquals(SleepOption.timed + SleepOption.EndOfChapter, SleepOption.choicesFor(player.state.value))
        timer.set(SleepOption.EndOfChapter, chapters)
        runCurrent()
        timer.cancel()
        runCurrent()
        assertNull(timer.state.value)
        assertEquals(listOf("pauseAtEnd true", "pauseAtEnd false"), player.calls)
        assertEquals("sleep timer cancelled", logged.last())
        advanceTimeBy(600_000)
        assertEquals(2, player.calls.size)
    }

    @Test
    fun aSeekPastTheChapterAfterSettingItMovesToTheChapterPlaying() = runTest {
        val timer = timer()
        player.mutable.value = at(1, 2_000)
        timer.set(SleepOption.EndOfChapter, chapters)
        runCurrent()
        advanceTimeBy(400)
        // Into Two B, which ends with the part: the player is asked to pause there, not now.
        player.mutable.value = at(1, 11_000)
        advanceTimeBy(600)
        assertEquals(listOf("pauseAtEnd true"), player.calls)
        assertEquals(SleepOption.EndOfChapter, timer.state.value?.option)
    }

    @Test
    fun aFasterSpeedAfterSettingItIsHonoured() = runTest {
        val timer = timer()
        // Two A ends 8 s of book later, 8 s at 1x.
        player.mutable.value = at(1, 2_000)
        timer.set(SleepOption.EndOfChapter, chapters)
        runCurrent()
        advanceTimeBy(500)
        player.mutable.value = at(1, 2_500, speed = 2f)
        advanceTimeBy(3_500)
        assertTrue(player.calls.isEmpty())
        player.mutable.value = at(1, 9_900, speed = 2f)
        advanceTimeBy(600)
        assertEquals(listOf("pause"), player.calls)
        assertTrue(testScheduler.currentTime < 8_000)
    }

    @Test
    fun withoutChaptersYetItTakesTheLibrarysOrOnePerPart() = runTest {
        // The library's chapters: Two A ends mid-part, so no pause at the part's end is asked.
        val stored = timer(chapters)
        player.mutable.value = at(1, 2_000)
        stored.set(SleepOption.EndOfChapter)
        runCurrent()
        assertEquals(SleepOption.EndOfChapter, stored.state.value?.option)
        assertTrue(player.calls.isEmpty())
        stored.cancel()
        // None anywhere: each part is a chapter, ending with it.
        val perPart = timer()
        perPart.set(SleepOption.EndOfChapter)
        runCurrent()
        assertEquals(SleepOption.EndOfChapter, perPart.state.value?.option)
        assertEquals(listOf("pauseAtEnd true"), player.calls)
    }

    @Test
    fun atThreeTimesTheSpeedTickLagIsntTakenForASeek() = runTest {
        val timer = timer()
        // Two A ends 3 s of book later, 1 s at 3x.
        player.mutable.value = at(1, 7_000, speed = 3f)
        timer.set(SleepOption.EndOfChapter, chapters)
        runCurrent()
        // Half a second later a late tick lands 300 ms past the end: played on, not a seek.
        player.mutable.value = at(1, 10_300, speed = 3f)
        advanceTimeBy(501)
        assertEquals(listOf("pause"), player.calls)
    }
}
