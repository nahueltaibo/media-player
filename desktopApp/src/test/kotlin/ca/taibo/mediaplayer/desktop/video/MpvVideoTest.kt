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
import org.jetbrains.skia.Bitmap
import java.io.File
import javax.swing.SwingUtilities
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
        if (System.getenv("CI") != null) return@runBlocking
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
            assertEquals(listOf("Spanish · clip.es"), playing.subtitleTracks.map { it.label })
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
    fun blackBarsInThePictureAreCroppedSoItFillsAWideScreen() = runBlocking {
        if (System.getenv("CI") != null) return@runBlocking
        if (Mpv.library.isFailure) return@runBlocking
        // A 2.39:1 picture stored in a 16:9 frame, as trailers often are.
        val out = File(dir, "bars.mp4")
        val made = runCatching {
            ProcessBuilder(
                "ffmpeg", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "testsrc=size=640x268:rate=24:duration=20",
                "-vf", "pad=640:360:0:46:black", "-c:v", "libx264", "-pix_fmt", "yuv420p", out.path,
            ).redirectErrorStream(true).start().waitFor() == 0
        }.getOrDefault(false)
        if (!made) return@runBlocking
        val library = openMediaLibrary(null)
        val movie = Movie(MediaId("local:movie:3"), "Bars", durationMs = 20_000)
        library.upsert(movie, 1)
        library.addSource(movie.id, StoredSource(MediaSource.UserFile(out.path), null, pinned = false, addedAtMs = 0))
        val session = MpvVideoSession(library, UnavailablePlayer(), null, mpvOptions = mapOf("ao" to "null"))
        try {
            session.play(movie)
            session.await { it.playing }
            // A 21:9 screen, as an ultrawide's.
            val renderer = assertNotNull(session.renderer.value)
            renderer.resize(860, 360)
            // Without the crop, the top middle and the left edge are black bars. The left edge is read inside
            // the test picture's rainbow stripe, as its first column is black everywhere else.
            val filled = withTimeout(15_000) {
                renderer.frames.first { frame ->
                    frame != null && onUiThread { lit(frame, 430, 6) && lit(frame, 6, 292) }
                }
            }
            assertNotNull(filled)

            // Fill zooms in past the edges; fit shows the whole picture again.
            assertEquals(false, session.zoom.fill.value)
            session.zoom.toggle()
            assertEquals(true, session.zoom.fill.value)
            session.zoom.toggle()
            assertEquals(false, session.zoom.fill.value)
        } finally {
            session.close()
            session.shutdown()
        }
    }

    private fun lit(frame: VideoFrame, x: Int, y: Int): Boolean {
        if (frame.image.isClosed || frame.image.width <= x || frame.image.height <= y) return false
        val bitmap = Bitmap.makeFromImage(frame.image)
        val c = bitmap.getColor(x, y)
        bitmap.close()
        return ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF) > 60
    }

    private fun <T> onUiThread(block: () -> T): T {
        var result: T? = null
        SwingUtilities.invokeAndWait { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    @Test
    fun barsAreCroppedOnlyWhenThereAreSome() {
        fun meta(w: Int, h: Int, x: Int, y: Int) =
            """{"lavfi.cropdetect.w":"$w","lavfi.cropdetect.h":"$h","lavfi.cropdetect.x":"$x","lavfi.cropdetect.y":"$y"}"""
        // A wide movie in a 16:9 frame.
        assertEquals("1920x804+0+138", BlackBars.cropFor(meta(1920, 804, 0, 138), 1920, 1080))
        // A 4:3 show in a 16:9 frame: the sides go.
        assertEquals("1440x1080+240+0", BlackBars.cropFor(meta(1440, 1080, 240, 0), 1920, 1080))
        // A few dark pixels at the edge aren't bars, and only the sides with bars are cropped.
        assertEquals(null, BlackBars.cropFor(meta(1916, 1076, 2, 2), 1920, 1080))
        assertEquals("1920x804+0+138", BlackBars.cropFor(meta(1916, 804, 2, 138), 1920, 1080))
        // A dark scene, and no reading yet.
        assertEquals(null, BlackBars.cropFor(meta(1920, 200, 0, 440), 1920, 1080))
        assertEquals(null, BlackBars.cropFor(meta(-1918, -1078, 1918, 1078), 1920, 1080))
        assertEquals(null, BlackBars.cropFor(null, 1920, 1080))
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
