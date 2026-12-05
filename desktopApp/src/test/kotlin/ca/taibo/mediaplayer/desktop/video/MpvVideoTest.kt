package ca.taibo.mediaplayer.desktop.video

import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.library.AudioFile
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.playback.UnavailablePlayer
import ca.taibo.mediaplayer.playback.VideoState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Plays a short clip that FFmpeg makes, through the real libmpv, muted. Skipped where libmpv or
 * FFmpeg isn't installed, as `apt install libmpv2 ffmpeg` provides them.
 */
class MpvVideoTest {
    private val dir: File = Files.createTempDirectory("mpv").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    /** A 20 s clip with English audio and Spanish commentary, and a Spanish subtitle beside it. */
    private fun clip(): File? {
        if (Mpv.library.isFailure) return null.also { println("Skipped: ${Mpv.library.exceptionOrNull()?.message}") }
        val out = File(dir, "clip.mkv")
        val made = runCatching {
            ProcessBuilder(
                "ffmpeg", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "testsrc=size=320x180:rate=24:duration=20",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=20",
                "-f", "lavfi", "-i", "sine=frequency=660:duration=20",
                "-map", "0", "-map", "1", "-map", "2", "-c:v", "libx264", "-c:a", "aac",
                "-metadata:s:a:0", "language=eng", "-metadata:s:a:1", "language=spa", "-metadata:s:a:1", "title=Commentary",
                out.path,
            ).redirectErrorStream(true).start().waitFor() == 0
        }.getOrDefault(false)
        if (!made) return null.also { println("Skipped: FFmpeg isn't installed") }
        File(dir, "clip.es.srt").writeText("1\n00:00:01,000 --> 00:00:19,000\nHola\n")
        return out
    }

    @Test
    fun readsAVideosLengthSizeCodecAndStill() {
        val clip = clip() ?: return
        val file = AudioFile(clip.path, clip.name, clip.length(), 0, isVideo = true)
        val reader = MpvVideoReader()
        val info = reader.read(file)
        assertEquals(20_000L, assertNotNull(info.durationMs).let { (it + 500) / 1000 * 1000 })
        assertEquals(320, info.width)
        assertEquals(180, info.height)
        assertEquals("h264", info.codec)
        assertEquals(false, info.hdr)
        val still = assertNotNull(reader.frame(file, 2_000))
        // A JPEG.
        assertEquals(0xFF.toByte(), still[0])
        assertEquals(0xD8.toByte(), still[1])
    }

    @Test
    fun playsFromTheResumePointWithItsTracksAndKeepsTheAudioPicked() = runBlocking {
        val clip = clip() ?: return@runBlocking
        val library = openMediaLibrary(null)
        val movie = Movie(MediaId("local:movie:1"), "Clip", durationMs = 20_000)
        library.upsert(movie, 1)
        library.addSource(movie.id, StoredSource(MediaSource.UserFile(clip.path), null, pinned = false, addedAtMs = 0))
        library.addSource(movie.id, StoredSource(MediaSource.Subtitle(File(dir, "clip.es.srt").path), null, pinned = false, addedAtMs = 0))
        val session = MpvVideoSession(library, UnavailablePlayer(), null, mpvOptions = mapOf("ao" to "null"))
        try {
            session.play(movie, startMs = 5_000)
            val playing = session.await { it.playing && it.audioTracks.size == 2 && it.subtitleTracks.isNotEmpty() }
            assertTrue(playing.positionMs >= 5_000, "starts at the resume point, not ${playing.positionMs}")
            assertEquals(listOf("English", "Spanish · Commentary"), playing.audioTracks.map { it.label })
            assertEquals(listOf("Spanish · File"), playing.subtitleTracks.map { it.label })
            assertEquals("en", playing.audioTracks.first { it.selected }.language?.take(2))

            session.selectAudio(playing.audioTracks[1].id)
            session.selectSubtitle(playing.subtitleTracks[0].id)
            session.await { s -> s.audioTracks.getOrNull(1)?.selected == true && s.subtitleTracks.any { it.selected } }

            session.seekTo(30_000)
            assertTrue(session.await { it.ended }.positionMs > 19_000)

            // The movie's picks come back the next time it plays.
            session.close()
            session.await { it.item == null }
            session.play(movie)
            val again = session.await { s -> s.playing && s.audioTracks.size == 2 && s.subtitleTracks.isNotEmpty() }
            session.await { s -> s.audioTracks.getOrNull(1)?.selected == true && s.subtitleTracks.any { it.selected } }
            assertTrue(again.positionMs < 5_000)
        } finally {
            session.close()
            session.shutdown()
        }
    }

    @Test
    fun aMissingFileSaysItCantPlay() = runBlocking {
        if (Mpv.library.isFailure) return@runBlocking
        val library = openMediaLibrary(null)
        val movie = Movie(MediaId("local:movie:2"), "Gone", durationMs = 20_000)
        library.upsert(movie, 1)
        library.addSource(movie.id, StoredSource(MediaSource.UserFile(File(dir, "gone.mkv").path), null, pinned = false, addedAtMs = 0))
        val session = MpvVideoSession(library, UnavailablePlayer(), null, mpvOptions = mapOf("ao" to "null"))
        try {
            session.play(movie)
            val failed = session.await { it.error != null }
            assertEquals(false, failed.playing)
            assertEquals(false, failed.buffering)
        } finally {
            session.shutdown()
        }
    }

    @Test
    fun tracksAreLabelledByLanguageAndTitle() {
        val options = trackOptions(
            listOf(
                MpvTrack(1, "audio", "eng", null, selected = true, forced = false, default = true, externalFile = null),
                MpvTrack(2, "audio", null, "Director", selected = false, forced = false, default = false, externalFile = null),
                MpvTrack(3, "audio", "und", null, selected = false, forced = false, default = false, externalFile = null),
            ),
            "Track",
        )
        assertEquals(listOf("English", "Director", "Track 3"), options.map { it.label })
        assertEquals(listOf("audio:1", "audio:2", "audio:3"), options.map { it.id })
        assertEquals(listOf("eng", null, null), options.map { it.language })
        assertEquals("2", trackId("audio:2"))
    }

    @Test
    fun thePreferredSubtitleShowsOnlyOverAnotherLanguage() {
        assertTrue(showsPreferred(null, "en"))
        assertTrue(showsPreferred("spa", "en"))
        assertEquals(false, showsPreferred("eng", "en"))
        assertEquals(false, showsPreferred("en-US", "en"))
    }

    private suspend fun MpvVideoSession.await(test: (VideoState) -> Boolean): VideoState =
        withTimeout(15_000) { state.first(test) }
}
