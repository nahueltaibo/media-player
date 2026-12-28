package ca.taibo.mediaplayer.desktop.video

import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.playback.MediaTrackOption
import ca.taibo.mediaplayer.playback.SERVER_STOPPED
import ca.taibo.mediaplayer.playback.ServerStream
import ca.taibo.mediaplayer.playback.StreamSubtitle
import ca.taibo.mediaplayer.playback.UnavailablePlayer
import ca.taibo.mediaplayer.playback.VideoState
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Plays from a local server that can go away, through the real libmpv. Skipped as [MpvVideoTest] is. */
class MpvServerTest {
    private val dir: File = Files.createTempDirectory("mpv-server").toFile()

    @Volatile private var away = false
    private val threads = Executors.newCachedThreadPool()
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
        createContext("/") { exchange ->
            exchange.use {
                if (exchange.requestURI.path.endsWith("slow.vtt")) Thread.sleep(20_000)
                val file = File(dir, exchange.requestURI.path.substringAfterLast('/'))
                if (away || !file.isFile) return@use
                val from = exchange.requestHeaders.getFirst("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toLongOrNull() ?: 0
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                exchange.responseHeaders.add("Content-Range", "bytes $from-${file.length() - 1}/${file.length()}")
                exchange.sendResponseHeaders(206, file.length() - from)
                file.inputStream().use { input ->
                    input.skipNBytes(from)
                    val part = ByteArray(16 * 1024)
                    while (!away) {
                        val n = input.read(part)
                        if (n < 0) break
                        exchange.responseBody.write(part, 0, n)
                    }
                }
            }
        }
        start()
    }
    private val address = "http://127.0.0.1:${http.address.port}"
    private val movie = Movie(MediaId("tmdb:movie:1"), "Clip", durationMs = 120_000)

    // Little is read ahead, so a seek needs the server.
    private val options = mapOf("ao" to "null", "demuxer-max-bytes" to "300KiB", "demuxer-readahead-secs" to "2", "network-timeout" to "5")

    @AfterTest
    fun cleanUp() {
        http.stop(0)
        threads.shutdownNow()
        dir.deleteRecursively()
    }

    /** Two minutes of video as [name]; false where libmpv or FFmpeg is missing. */
    private fun make(name: String, vararg format: String): Boolean = Mpv.library.isSuccess && runCatching {
        ProcessBuilder(
            "ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc=size=320x180:rate=24:duration=120",
            "-f", "lavfi", "-i", "sine=frequency=440:duration=120", "-c:v", "libx264", "-preset", "ultrafast",
            "-x264-params", "nal-hrd=cbr:keyint=48", "-b:v", "1M", "-minrate", "1M", "-maxrate", "1M", "-bufsize", "1M", "-c:a", "aac", *format, File(dir, name).path,
        ).redirectErrorStream(true).start().waitFor() == 0
    }.getOrDefault(false)

    private val server = object : ServerStream {
        override fun serves(url: String) = true

        override fun audio(url: String): List<MediaTrackOption> = emptyList()

        override fun withAudio(url: String, id: String): String? = null
    }

    private suspend fun MpvVideoSession.await(what: (VideoState) -> Boolean): VideoState = try {
        withTimeout(30_000) { state.first(what) }
    } catch (e: Exception) {
        throw AssertionError("Still ${state.value.copy(item = null)}", e)
    }

