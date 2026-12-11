package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.db.ProgressStore
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VideoProgressTest {
    private val library = openMediaLibrary(null)
    private var clock = 0L
    private val progress = VideoProgress(library, { clock })
    private val movie = Movie(MediaId("local:movie:1"), "Sintel", durationMs = 600_000)

    init {
        library.upsert(movie, 1)
    }

    private fun at(ms: Long, playing: Boolean = true, ended: Boolean = false) =
        VideoState(movie, playing = playing, positionMs = ms, durationMs = 600_000, ended = ended)

    // Plays from [fromMs] to [toMs] in half-second ticks, as the player reports, with the clock following.
    private fun play(fromMs: Long, toMs: Long): List<PlaybackProgress> {
        val saved = mutableListOf<PlaybackProgress>()
        var position = fromMs
        while (position <= toMs) {
            progress.onState(at(position))?.let(saved::add)
            position += 500
            clock += 500
        }
        return saved
    }

    @Test
    fun savesEveryTenSecondsWhilePlaying() {
        progress.onState(at(0))
        val saved = play(0, 35_000)
        assertEquals(listOf(10_000L, 20_000L, 30_000L), saved.map { it.positionMs })
    }

    @Test
    fun aFullDiskSkipsTheSaveInsteadOfThrowing() {
        val full = object : ProgressStore by library {
            override fun saveProgress(id: MediaId, progress: PlaybackProgress) = throw IllegalStateException("database or disk is full")
            override fun recordPlay(id: MediaId, atMs: Long) = throw IllegalStateException("database or disk is full")
        }
        val progress = VideoProgress(full, { clock })
        progress.onState(at(0))
        assertNull(progress.onState(at(590_000, playing = false)))
        assertNull(progress.onState(VideoState()))
    }

    @Test
    fun savesOnPauseAndOnClose() {
        progress.onState(at(0))
        play(0, 4_000)
        assertEquals(4_200L, progress.onState(at(4_200, playing = false))?.positionMs)
        progress.onState(at(4_200))
        play(4_200, 7_200)
        assertNull(progress.onState(VideoState()))
        assertEquals(7_200L, library.progress(movie.id)?.positionMs)
    }

    @Test
    fun resumeStaysWithinTwoSecondsOfWhereItStopped() {
        progress.onState(at(0))
        play(0, 61_300)
        progress.onState(at(61_700, playing = false))
        val resume = assertNotNull(VideoProgress.resumePoint(library.progress(movie.id)))
        assertTrue(abs(resume - 61_700) <= 2_000, "resumes at $resume")
    }

    @Test
    fun aJustOpenedVideoKeepsItsSavedSpot() {
        library.saveProgress(movie.id, PlaybackProgress(120_000, 600_000, played = false, updatedAtMs = 0))
        progress.onState(at(0, playing = false))
        progress.onState(at(0))
        progress.onState(VideoState())
        assertEquals(120_000L, library.progress(movie.id)?.positionMs)
    }

    @Test
    fun passingNinetyPercentMarksItWatched() = runBlocking {
        progress.onState(at(500_000))
        play(500_000, 535_000)
        assertEquals(listOf(movie.id), library.continueWatching().first().map { it.id })
        play(535_500, 545_000)
        assertEquals(true, library.progress(movie.id)?.played)
        assertTrue(library.continueWatching().first().isEmpty())
        assertNull(VideoProgress.resumePoint(library.progress(movie.id)))
    }

    @Test
    fun savesWhatACastDeviceReportsAndResumesThere() {
        // The session mirrors the device: positions arrive once a second from its polls.
        fun remote(ms: Long, playing: Boolean = true) =
            VideoState(movie, playing = playing, positionMs = ms, durationMs = 600_000, castingTo = "Basement TV")
        progress.onState(at(30_000))
        val saved = mutableListOf<PlaybackProgress>()
        var position = 30_000L
        while (position <= 62_000) {
            progress.onState(remote(position))?.let(saved::add)
            position += 1_000
            clock += 1_000
        }
        assertEquals(listOf(40_000L, 50_000L, 60_000L), saved.map { it.positionMs })
        // Paused on the phone, which pauses the TV.
        assertEquals(62_500L, progress.onState(remote(62_500, playing = false))?.positionMs)
        progress.onState(remote(90_000))
        clock += 3_000
        progress.onState(remote(93_000))
        // Leaving the video ends the cast; the TV's last position is what reopening offers.
        progress.onState(VideoState())
        assertEquals(93_000L, VideoProgress.resumePoint(library.progress(movie.id)))
    }
}
