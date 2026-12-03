package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.PodcastCatalog
import ca.taibo.mediaplayer.engine.PodcastFeed
import ca.taibo.mediaplayer.engine.PodcastHit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class PodcastIndexAccessTest {
    private class Secrets : SecretStore {
        val saved = mutableMapOf<String, String>()
        override val available = true
        override fun read(name: String) = saved[name]
        override fun write(name: String, value: String?) {
            if (value == null) saved.remove(name) else saved[name] = value
        }
    }

    private class Catalog(val key: String?) : PodcastCatalog {
        override fun search(query: String) = emptyList<PodcastHit>()
        override fun trending(max: Int): List<PodcastHit> = if (key == "bad") throw CatalogException("refused") else emptyList()
        override fun feed(url: String, force: Boolean): PodcastFeed = throw CatalogException("no")
    }

    private val secrets = Secrets()
    private val opened = mutableListOf<String?>()
    private fun access(key: String = "", secret: String = "") = PodcastIndexAccess(secrets, key, secret) { k, _ ->
        opened += k
        Catalog(k)
    }

    @Test
    fun withoutKeysTheCatalogStillOpensForSearch() {
        val access = access()
        assertEquals(TmdbKeySource.None, access.source())
        assertEquals(null, (access.catalog() as Catalog).key)
        assertSame(access.catalog(), access.catalog())
        assertEquals(listOf<String?>(null), opened)
    }

    @Test
    fun savedKeysOverTheBuiltInOnesAndBlankGoesBack() {
        val access = access("built", "in")
        assertEquals(TmdbKeySource.BuiltIn, access.source())
        assertEquals("built", (access.catalog() as Catalog).key)
        access.save("mine", "secret")
        assertEquals(TmdbKeySource.Saved, access.source())
        assertEquals("mine", (access.catalog() as Catalog).key)
        access.save("", " ")
        assertEquals("built", (access.catalog() as Catalog).key)
    }

    @Test
    fun refusedOrHalfKeysArentSaved() {
        val access = access()
        assertFailsWith<CatalogException> { access.save("bad", "secret") }
        assertFailsWith<IllegalArgumentException> { access.save("key", "") }
        assertEquals(emptyMap(), secrets.saved)
    }
}