    private fun losesItsServer(file: String) = runBlocking {
        val asked = AtomicInteger()
        val session = MpvVideoSession(
            openMediaLibrary(null), UnavailablePlayer(), null,
            streamUri = {
                asked.incrementAndGet()
                "$address/$file".takeIf { !away }
            },
            server = server, mpvOptions = options,
        )
        try {
            session.play(movie)
            session.await { it.playing && it.positionMs > 1_000 }
            away = true
            session.seekTo(60_000)
            val lost = session.await { it.ended || it.error != null }
            assertFalse(lost.ended, "a lost server is no ending")
            assertEquals(SERVER_STOPPED, lost.error)
            assertTrue(lost.canRetry)
            assertTrue(lost.positionMs in 55_000..65_000, "keeps the spot picked, not ${lost.positionMs}")

            // Still away: the same message again, at the same spot.
            // The message goes for too short a time to wait for that; by the time the server is asked, it has gone.
            val before = asked.get()
            session.play(movie, lost.positionMs)
            withTimeout(30_000) { while (asked.get() == before) delay(10) }
            val again = session.await { it.error != null }
            assertEquals(SERVER_STOPPED, again.error)
            assertTrue(again.canRetry)
            assertTrue(again.positionMs in 55_000..65_000, "keeps the spot, not ${again.positionMs}")

            away = false
            session.play(movie, again.positionMs)
            assertTrue(session.await { it.playing }.positionMs in 55_000..66_000)

            // The real end is still one.
            session.seekTo(118_000)
            session.await { it.ended }
        } finally {
            session.close()
            session.shutdown()
        }
        Unit
    }

    @Test
    fun aSubtitleSlowToComeHoldsUpNothing() = runBlocking {
        if (!make("clip.mkv")) return@runBlocking
        val slow = StreamSubtitle("$address/slow.vtt", "server:2", "ara", "العربية", forced = false, vtt = true)
        File(dir, "quick.vtt").writeText("WEBVTT\n\n00:01.000 --> 01:59.000\nHola\n")
        val quick = slow.copy(url = "$address/quick.vtt", id = "server:3")
        val session = MpvVideoSession(
            openMediaLibrary(null), UnavailablePlayer(), null, streamUri = { "$address/clip.mkv" }, streamSubtitles = { flowOf(listOf(slow, quick)) },
            server = server, mpvOptions = options,
        )
        try {
            session.play(movie)
            session.await { it.playing }
            // The label keeps its letters on every system.
            val label = session.await { it.subtitleTracks.isNotEmpty() }.subtitleTracks.single().label
            assertTrue("العربية" in label, label)
            val before = System.nanoTime()
            session.playPause()
            session.await { !it.playing && !it.buffering }
            session.close()
            session.await { it.item == null }
            assertTrue(System.nanoTime() - before < 5_000_000_000, "the controls answer at once")
        } finally {
            session.shutdown()
        }
    }

    @Test
    fun anotherAudioTrackOfAConversionPlaysOnFromTheSameSpot() = runBlocking {
        if (!make("one.mkv")) return@runBlocking
        File(dir, "one.mkv").copyTo(File(dir, "two.mkv"))
        val switching = object : ServerStream by server {
            override fun audio(url: String) = listOf("Arabic" to "one", "English" to "two").map { (label, file) ->
                MediaTrackOption("server:$file", label, label.take(2).lowercase(), selected = "$file.mkv" in url)
            }

            override fun withAudio(url: String, id: String) = "$address/${id.substringAfter(':')}.mkv"
        }
        val library = openMediaLibrary(null)
        library.upsert(movie, 1)
        val session = MpvVideoSession(library, UnavailablePlayer(), null, streamUri = { "$address/one.mkv" }, server = switching, mpvOptions = options)
        try {
            session.play(movie, 40_000)
            val first = session.await { it.playing }
            assertEquals("Arabic", first.audioTracks.single { it.selected }.label)
            session.selectAudio("server:two")
            val second = session.await { s -> s.playing && s.audioTracks.single { it.selected }.label == "English" }
            assertTrue(second.positionMs in 39_000..50_000, "plays on from the spot, not ${second.positionMs}")
            session.close()
            session.await { it.item == null }
            // The pick comes back with the video.
            session.play(movie)
            session.await { s -> s.playing && s.audioTracks.single { it.selected }.label == "English" }
        } finally {
            session.close()
            session.shutdown()
        }
        Unit
    }

    @Test
    fun aFileWhoseServerGoesAwayCanBeRetriedFromTheSameSpot() {
        if (make("clip.mkv")) losesItsServer("clip.mkv")
    }

    @Test
    fun aConvertedVideoWhoseServerGoesAwayCanBeRetriedFromTheSameSpot() {
        if (make("clip.m3u8", "-f", "hls", "-hls_time", "3", "-hls_playlist_type", "vod")) losesItsServer("clip.m3u8")
    }
}
