package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.engine.SubtitleHit
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun hit(id: Long, release: String, language: String = "en", hash: Boolean = false, machine: Boolean = false) =
    SubtitleHit(id, language, release, 100, hash, hearingImpaired = false, machineTranslated = machine)

private const val YTS = "Transcendence (2014) [1080p] [BluRay] [5.1] [YTS.MX] / Transcendence.2014.1080p.BluRay.x264.AAC5.1-[YTS.MX].mp4"

class ReleaseRankingTest {
    @Test
    fun releaseTagsKeepGroupSourceResolutionAndCodec() {
        assertEquals(
            setOf("group:yts", "source:bluray", "res:1080", "codec:h264"),
            releaseTags(YTS),
        )
        assertEquals(
            setOf("group:sparks", "source:bluray", "res:720", "codec:h264"),
            releaseTags("Transcendence.2014.720p.BluRay.x264-SPARKS"),
        )
        assertEquals(setOf("source:web", "res:2160"), releaseTags("Transcendence 2014 4K WEB-DL"))
        assertEquals(setOf("group:yts", "res:1080", "source:bluray"), releaseTags("Transcendence.2014.1080p.BluRay.YIFY"))
    }

    @Test
    fun differentGroupsAreNeverTheSameRelease() {
        val yts = releaseTags(YTS)
        assertTrue(sameRelease(yts, releaseTags("Transcendence.2014.1080p.BluRay.x264.YIFY")))
        assertFalse(sameRelease(yts, releaseTags("Transcendence.2014.1080p.BluRay.x264-SPARKS")))
        assertTrue(sameRelease(yts, releaseTags("Transcendence 2014 1080p BluRay")))
        assertFalse(sameRelease(yts, releaseTags("Transcendence 2014 720p BluRay")))
    }

    @Test
    fun theSameReleaseComesFirstWithinItsLanguage() {
        val hits = listOf(
            hit(1, "Transcendence.2014.HDRip.XviD-EVO"),
            hit(2, "Transcendence.2014.720p.BluRay.x264-SPARKS"),
            hit(3, "Transcendence.2014.1080p.BluRay.x264.YIFY"),
            hit(4, "Transcendence.2014.1080p.BluRay.x264.YIFY", language = "es"),
        )
        val ranked = rankByRelease(hits, YTS, listOf("es", "en"))
        assertEquals(listOf(4L, 3L, 2L, 1L), ranked.map { it.fileId })
        assertEquals(listOf(true, true, false, false), ranked.map { it.sameRelease })
    }

    @Test
    fun hashMatchesAndHumanTranslationsStayAhead() {
        val hits = listOf(
            hit(1, "Transcendence.2014.1080p.BluRay.x264.YIFY", machine = true),
            hit(2, "Transcendence.2014.HDRip.XviD-EVO"),
            hit(3, "Transcendence.2014.720p.WEB-DL", hash = true),
        )
        assertEquals(listOf(3L, 2L, 1L), rankByRelease(hits, YTS, listOf("en")).map { it.fileId })
    }

    @Test
    fun aNameWithNothingToGoByKeepsOpenSubtitlesOrder() {
        val hits = listOf(hit(1, "a"), hit(2, "Transcendence.2014.1080p.BluRay.x264.YIFY"))
        assertEquals(hits, rankByRelease(hits, "Transcendence", listOf("en")))
    }

    @Test
    fun aLoopbackStreamIsSampledByRange() {
        val size = 200_000
        val data = ByteArray(size) { (it % 251).toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/s") { ex ->
            val (from, to) = ex.requestHeaders.getFirst("Range").removePrefix("bytes=").split('-').map { it.toInt() }
            ex.responseHeaders.add("Content-Range", "bytes $from-$to/$size")
            ex.sendResponseHeaders(206, (to - from + 1).toLong())
            ex.responseBody.use { it.write(data, from, to - from + 1) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/s"
            val sample = sampleSource(url) { error("not a file") }!!
            assertEquals(size.toLong(), sample.size)
            assertContentEquals(data.copyOfRange(0, 65_536), sample.head)
            assertContentEquals(data.copyOfRange(size - 65_536, size), sample.tail)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun onlyLoopbackUrlsAreFetched() {
        var local: String? = null
        assertNull(sampleSource("http://example.com/movie.mkv") { local = it; null })
        assertEquals("http://example.com/movie.mkv", local)
    }
}
