package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Playable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpNextTest {
    private val show = MediaId("local:show:1")
    private val e1 = Episode(MediaId("local:ep:1"), "One", show, 1, 1)
    private val e2 = Episode(MediaId("local:ep:2"), "Two", show, 1, 2)
    private val movie = Movie(MediaId("local:movie:1"), "Sintel")

    private fun at(positionMs: Long, playing: Boolean = true, ended: Boolean = false, item: Playable = e1) =
        VideoState(item, playing = playing, positionMs = positionMs, durationMs = 100_000, ended = ended)

    private var clock = 1_000_000L

    // Plays [countdown] for [ms] from [fromMs] in 250 ms ticks, as the screen polls; the last answer.
    private fun run(countdown: UpNextCountdown, fromMs: Long, ms: Long, autoplay: Boolean = true, playing: Boolean = true): UpNext {
        var answer: UpNext = UpNext.Hidden
        var t = 0L
        while (t <= ms) {
            val position = (fromMs + t).coerceAtMost(100_000)
            answer = countdown.update(e1, hasNext = true, autoplay, at(position, playing, ended = position >= 100_000), clock + t)
            t += 250
        }
        clock += ms
        return answer
    }

    @Test
    fun theCardShowsInTheLast30sAndTheNextPlaysAfter10() {
        val countdown = UpNextCountdown()
        assertEquals(UpNext.Hidden, countdown.update(e1, true, true, at(69_000), clock))
        assertEquals(UpNext.Counting(10), countdown.update(e1, true, true, at(70_000), clock))
        assertEquals(UpNext.Counting(5), run(countdown, 70_000, 5_000))
        assertEquals(UpNext.Counting(1), run(countdown, 75_000, 4_750))
        assertEquals(UpNext.Due, run(countdown, 79_750, 250))
    }

    @Test
    fun aPauseHoldsTheCountdownButTheEndDoesnt() {
        val countdown = UpNextCountdown()
        assertEquals(UpNext.Counting(7), run(countdown, 80_000, 3_000))
        assertEquals(UpNext.Counting(7), run(countdown, 83_000, 5_000, playing = false))
        // Ended, the player no longer plays, yet the countdown runs out.
        assertEquals(UpNext.Due, run(countdown, 100_000, 7_000, playing = false))
    }

    @Test
    fun cancelLeavesTheButtonAndNothingPlays() {
        val countdown = UpNextCountdown()
        run(countdown, 80_000, 3_000)
        countdown.cancel()
        assertEquals(UpNext.Button, run(countdown, 83_000, 30_000))
        // Seeking back before the last 30 s and coming back counts down again.
        assertEquals(UpNext.Hidden, countdown.update(e1, true, true, at(10_000), clock))
        assertEquals(UpNext.Counting(10), countdown.update(e1, true, true, at(75_000), clock))
    }

    @Test
    fun withAutoplayOffTheButtonShowsInstead() {
        assertEquals(UpNext.Button, run(UpNextCountdown(), 75_000, 20_000, autoplay = false))
    }

    @Test
    fun moviesAndShowsLastEpisodesShowNothing() {
        val countdown = UpNextCountdown()
        assertEquals(UpNext.Hidden, countdown.update(movie, true, true, at(95_000, item = movie), clock))
        assertEquals(UpNext.Hidden, countdown.update(movie, true, true, at(100_000, ended = true, item = movie), clock))
        assertEquals(UpNext.Hidden, countdown.update(e1, false, true, at(95_000), clock))
        // The player still on the episode before shows nothing for this one.
        assertEquals(UpNext.Hidden, countdown.update(e2, true, true, at(95_000), clock))
    }

    @Test
    fun thePrefetchFiresOnceAt80Percent() {
        val trigger = PrefetchTrigger()
        assertFalse(trigger.passed(e1, 0, null))
        assertFalse(trigger.passed(e1, 79_999, 100_000))
        assertTrue(trigger.passed(e1, 80_000, 100_000))
        assertFalse(trigger.passed(e1, 90_000, 100_000))
        // Seeking back and passing again doesn't fire twice.
        assertFalse(trigger.passed(e1, 10_000, 100_000))
        assertFalse(trigger.passed(e1, 85_000, 100_000))
        // The next item fires on its own.
        assertTrue(trigger.passed(e2, 95_000, 100_000))
    }
}
