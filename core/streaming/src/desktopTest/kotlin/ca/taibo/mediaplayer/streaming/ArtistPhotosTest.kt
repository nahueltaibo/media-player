package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.CatalogAlbum
import ca.taibo.mediaplayer.engine.CatalogAlbumDetail
import ca.taibo.mediaplayer.engine.CatalogArtist
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.CatalogTrack
import ca.taibo.mediaplayer.engine.MusicCatalog
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

private class PhotoCatalog(private val photos: Map<String, String>) : MusicCatalog {
    val asked = mutableListOf<String>()

    override fun searchArtists(query: String) = emptyList<CatalogArtist>()

    override fun artistAlbums(artistId: String) = emptyList<CatalogAlbum>()

    override fun album(albumId: String): CatalogAlbumDetail = throw CatalogException("none")

    override fun artistPhoto(artistId: String): String? {
        asked += artistId
        if (artistId == "dz:500") throw CatalogException("busy")
        return photos[artistId]
    }
}

class ArtistPhotosTest {
    private val library = openMediaLibrary(null)

    private fun detail(artistId: String, name: String) = CatalogAlbumDetail(
        "dz:9", "Discovery", artistId, name, 2001, "https://covers/9",
        listOf(CatalogTrack("dz:11", "One More Time", 1, 1, 320_000, name)),
    )

    @Test
    fun an_artist_without_a_photo_shows_their_newest_album_cover() = runBlocking {
        val artist = MediaId("local:artist:a")
        library.upsert(Artist(artist, "A"), 0)
        library.upsert(Album(MediaId("local:album:old"), "Old", artist, "A", 1990, "file:/old"), 0)
        library.upsert(Album(MediaId("local:album:new"), "New", artist, "A", 2020, "file:/new"), 0)
        library.upsert(Artist(MediaId("local:artist:b"), "B"), 0)

        val shown = library.artists().first().associate { it.title to it.artworkUrl }

        assertEquals(mapOf("A" to "file:/new", "B" to null), shown)
    }

    @Test
    fun catalog_artists_get_a_photo_that_saving_their_albums_keeps() = runBlocking {
        library.saveCatalogAlbum(detail("dz:27", "Daft Punk"), 0)
        library.upsert(Artist(MediaId("local:artist:c"), "C"), 0)
        val catalog = PhotoCatalog(mapOf("dz:27" to "https://photos/27"))
        val scope = CoroutineScope(Dispatchers.Default)
        ArtistPhotos(library, catalog).follow(scope)

        val withPhoto = withTimeout(5_000) {
            library.artistsWithoutCovers().first { list -> list.any { it.artworkUrl != null } }
        }
        library.saveCatalogAlbum(detail("dz:27", "Daft Punk"), 1)
        scope.cancel()

        assertEquals("https://photos/27", withPhoto.single { it.title == "Daft Punk" }.artworkUrl)
        assertEquals("https://photos/27", library.artists().first().single { it.title == "Daft Punk" }.artworkUrl)
        assertEquals(listOf("dz:27"), catalog.asked)
    }

    @Test
    fun a_failed_lookup_leaves_the_album_cover() = runBlocking {
        library.saveCatalogAlbum(detail("dz:500", "Busy"), 0)
        val catalog = PhotoCatalog(emptyMap())
        val scope = CoroutineScope(Dispatchers.Default)
        ArtistPhotos(library, catalog).follow(scope)

        withTimeout(5_000) { while (catalog.asked.isEmpty()) delay(10) }
        scope.cancel()

        assertEquals("https://covers/9", library.artists().first().single().artworkUrl)
    }
}
