package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.model.MediaId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CatalogIdsTest {
    @Test
    fun musicBrainzIdsStayBareAndTheRestAreNamespaced() {
        assertEquals(MediaId("mb:album:g1"), CatalogIds.album("g1"))
        assertEquals(MediaId("mb:track:g1:r1"), CatalogIds.track("g1", "r1"))
        assertEquals(MediaId("dz:album:7"), CatalogIds.album("dz:7"))
        assertEquals(MediaId("dz:track:7:70"), CatalogIds.track("dz:7", "dz:70"))
        assertEquals("dz:4938", CatalogIds.catalogId(CatalogIds.artist("dz:4938")))
        assertEquals("g1", CatalogIds.catalogId(CatalogIds.artist("g1")))
        assertTrue(CatalogIds.isCatalog(MediaId("it:album:3")))
        assertFalse(CatalogIds.isCatalog(MediaId("local:1")))
        assertEquals(null, CatalogIds.catalogId(MediaId("local:1")))
    }

    @Test
    fun openLibraryBooksAndTheirPartsAreCatalogIds() {
        val book = CatalogIds.book("OL66554W")
        assertEquals(MediaId("ol:work:OL66554W"), book)
        assertEquals(MediaId("ol:part:OL66554W:3"), CatalogIds.part("OL66554W", 3))
        assertTrue(CatalogIds.isCatalog(book))
        assertTrue(CatalogIds.isCatalog(CatalogIds.part("OL66554W", 0)))
        assertEquals("OL66554W", CatalogIds.workId(book))
        assertEquals(null, CatalogIds.workId(CatalogIds.part("OL66554W", 0)))
        assertEquals(null, CatalogIds.workId(MediaId("local:book:1")))
    }
}
