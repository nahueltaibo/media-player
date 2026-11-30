package ca.taibo.mediaplayer.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private class FakeCatalog(
    val artists: List<CatalogArtist> = emptyList(),
    val delayMs: Long = 0,
    val failure: String? = null,
) : MusicCatalog {
    val asked = mutableListOf<String>()

    override fun searchArtists(query: String): List<CatalogArtist> {
        Thread.sleep(delayMs)
        failure?.let { throw CatalogException(it) }
        return artists
    }

    override fun artistAlbums(artistId: String): List<CatalogAlbum> {
        asked += artistId
        return listOf(CatalogAlbum("7", "Seco", 2025, "Album", "c"))
    }

    override fun album(albumId: String): CatalogAlbumDetail {
        asked += albumId
        return CatalogAlbumDetail("7", "Seco", "4938", "Ricardo Arjona", 2025, "c", listOf(CatalogTrack("70", "Seco", 1, 1, null, "Ricardo Arjona")))
    }
}

private fun artist(id: String, name: String) = CatalogArtist(id, name, null, null)

class CombinedCatalogTest {
    @Test
    fun fastResultsComeFirstAndMusicBrainzAddsOnlyArtistsTheyLack() {
        val deezer = FakeCatalog(listOf(artist("4938", "Ricardo Arjona")))
        val mb = FakeCatalog(listOf(artist("uuid-1", "Ricardo  ARJONA"), artist("uuid-2", "Ricardo Arjona Tribute")))
        val catalog = CombinedCatalog(listOf("dz" to deezer), mb)

        val ids = catalog.searchArtists("ricardo arjona").map { it.id }

        assertEquals(listOf("dz:4938", "uuid-2"), ids)
    }

    @Test
    fun aSlowMusicBrainzDoesNotHoldUpTheFastAnswer() {
        val catalog = CombinedCatalog(
            listOf("dz" to FakeCatalog(listOf(artist("1", "A")))),
            FakeCatalog(listOf(artist("uuid", "B")), delayMs = 5_000),
            graceMs = 100,
        )
        val started = System.currentTimeMillis()

        assertEquals(listOf("dz:1"), catalog.searchArtists("a").map { it.id })
        assert(System.currentTimeMillis() - started < 2_000)
    }

    @Test
    fun theNextFastCatalogStandsInWhenOneFails() {
        val catalog = CombinedCatalog(
            listOf("dz" to FakeCatalog(failure = "busy"), "it" to FakeCatalog(listOf(artist("88944", "Ricardo Arjona")))),
            null,
        )

        assertEquals(listOf("it:88944"), catalog.searchArtists("arjona").map { it.id })
    }

    @Test
    fun musicBrainzAnswersAloneWhenTheFastOnesFindNothing() {
        val catalog = CombinedCatalog(listOf("dz" to FakeCatalog()), FakeCatalog(listOf(artist("uuid", "Obscure"))), graceMs = 10)

        assertEquals(listOf("uuid"), catalog.searchArtists("obscure").map { it.id })
    }

    @Test
    fun aFailureShowsWhenNoCatalogFindsAnything() {
        val catalog = CombinedCatalog(listOf("dz" to FakeCatalog(failure = "Deezer is busy.")), FakeCatalog())

        assertEquals("Deezer is busy.", assertFailsWith<CatalogException> { catalog.searchArtists("x") }.message)
    }

    @Test
    fun idsRouteToTheirSourceAndComeBackQualified() {
        val deezer = FakeCatalog()
        val mb = FakeCatalog()
        val catalog = CombinedCatalog(listOf("dz" to deezer), mb)

        assertEquals("dz:7", catalog.artistAlbums("dz:4938").single().id)
        val detail = catalog.album("dz:7")
        assertEquals(listOf("4938", "7"), deezer.asked)
        assertEquals("dz:4938", detail.artistId)
        assertEquals("dz:70", detail.tracks.single().id)

        assertEquals("7", catalog.artistAlbums("0383dadf-2a4e-4d10-a46a-e9e041da8eb3").single().id)
        assertEquals(listOf("0383dadf-2a4e-4d10-a46a-e9e041da8eb3"), mb.asked)
        assertFailsWith<CatalogException> { catalog.album("xx:1") }
    }
}
