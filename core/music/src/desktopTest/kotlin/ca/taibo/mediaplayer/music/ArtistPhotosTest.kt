package ca.taibo.mediaplayer.music

import ca.taibo.mediaplayer.db.StoredSource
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
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.streaming.CatalogIds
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

    // Only artists with something to play are listed.
    private fun playable(id: MediaId) =
        library.addSource(id, StoredSource(MediaSource.UserFile("/x/${id.value}"), null, pinned = false, 0))

    private fun track(id: String, artist: MediaId, album: MediaId? = null) {
        library.upsert(Track(MediaId(id), id, artist, null, album, null), 0)
        playable(MediaId(id))
    }

    private fun saveAlbum(artistId: String, name: String, nowMs: Long = 0) {
        library.saveCatalogAlbum(detail(artistId, name), nowMs)
        playable(CatalogIds.track("dz:9", "dz:11"))
    }

    @Test
    fun an_artist_without_a_photo_shows_their_newest_album_cover() = runBlocking {
        val artist = MediaId("local:artist:a")
        library.upsert(Artist(artist, "A"), 0)
        library.upsert(Album(MediaId("local:album:old"), "Old", artist, "A", 1990, "file:/old"), 0)
        library.upsert(Album(MediaId("local:album:new"), "New", artist, "A", 2020, "file:/new"), 0)
        library.upsert(Artist(MediaId("local:artist:b"), "B"), 0)
        track("local:track:a", artist, MediaId("local:album:old"))
        track("local:track:b", MediaId("local:artist:b"))

        val shown = library.artists().first().associate { it.title to it.artworkUrl }

        assertEquals(mapOf("A" to "file:/new", "B" to null), shown)
    }

    @Test
    fun catalog_artists_get_a_photo_that_saving_their_albums_keeps() = runBlocking {
        saveAlbum("dz:27", "Daft Punk")
        library.upsert(Artist(MediaId("local:artist:c"), "C"), 0)
        track("local:track:c", MediaId("local:artist:c"))
        val catalog = PhotoCatalog(mapOf("dz:27" to "https://photos/27"))
        val scope = CoroutineScope(Dispatchers.Default)
        ArtistPhotos(library, catalog).follow(scope)

        val withPhoto = withTimeout(5_000) {
            library.artistsWithoutCovers().first { list -> list.any { it.artworkUrl != null } }
        }
        saveAlbum("dz:27", "Daft Punk", nowMs = 1)
        scope.cancel()

        assertEquals("https://photos/27", withPhoto.single { it.title == "Daft Punk" }.artworkUrl)
        assertEquals("https://photos/27", library.artists().first().single { it.title == "Daft Punk" }.artworkUrl)
        assertEquals(listOf("dz:27"), catalog.asked)
    }

    @Test
    fun a_failed_lookup_leaves_the_album_cover() = runBlocking {
        saveAlbum("dz:500", "Busy")
        val catalog = PhotoCatalog(emptyMap())
        val scope = CoroutineScope(Dispatchers.Default)
        ArtistPhotos(library, catalog).follow(scope)

        withTimeout(5_000) { while (catalog.asked.isEmpty()) delay(10) }
        scope.cancel()

        assertEquals("https://covers/9", library.artists().first().single().artworkUrl)
    }
}
