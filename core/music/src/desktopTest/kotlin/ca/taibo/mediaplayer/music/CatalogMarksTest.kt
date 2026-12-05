package ca.taibo.mediaplayer.music

import ca.taibo.mediaplayer.db.Finding
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.CatalogAlbum
import ca.taibo.mediaplayer.engine.CatalogArtist
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals

class CatalogMarksTest {
    private val library = openMediaLibrary(null)
    private val marks = CatalogMarks(library)

    private fun catalog(id: String, title: String) = CatalogAlbum(id, title, 1990, "Album", "")

    private fun save(album: Album, source: MediaSource?) {
        val track = Track(MediaId("${album.id.value}:t1"), "One", album.artistId, album.artistName, album.id, album.title)
        listOf(album, track).forEach { library.upsert(it, 1) }
        source?.let { library.addSource(track.id, StoredSource(it, 1, false, 1)) }
    }

    @Test
    fun albumsTheUserHasOrTheResolverMissedAreMarked() {
        val soda = Artist(MediaId("mb:artist:soda"), "Soda Stereo")
        library.upsert(soda, 1)
        // Streamed from the catalog, by the same id.
        save(Album(MediaId("mb:album:cancion"), "Canción Animal", soda.id, soda.title), MediaSource.TorrentFile("h", 0))
        // A local rip: another id, same artist and title.
        val local = Artist(MediaId("local:artist:1"), "Soda Stereo")
        library.upsert(local, 1)
        save(Album(MediaId("local:album:1"), "Signos", local.id, local.title), MediaSource.UserFile("/m/signos.flac"))
        // Opened once, never found.
        save(Album(MediaId("mb:album:doble"), "Doble Vida", soda.id, soda.title), null)
        library.saveFinding(MediaId("mb:album:doble"), Finding(found = false, infoHash = null, checkedAtMs = 1))
        // The search itself failed: nothing is known about the album.
        save(Album(MediaId("mb:album:nada"), "Nada Personal", soda.id, soda.title), null)
        library.saveFinding(MediaId("mb:album:nada"), Finding(found = false, infoHash = null, checkedAtMs = 1, searchFailed = true))

        val albums = listOf(
            catalog("cancion", "Canción Animal"),
            catalog("signos", "Signos"),
            catalog("doble", "Doble Vida"),
            catalog("nada", "Nada Personal"),
            catalog("dynamo", "Dynamo"),
        )
        assertEquals(
            mapOf("cancion" to CatalogMark.InLibrary, "signos" to CatalogMark.InLibrary, "doble" to CatalogMark.NotFound),
            marks.albums("Soda Stereo", albums),
        )
    }

    @Test
    fun artistsTheUserHasMusicByAreMarked() {
        val local = Artist(MediaId("local:artist:1"), "Soda Stereo")
        library.upsert(local, 1)
        save(Album(MediaId("local:album:1"), "Signos", local.id, local.title), MediaSource.UserFile("/m/signos.flac"))
        // Saved from the catalog but with nothing to play.
        val cerati = Artist(MediaId("dz:artist:9"), "Gustavo Cerati")
        library.upsert(cerati, 1)
        save(Album(MediaId("dz:album:5"), "Bocanada", cerati.id, cerati.title), null)

        val found = listOf(
            CatalogArtist("soda-mbid", "Soda Stereo", null, "AR"),
            CatalogArtist("dz:9", "Gustavo Cerati", null, "AR"),
            CatalogArtist("other", "Charly García", null, "AR"),
        )
        assertEquals(mapOf("soda-mbid" to CatalogMark.InLibrary), marks.artists(found))
    }
}
