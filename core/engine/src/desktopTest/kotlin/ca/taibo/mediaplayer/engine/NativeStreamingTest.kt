package ca.taibo.mediaplayer.engine

import ca.taibo.mediaplayer.engine.ffi.SubtitleStream as FfiSubtitleStream
import ca.taibo.mediaplayer.engine.ffi.TorrentSubtitle as FfiTorrentSubtitle
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class NativeStreamingTest {
    @Test
    fun torrentSubtitlesMapIntoAppModels() {
        val ffi = FfiTorrentSubtitle(7u, "Show/Subs/3_English.forced.srt", "en", forced = true, sdh = false)
        assertEquals(TorrentSubtitle(7, "Show/Subs/3_English.forced.srt", "en", forced = true, sdh = false), ffi.toSubtitle())
        assertEquals(SubtitleStream("http://127.0.0.1:1/s/3?t=x", vtt = true), FfiSubtitleStream("http://127.0.0.1:1/s/3?t=x", true).toStream())
    }

    @Test
    fun aNegativeWaitIsNoWait() {
        assertEquals(0u, secondsArg(-5))
        assertEquals(90u, secondsArg(90))
    }

    @Test
    fun subtitleCallsCrossTheBridge() {
        val streaming = startStreaming(Files.createTempDirectory("engine").toString())
        val hash = "08ada5a7a6183aae1e09d831df6748d566095a10"
        assertTrue(assertFailsWith<StreamException> { streaming.subtitles(hash, 0) }.notFound)
        assertTrue(assertFailsWith<StreamException> { streaming.subtitleUrl(hash, 1, 1, request = -1) }.notFound)
        streaming.cancelSubtitles(-1)
    }
}
