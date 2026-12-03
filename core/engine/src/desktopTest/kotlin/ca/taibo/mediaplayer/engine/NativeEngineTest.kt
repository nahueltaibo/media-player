package ca.taibo.mediaplayer.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Loads the real Rust library through JNA, so this proves the build, the bindings and the packaging. */
class NativeEngineTest {
    private val engine = loadStreamingEngine()

    @Test
    fun reportsTheEngineVersion() {
        assertTrue(engine.version.matches(Regex("""\d+\.\d+\.\d+""")), engine.version)
    }

    @Test
    fun magnetLinksYieldTheirInfoHash() {
        val hash = "08ada5a7a6183aae1e09d831df6748d566095a10"
        assertEquals(LinkCheck.Magnet(hash), engine.checkLink("magnet:?xt=urn:btih:${hash.uppercase()}&dn=Sintel"))
    }

    @Test
    fun otherLinksAreRefusedWithAReason() {
        assertEquals(LinkCheck.TorrentUrl, engine.checkLink("https://example.com/a.torrent"))
        val refused = assertIs<LinkCheck.Refused>(engine.checkLink("file:///etc/passwd"))
        assertTrue(refused.reason.isNotBlank())
    }

    @Test
    fun theVideoCatalogOpensWithAKeyOnly() {
        assertFailsWith<CatalogKeyException> { openVideoCatalog(" ") }
        assertFailsWith<CatalogRefusedException> { openVideoCatalog("0123456789abcdef0123456789abcdef").movie(0) }
    }

    @Test
    fun thePodcastCatalogWorksWithoutAKeyAndRefusesNonFeeds() {
        val catalog = openPodcastCatalog()
        assertEquals(emptyList(), catalog.trending(10))
        val error = assertFailsWith<FeedUnreadableException> { catalog.feed("not a feed address") }
        assertEquals("This feed can't be read", error.message)
        assertFailsWith<CatalogRefusedException> { catalog.search("  ") }
    }

    @Test
    fun aDownloadThatCantConnectFails() {
        val dest = kotlin.io.path.createTempDirectory().resolve("ep.mp3").toString()
        val download = fileDownload("http://127.0.0.1:9/ep.mp3", dest)
        assertFailsWith<DownloadFailedException> { download.run() }
        assertEquals(0, download.progress().bytes)
        download.cancel()
        assertFailsWith<DownloadCancelledException> { download.run() }
    }

    @Test
    fun subtitleSearchOpensWithAKeyOnly() {
        assertFailsWith<CatalogKeyException> { openSubtitleSearch(" ") }
        assertFailsWith<CatalogRefusedException> { openSubtitleSearch("TestKey0123456789").search(SubtitleQuery()) }
    }

    @Test
    fun subtitleHashesCrossTheBridge() {
        val chunk = 64 * 1024
        assertEquals("0000000000020000", subtitleHash(2L * chunk, ByteArray(chunk), ByteArray(chunk)))
        assertEquals(null, subtitleHash(10, ByteArray(10), ByteArray(10)))
    }
}
