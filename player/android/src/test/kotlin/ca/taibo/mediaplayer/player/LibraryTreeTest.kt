package ca.taibo.mediaplayer.player

import androidx.media3.common.MediaItem
import ca.taibo.mediaplayer.db.MediaDatabase
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.SuggestedAlbum
import ca.taibo.mediaplayer.db.SuggestionOrigin
import ca.taibo.mediaplayer.db.SuggestionState
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Track
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LibraryTreeTest {
    private val library = MediaLibrary(MediaDatabase(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, Properties(), MediaDatabase.Schema)))
    private var resolved = 0
    private val queueItems = QueueItems({ resolved++; "/music/${it.id.value}" }, { null })
    private val tree = LibraryTree(library, queueItems)

    private val soda = Artist(MediaId("mb:artist:soda"), "Soda Stereo")
    private val cerati = Artist(MediaId("mb:artist:cerati"), "Gustavo Cerati")

    private fun album(id: String, title: String, artist: Artist = soda) = Album(MediaId("mb:album:$id"), title, artist.id, artist.title)

    private fun track(album: Album, n: Int, title: String) =
        Track(MediaId("${album.id.value}:t$n"), title, album.artistId, album.artistName, album.id, album.title, trackNumber = n)

    private val streamed = album("canción", "Canción Animal")
    private val cached = album("signos", "Signos")
    private val missing = album("doble", "Doble Vida")
    private val suggested = album("dynamo", "Dynamo")
    private val ceratiSuggested = album("bocanada", "Bocanada", cerati)

    private val streamedTrack = track(streamed, 1, "De Música Ligera")
    private val cachedTrack = track(cached, 1, "Persiana Americana")
    private val missingTrack = track(missing, 1, "En la Ciudad de la Furia")
    private val suggestedTrack = track(suggested, 1, "Primavera 0")
    private val ceratiTrack = track(ceratiSuggested, 1, "Puente")

    private fun source(track: Track, source: MediaSource) = library.addSource(track.id, StoredSource(source, 1, false, 1))

    private fun suggest(album: Album) = library.suggest(
        SuggestedAlbum(
            album.id, album.id.value.removePrefix("mb:album:"), SuggestionOrigin.Gap, soda.id, album.artistName!!, "x",
            album.title, null, "Album", "", 1.0, SuggestionState.Verified, 1, 1,
        ),
    )

    init {
        // Suggestions go in before their albums, as discovery saves them.
        suggest(suggested)
        suggest(ceratiSuggested)
        listOf(soda, cerati, streamed, cached, missing, suggested, ceratiSuggested).forEach { library.upsert(it, 1) }
        listOf(streamedTrack, cachedTrack, missingTrack, suggestedTrack, ceratiTrack).forEach { library.upsert(it, 1) }
        source(streamedTrack, MediaSource.TorrentFile("h1", 0))
        source(cachedTrack, MediaSource.CachedFile("/cache/signos.flac"))
        source(suggestedTrack, MediaSource.TorrentFile("h2", 0))
        source(ceratiTrack, MediaSource.TorrentFile("h3", 0))
    }

    private fun ids(items: List<MediaItem>) = items.map { it.mediaId }

    private fun albumNode(a: Album) = "album|${a.id.value}"

    private fun trackNode(container: String, t: Track) = "track|$container|${t.id.value}"

    @Test
    fun albumsListOnlyPlayableOnesAndMarkThemPlayable() = runBlocking {
        val albums = tree.children("albums")
        assertEquals(setOf(albumNode(cached), albumNode(streamed)), ids(albums).toSet())
        assertTrue(albums.all { it.mediaMetadata.isPlayable == true })
    }

    @Test
    fun anAlbumNodeIsPlayableOnlyWithAPlayableTrack() = runBlocking {
        assertEquals(true, tree.item(albumNode(streamed))?.mediaMetadata?.isPlayable)
        assertEquals(false, tree.item(albumNode(missing))?.mediaMetadata?.isPlayable)
        assertEquals(false, tree.item(albumNode(suggested))?.mediaMetadata?.isPlayable)
    }

    @Test
    fun artistsAndTheirPagesHideUnplayableAndSuggestedAlbums() = runBlocking {
        assertEquals(listOf("artist|${soda.id.value}"), ids(tree.children("artists")))
        assertEquals(
            setOf(albumNode(cached), albumNode(streamed)),
            ids(tree.children("artist|${soda.id.value}")).toSet(),
        )
    }

    @Test
    fun likedAndPlaylistsHideTracksThatCantPlay() = runBlocking {
        listOf(streamedTrack, missingTrack).forEach { library.setLiked(it.id, true, 1) }
        val list = library.createPlaylist("Mix", 1)
        library.addToPlaylist(list, listOf(missingTrack.id, cachedTrack.id))

        assertEquals(listOf(trackNode("liked", streamedTrack)), ids(tree.children("liked")))
        assertEquals(listOf(trackNode("playlist|$list", cachedTrack)), ids(tree.children("playlist|$list")))
    }

    @Test
    fun playlistsWithNothingToPlayStayOutOfTheCar() = runBlocking {
        assertEquals(emptyList<String>(), ids(tree.children("playlists")))
        library.setLiked(missingTrack.id, true, 1)
        val dead = library.createPlaylist("Dead", 1)
        library.addToPlaylist(dead, listOf(missingTrack.id))
        assertEquals(emptyList<String>(), ids(tree.children("playlists")))

        library.setLiked(streamedTrack.id, true, 2)
        val mix = library.createPlaylist("Mix", 1)
        library.addToPlaylist(mix, listOf(missingTrack.id, cachedTrack.id))
        assertEquals(listOf("liked", "playlist|$mix"), ids(tree.children("playlists")))

        library.setStreams(false)
        assertEquals(listOf("playlist|$mix"), ids(tree.children("playlists")))
    }

    @Test
    fun anArtistsLooseSongsShowBesideTheirAlbums() = runBlocking {
        val loner = Artist(MediaId("local:artist:loner"), "Fito Páez")
        val single = Track(MediaId("local:track:fito"), "Mariposa Tecknicolor", loner.id, loner.title, null, null)
        library.upsert(loner, 1)
        library.upsert(single, 1)
        library.addSource(single.id, StoredSource(MediaSource.UserFile("/music/fito.mp3"), 1, false, 1))
        val node = "artist|${loner.id.value}"

        assertEquals(listOf(trackNode(node, single)), ids(tree.children(node)))
        assertEquals(listOf(single), queued(MediaItem.Builder().setMediaId(trackNode(node, single)).build()))
        // Soda's songs all sit on its albums, so only the albums list.
        assertEquals(setOf(albumNode(cached), albumNode(streamed)), ids(tree.children("artist|${soda.id.value}")).toSet())
    }

    @Test
    fun searchAndVoiceSearchFindOnlyWhatPlays() = runBlocking {
        assertEquals(listOf(trackNode("single", streamedTrack)), ids(tree.search("ligera")))
        assertTrue(tree.search("furia").isEmpty())
        assertTrue(tree.search("dynamo").isEmpty())
        assertTrue(tree.search("cerati").isEmpty())

        assertEquals(listOf(streamedTrack), queued(voice("ligera")))
        assertTrue(queued(voice("furia")).isEmpty())
        assertTrue(queued(voice("primavera")).isEmpty())
    }

    @Test
    fun withoutStreamsOnlyFilesOnTheDeviceAreListed() = runBlocking {
        library.setStreams(false)
        assertEquals(listOf(albumNode(cached)), ids(tree.children("albums")))
        assertEquals(listOf(albumNode(cached)), ids(tree.children("artist|${soda.id.value}")))
        assertEquals(false, tree.item(albumNode(streamed))?.mediaMetadata?.isPlayable)
        assertTrue(tree.search("ligera").isEmpty())
        val artist = MediaItem.Builder().setMediaId("artist|${soda.id.value}").build()
        assertEquals(listOf(cachedTrack), queued(artist))
    }

    @Test
    fun theCarsQueueResolvesTracksOnlyAsTheyPlay() = runBlocking {
        val album = MediaItem.Builder().setMediaId(albumNode(streamed)).build()
        val (items, start) = tree.playable(listOf(album))
        assertEquals(listOf(streamedTrack), items.mapNotNull { queueItems.entry(it.mediaId)?.track })
        assertEquals(0, start)
        assertEquals(0, resolved)
        // The app's own queue still resolves at once.
        queueItems.items(listOf(cachedTrack))
        assertEquals(1, resolved)
    }

    @Test
    fun aTrackWithNothingToPlayStaysOutOfALazyQueue() {
        val picky = QueueItems({ "/x" }, { null }, available = { it.id != missingTrack.id })
        val items = picky.items(listOf(cachedTrack, missingTrack), lazy = true)
        assertEquals(listOf(cachedTrack), items.mapNotNull { picky.entry(it.mediaId)?.track })
        assertFalse(items.isEmpty())
    }

    private fun voice(query: String) = MediaItem.Builder()
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery(query).build())
        .build()

    @Test
    fun videosStayOutOfTheCar() = runBlocking {
        val movie = Movie(MediaId("local:movie:1"), "Soda Stereo: El Último Concierto")
        library.upsert(movie, 1)
        library.addSource(movie.id, StoredSource(MediaSource.UserFile("/videos/concierto.mkv"), 1, false, 1))
        library.recordPlay(movie.id, 5)
        library.recordPlay(cachedTrack.id, 4)

        assertEquals(listOf(trackNode("recent", cachedTrack)), ids(tree.children("recent")))
        assertTrue(ids(tree.search("soda")).none { "local:movie" in it })
    }

    private suspend fun queued(request: MediaItem): List<Track> =
        tree.playable(listOf(request)).first.mapNotNull { queueItems.entry(it.mediaId)?.track }
}
