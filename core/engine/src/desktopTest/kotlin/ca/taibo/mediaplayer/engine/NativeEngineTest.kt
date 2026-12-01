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
}
