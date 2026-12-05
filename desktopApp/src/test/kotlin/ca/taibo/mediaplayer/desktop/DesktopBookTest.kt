package ca.taibo.mediaplayer.desktop

import ca.taibo.mediaplayer.engine.ffi.AudioOutput
import ca.taibo.mediaplayer.engine.ffi.AudioStatus
import ca.taibo.mediaplayer.engine.ffi.NoHandle
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An output with no device behind it, so a book's parts can be followed under Xvfb or CI. */
private class FakeOutput : AudioOutput(NoHandle) {
    @Volatile var path: String? = null
    @Volatile var positionMs = 0L
    @Volatile var playing = false
    @Volatile var finished = false
    val loads = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Long>>()

    override fun load(path: String, startMs: ULong) {
        this.path = path
        positionMs = startMs.toLong()
        playing = false
        finished = false
        loads += path to positionMs
    }

    override fun play() {
        playing = true
    }

    override fun pause() {
        playing = false
    }

    override fun seek(positionMs: ULong) {
        this.positionMs = positionMs.toLong()
        finished = false
    }

    override fun setVolume(volume: Float) = Unit

    @Volatile var lastSpeed = 1f

    override fun setSpeed(speed: Float) {
        lastSpeed = speed
    }

    override fun status() = AudioStatus(playing, positionMs.toULong(), 20_000uL, finished, false, null)

    /** The loaded part plays to its end. */
    fun finish() {
        positionMs = 20_000
        playing = false
        finished = true
    }
}

class DesktopBookTest {
    private val output = FakeOutput()
    private val parts = (0..2).map { BookPart(MediaId("local:part:$it"), "Part $it", MediaId("local:book:1"), "Book", null, it, 20_000) }
    private val player = DesktopPlayer(output) { AudioSource.File("/book/${it.id.value.substringAfterLast(':')}.mp3") }

    private fun waitFor(timeoutMs: Long = 3_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!check() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue(check(), "timed out; state ${player.state.value}")
    }

    @Test
    fun aBookStartsInThePartHoldingItsPositionAndAdvancesThroughItsParts() {
        player.playParts(parts, 25_000, 1.5f)
        waitFor { player.state.value.playing }
        assertEquals("/book/1.mp3" to 5_000L, output.loads.single())
        assertEquals(1, player.state.value.index)
        assertEquals(25_000, player.state.value.bookPositionMs)
        assertEquals(1.5f, output.lastSpeed)
        assertEquals(1.5f, player.state.value.speed)

        output.finish()
        waitFor { player.state.value.index == 2 && player.state.value.playing }
        assertEquals("/book/2.mp3" to 0L, output.loads.last())
        assertFalse(player.state.value.ended)

        output.finish()
        waitFor { player.state.value.ended }
        assertFalse(player.state.value.playing)
        assertEquals(2, player.state.value.index)
    }

    @Test
    fun pausingAtThePartsEndWaitsPausedAtTheNextPart() {
        player.playParts(parts, 0, 1f)
        waitFor { player.state.value.playing }
        player.pauseAtEndOfItem(true)
        Thread.sleep(300)
        output.finish()
        waitFor { player.state.value.index == 1 }
        Thread.sleep(300)
        val state = player.state.value
        assertFalse(state.playing)
        assertFalse(state.ended)
        assertEquals(20_000, state.bookPositionMs)
        // Play carries on in the next part, and the next part's end no longer pauses.
        player.playPause()
        waitFor { player.state.value.playing }
        output.finish()
        waitFor { player.state.value.index == 2 && player.state.value.playing }
    }

    @Test
    fun aPausedSeekToAnotherPartStaysPausedAndSkipsCrossParts() {
        player.playParts(parts, 0, 1f)
        waitFor { player.state.value.playing }
        player.playPause()
        waitFor { !player.state.value.playing }
        player.seekToEntry(player.state.value.queue[2], 3_000)
        waitFor { player.state.value.index == 2 }
        assertEquals("/book/2.mp3" to 3_000L, output.loads.last())
        assertFalse(player.state.value.playing)

        player.skip(-15_000)
        waitFor { player.state.value.index == 1 }
        assertEquals("/book/1.mp3" to 8_000L, output.loads.last())
        assertFalse(player.state.value.playing)

        player.skip(5_000)
        waitFor { player.state.value.positionMs == 13_000L }
        assertEquals(1, player.state.value.index)
    }

    @Test
    fun aSpeedChangeCarriesIntoTheNextPartButNotIntoMusic() {
        player.playParts(parts, 0, 1f)
        waitFor { player.state.value.playing }
        player.setSpeed(2f)
        waitFor { output.lastSpeed == 2f }
        assertEquals(2f, player.state.value.speed)
        output.finish()
        waitFor { player.state.value.index == 1 && player.state.value.playing }
        assertEquals(2f, output.lastSpeed)

        player.playAll(listOf(Track(MediaId("local:track:1"), "Song", null, null, null, null, durationMs = 20_000)), 0, false)
        waitFor { player.state.value.current?.item is Track && player.state.value.playing }
        assertEquals(1f, output.lastSpeed)
        assertEquals(1f, player.state.value.speed)
    }
}
