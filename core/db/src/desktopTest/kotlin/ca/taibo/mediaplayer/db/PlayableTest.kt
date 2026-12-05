package ca.taibo.mediaplayer.db

import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayableTest {
    private val library = openMediaLibrary(null)

    private val soda = Artist(MediaId("mb:artist:soda"), "Soda Stereo")
    private val owned = Album(MediaId("mb:album:canción"), "Canción Animal", soda.id, soda.title, 1990)
    private val missing = Album(MediaId("mb:album:signos"), "Signos", soda.id, soda.title, 1986)
    private val suggested = Album(MediaId("mb:album:dynamo"), "Dynamo", soda.id, soda.title, 1992)

    private fun track(album: Album, n: Int, genre: String? = "Rock") = Track(
        MediaId("${album.id.value}:t$n"), "${album.title} $n", soda.id, soda.title, album.id, album.title,
        trackNumber = n, genre = genre,
    )

    private val ownedTrack = track(owned, 1)
    private val missingTrack = track(missing, 1)
    private val suggestedTrack = track(suggested, 1)

    private fun torrent(id: MediaId) =
        library.addSource(id, StoredSource(MediaSource.TorrentFile("hash", 0), 1, pinned = false, addedAtMs = 1))

    private fun suggestion(album: Album, state: SuggestionState = SuggestionState.Verified, checkedAt: Long = 100) = SuggestedAlbum(
        album.id, album.id.value.removePrefix("mb:album:"), SuggestionOrigin.Gap, soda.id, soda.title, "soda", album.title,
        album.year, "Album", "https://covers/x", 1.0, state, checkedAt, 1,
    )

    private fun seed() {
        // The suggestion row goes in first, as discovery does before saving the album.
        assertTrue(library.suggest(suggestion(suggested)))
        listOf(soda, owned, missing, suggested, ownedTrack, missingTrack, suggestedTrack).forEach { library.upsert(it, 1) }
        torrent(ownedTrack.id)
        torrent(suggestedTrack.id)
    }

    @Test
    fun browsingLeavesOutUnplayableAndSuggestedAlbums() = runBlocking {
        seed()
        assertEquals(listOf(owned), library.albums().first())
        assertEquals(listOf(owned), library.albumsBy(soda.id).first())
        assertEquals(listOf(ownedTrack), library.tracksBy(soda.id).first())
        assertEquals(listOf(ownedTrack), library.tracks().first())
        assertEquals(listOf(Genre("Rock", 1)), library.genres().first())
        assertEquals(listOf(ownedTrack), library.tracksIn("rock").first())
        assertEquals(listOf(ownedTrack), library.playableTracksOf(owned.id).first())
        assertTrue(library.playableTracksOf(suggested.id).first().isEmpty())
        assertTrue(library.hasPlayableTrack(owned.id))
        assertFalse(library.hasPlayableTrack(missing.id))
        assertFalse(library.hasPlayableTrack(suggested.id))
    }

    @Test
    fun anArtistKnownOnlyFromSuggestionsIsHidden() = runBlocking {
        val cerati = Artist(MediaId("mb:artist:cerati"), "Gustavo Cerati")
        val bocanada = Album(MediaId("mb:album:bocanada"), "Bocanada", cerati.id, cerati.title)
        val t = Track(MediaId("mb:track:b1"), "Puente", cerati.id, cerati.title, bocanada.id, bocanada.title)
        library.suggest(suggestion(bocanada))
        listOf(cerati, bocanada, t).forEach { library.upsert(it, 1) }
        torrent(t.id)
        assertTrue(library.artists().first().isEmpty())
        assertTrue(library.search("cerati", setOf(MediaKind.Music), playableOnly = true).isEmpty())
        assertEquals(3, library.search("cerati", setOf(MediaKind.Music)).size)
    }

    @Test
    fun playableSearchMatchesBrowsing() {
        seed()
        val found = library.search("soda", setOf(MediaKind.Music), playableOnly = true).map { it.id }.toSet()
        assertEquals(setOf(soda.id, owned.id, ownedTrack.id), found)
    }

    @Test
    fun withoutStreamsOnlyDeviceFilesCount() = runBlocking {
        seed()
        val local = Track(MediaId("local:track:1"), "Demo", soda.id, soda.title, null, null)
        library.upsert(local, 1)
        library.addSource(local.id, StoredSource(MediaSource.UserFile("/music/demo.mp3"), 1, pinned = false, addedAtMs = 1))
        library.recordPlay(ownedTrack.id, 5)
        library.recordPlay(local.id, 6)

        library.setStreams(false)
        assertTrue(library.albums().first().isEmpty())
        assertEquals(listOf(local), library.tracks().first())
        assertEquals(listOf(local.id), library.recentlyPlayed().map { it.id })
        assertEquals(listOf(soda), library.artistsWithoutCovers().first())

        library.setStreams(true)
        assertEquals(listOf(owned), library.albums().first())
        assertEquals(listOf(local.id, ownedTrack.id), library.recentlyPlayed().map { it.id })
    }

    @Test
    fun likedAndPlaylistTracksKeepUnplayableOnesUnlessAsked() = runBlocking {
        seed()
        library.setLiked(missingTrack.id, true, 1)
        library.setLiked(ownedTrack.id, true, 2)
        val list = library.createPlaylist("Mix", 1)
        library.addToPlaylist(list, listOf(missingTrack.id, ownedTrack.id))

        assertEquals(listOf(ownedTrack, missingTrack), library.likedTracks().first())
        assertEquals(listOf(ownedTrack), library.likedTracks(playableOnly = true).first())
        assertEquals(listOf(missingTrack, ownedTrack), library.playlistTracks(list).first())
        assertEquals(listOf(ownedTrack), library.playlistTracks(list, playableOnly = true).first())
        library.setStreams(false)
        assertTrue(library.likedTracks(playableOnly = true).first().isEmpty())
    }

    @Test
    fun playlistsCountTheSongsThatCanPlayNow() = runBlocking {
        seed()
        val list = library.createPlaylist("Mix", 1)
        library.addToPlaylist(list, listOf(missingTrack.id, ownedTrack.id))
        val empty = library.createPlaylist("Nothing", 1)
        library.addToPlaylist(empty, listOf(missingTrack.id))

        assertEquals(
            listOf(PlaylistSummary(list, "Mix", 2, 1), PlaylistSummary(empty, "Nothing", 1, 0)),
            library.playlists().first(),
        )
        library.setStreams(false)
        assertEquals(listOf(0L, 0L), library.playlists().first().map { it.playable })
    }

    @Test
    fun engagingMakesASuggestionTheUsers() = runBlocking {
        val ways: List<(MediaId) -> Unit> = listOf(
            { library.recordPlay(it, 10) },
            { library.setLiked(it, true, 10) },
            { library.addToPlaylist(library.createPlaylist("p", 1), listOf(it)) },
            { library.setPlaylistItems(library.createPlaylist("q", 1), listOf(it)) },
            { library.setKept(OfflineKey.album(suggested.id), true, 10) },
        )
        for (engage in ways) {
            seed()
            assertTrue(library.albums().first().none { it.id == suggested.id })
            engage(suggestedTrack.id)
            assertNull(library.suggestion(suggested.id))
            assertTrue(library.albums().first().any { it.id == suggested.id })
            library.remove(suggested.id)
            library.remove(suggestedTrack.id)
        }
    }

    @Test
    fun aSuggestionNeverHidesAnAlbumTheLibraryHas() {
        seed()
        assertFalse(library.suggest(suggestion(owned)))
        assertNull(library.suggestion(owned.id))
        // Unliking engages nothing.
        library.setLiked(suggestedTrack.id, false, 1)
        assertEquals(SuggestionState.Verified, library.suggestion(suggested.id)?.state)
    }

    @Test
    fun suggestedTorrentsAreNotKeptInUse() {
        seed()
        library.addSource(missingTrack.id, StoredSource(MediaSource.TorrentFile("other", 0), 1, pinned = false, addedAtMs = 1))
        assertEquals(setOf("hash", "other"), library.torrentsInUse())
        library.removeSource(ownedTrack.id, MediaSource.TorrentFile("hash", 0))
        assertEquals(setOf("other"), library.torrentsInUse())
    }

    @Test
    fun theRowShowsFreshVerifiedSuggestionsOnlyWhileStreaming() {
        seed()
        val old = Album(MediaId("mb:album:old"), "Old", soda.id, soda.title)
        library.suggest(suggestion(old, checkedAt = 10))
        library.upsert(old, 1)
        val searched = Album(MediaId("mb:album:s"), "Searched", soda.id, soda.title)
        library.suggest(suggestion(searched, SuggestionState.Searched))
        library.upsert(searched, 1)

        assertEquals(listOf(suggested.id), library.shownSuggestions(freshSinceMs = 50).map { it.albumId })
        library.setStreams(false)
        assertTrue(library.shownSuggestions(freshSinceMs = 50).isEmpty())
        library.addSource(suggestedTrack.id, StoredSource(MediaSource.CachedFile("/cache/d"), 1, pinned = false, addedAtMs = 1))
        assertEquals(listOf(suggested.id), library.shownSuggestions(freshSinceMs = 50).map { it.albumId })
    }

    @Test
    fun suggestionsMoveBetweenStatesAndCount() {
        library.suggest(suggestion(suggested, SuggestionState.Candidate))
        library.suggest(suggestion(missing, SuggestionState.Candidate))
        library.setSuggestionState(missing.id, SuggestionState.Missing, 7)
        assertEquals(7, library.suggestion(missing.id)?.checkedAtMs)
        assertEquals(mapOf(SuggestionState.Candidate to 1L, SuggestionState.Missing to 1L), library.suggestionCounts())
        assertEquals(listOf(suggested.id), library.suggestions(SuggestionState.Candidate).map { it.albumId })
    }

    @Test
    fun aSuggestedAlbumsCoverNeverBecomesTheArtistsTile() = runBlocking {
        library.suggest(suggestion(suggested))
        listOf(soda, owned, suggested.copy(artworkUrl = "https://covers/dynamo"), suggestedTrack.copy(artworkUrl = "https://covers/dynamo"), ownedTrack)
            .forEach { library.upsert(it, 1) }
        torrent(ownedTrack.id)
        assertNull(library.artists().first().single().artworkUrl)
        library.recordPlay(suggestedTrack.id, 1)
        assertEquals("https://covers/dynamo", library.artists().first().single().artworkUrl)
    }

    @Test
    fun listsReEmitWhenEngagingDeletesASuggestion() = runBlocking {
        seed()
        val seen = Channel<List<Album>>(Channel.UNLIMITED)
        val job = launch(Dispatchers.Default) { library.albums().collect { seen.send(it) } }
        assertEquals(listOf(owned), withTimeout(5_000) { seen.receive() })
        library.recordPlay(suggestedTrack.id, 1)
        withTimeout(5_000) {
            while (seen.receive().none { it.id == suggested.id }) Unit
        }
        job.cancel()
    }

    @Test
    fun aSuggestionRoundTripsEveryField() {
        val s = SuggestedAlbum(
            MediaId("dz:album:7"), "dz:7", SuggestionOrigin.Similar, soda.id, "Cerati", "mbid-1", "Bocanada", null, "EP",
            "https://covers/7", 0.25, SuggestionState.Searched, 42, 41,
        )
        assertTrue(library.suggest(s))
        assertEquals(s, library.suggestion(s.albumId))
        assertFalse(library.suggest(s.copy(score = 9.0)))
        assertEquals(0.25, library.suggestion(s.albumId)?.score)
    }

    @Test
    fun artistLinksRoundTrip() {
        assertNull(library.artistLink(soda.id))
        library.saveArtistLink(soda.id, ArtistLink("mbid", "dz:1", 3))
        assertEquals(ArtistLink("mbid", "dz:1", 3), library.artistLink(soda.id))
    }

    @Test
    fun signalsCountPerArtist() {
        seed()
        library.recordPlay(ownedTrack.id, 100)
        library.recordPlay(ownedTrack.id, 5)
        library.setLiked(ownedTrack.id, true, 1)
        library.setKept(OfflineKey.album(owned.id), true, 1)
        val signals = library.artistSignals(sinceMs = 50)
        assertEquals(listOf(100L), signals.playTimes[soda.id])
        assertEquals(1L, signals.likes[soda.id])
        assertEquals(1L, signals.keptAlbums[soda.id])
        assertEquals(listOf(soda.id to soda.title), library.ownedArtists())
        assertEquals(listOf<Pair<String?, String>>(soda.title to owned.title), library.ownedAlbums())
    }
}
