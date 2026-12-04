package ca.taibo.mediaplayer.db

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Podcast
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.model.Season
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.model.VideoQuality
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaLibraryTest {
    private val library = openMediaLibrary(null)
    private val beatles = Artist(MediaId("mb:beatles"), "The Beatles")
    private val abbeyRoad = Album(MediaId("mb:abbey"), "Abbey Road", beatles.id, beatles.title, 1969)

    private fun track(n: Int, title: String) =
        Track(MediaId("mb:t$n"), title, beatles.id, beatles.title, abbeyRoad.id, abbeyRoad.title, trackNumber = n)

    @Test
    fun itemsRoundTripWithTheirChildrenInOrder() {
        library.upsert(beatles, 1)
        library.upsert(abbeyRoad, 1)
        library.upsert(track(2, "Something"), 1)
        library.upsert(track(1, "Come Together"), 1)

        assertEquals(abbeyRoad, library.item(abbeyRoad.id))
        assertEquals(listOf("Come Together", "Something"), library.children(abbeyRoad.id).map { it.title })
    }

    @Test
    fun searchMatchesWordPrefixesAndFollowsRenames() {
        library.upsert(beatles, 1)
        library.upsert(track(1, "Come Together"), 1)
        library.upsert(Movie(MediaId("tmdb:movie:1"), "Together Again"), 1)

        assertEquals(listOf("Come Together"), library.search("beat tog", setOf(MediaKind.Music)).map { it.title })
        assertEquals(2, library.search("together").size)

        library.upsert(track(1, "Here Comes the Sun"), 2)
        assertTrue(library.search("come together", setOf(MediaKind.Music)).isEmpty())
        assertEquals(1, library.search("sun").size)
    }

    @Test
    fun searchIgnoresFtsSyntax() {
        library.upsert(beatles, 1)
        assertEquals(listOf(beatles), library.search("\"Beat* ("))
        assertTrue(library.search("  -*- ").isEmpty())
        assertTrue(library.search("beatles OR NEAR").isEmpty())
    }

    @Test
    fun removedItemsLeaveSearch() {
        library.upsert(beatles, 1)
        library.remove(beatles.id)
        assertNull(library.item(beatles.id))
        assertTrue(library.search("beatles").isEmpty())
    }

    @Test
    fun showsAndBooksKeepTheirStructure() {
        val show = Show(MediaId("tmdb:tv:1"), "Severance", 2022)
        library.upsert(show, 1)
        library.upsert(Episode(MediaId("tmdb:ep:2"), "Half Loop", show.id, 1, 2), 1)
        library.upsert(Episode(MediaId("tmdb:ep:1"), "Good News About Hell", show.id, 1, 1), 1)
        val book = Book(MediaId("ol:dune"), "Dune", "Frank Herbert", listOf(Chapter("One", 0), Chapter("Two", 60_000)))
        library.upsert(book, 1)

        assertEquals(listOf(1, 2), library.children(show.id).map { (it as Episode).episodeNumber })
        assertEquals(book, library.item(book.id))
        assertEquals(listOf(book), library.search("herbert", setOf(MediaKind.Audiobook)))
    }

    @Test
    fun progressHistoryAndSources() {
        val movie = Movie(MediaId("tmdb:movie:1"), "Sintel")
        val song = track(1, "Come Together")
        library.upsert(movie, 1)
        library.upsert(song, 1)
        library.addSource(song.id, StoredSource(MediaSource.UserFile("/music/1.mp3"), 1, pinned = false, addedAtMs = 1))
        library.saveProgress(movie.id, PlaybackProgress(60_000, 888_000, played = false, updatedAtMs = 10))
        library.recordPlay(movie.id, 10)
        library.recordPlay(song.id, 20)

        assertEquals(PlaybackProgress(60_000, 888_000, false, 10), library.progress(movie.id))
        assertEquals(listOf(movie), library.inProgress())
        assertEquals(listOf(song.id), library.recentlyPlayed().map { it.id })

        val torrent = StoredSource(MediaSource.TorrentFile("08ada5a7", 3), 1_000, pinned = false, addedAtMs = 5)
        library.addSource(movie.id, torrent)
        assertEquals(listOf(torrent), library.sources(movie.id))
        library.removeSource(movie.id, torrent.source)
        assertTrue(library.sources(movie.id).isEmpty())
    }

    @Test
    fun browsingAndHistoryHideWhatHasNoSource() = runBlocking {
        val found = track(1, "Come Together")
        val missing = track(2, "Something")
        val unfound = Artist(MediaId("mb:dread"), "Dread Mar I")
        val unfoundAlbum = Album(MediaId("mb:dread:album"), "Transparente", unfound.id, unfound.title)
        val unfoundTrack = Track(MediaId("mb:dread:t1"), "Tú sin mí", unfound.id, unfound.title, unfoundAlbum.id, unfoundAlbum.title)
        listOf(beatles, abbeyRoad, found, missing, unfound, unfoundAlbum, unfoundTrack).forEach { library.upsert(it, 1) }
        library.addSource(found.id, StoredSource(MediaSource.TorrentFile("08ada5a7", 0), 1, pinned = false, addedAtMs = 1))
        listOf(found, missing, unfoundTrack).forEach { library.recordPlay(it.id, 1) }

        assertEquals(listOf(beatles), library.artists().first())
        assertEquals(listOf(abbeyRoad), library.albums().first())
        assertEquals(listOf(found), library.tracks().first())
        assertEquals(listOf(found.id), library.recentlyPlayed().map { it.id })
        assertEquals(listOf(found.id), library.mostPlayed(MediaKind.Music).first().map { it.id })
    }

    @Test
    fun videoQualityAndShowTitleRoundTrip() {
        val movie = Movie(MediaId("local:movie:1"), "Dune", 2021, quality = VideoQuality(2160, hdr = true, codec = "hevc"))
        val show = Show(MediaId("local:show:1"), "Severance")
        val episode = Episode(MediaId("local:ep:1"), "Good News", show.id, 1, 1, showTitle = "Severance", quality = VideoQuality(1080))
        listOf(movie, show, episode).forEach { library.upsert(it, 1) }
        assertEquals(movie, library.item(movie.id))
        assertEquals(episode, library.item(episode.id))
    }

    @Test
    fun videoRowsListMoviesShowsSeasonsAndEpisodes() = runBlocking {
        val matrix = Movie(MediaId("local:movie:matrix"), "The Matrix", 1999)
        val arrival = Movie(MediaId("local:movie:arrival"), "Arrival", 2016)
        val show = Show(MediaId("local:show:bb"), "Breaking Bad")
        val s1 = Season(MediaId("local:season:bb:1"), show.id, 1)
        val s2 = Season(MediaId("local:season:bb:2"), show.id, 2)
        val e2 = Episode(MediaId("local:ep:bb:1:2"), "Cat's in the Bag", show.id, 1, 2)
        val e1 = Episode(MediaId("local:ep:bb:1:1"), "Pilot", show.id, 1, 1)
        val e21 = Episode(MediaId("local:ep:bb:2:1"), "Seven Thirty-Seven", show.id, 2, 1)
        library.upsert(matrix, 1)
        library.upsert(show, 2)
        listOf(s2, s1, e2, e1).forEach { library.upsert(it, 2) }
        library.upsert(arrival, 3)
        library.upsert(e21, 4)

        assertEquals(listOf(arrival, matrix), library.movies().first())
        assertEquals(listOf(show), library.shows().first())
        assertEquals(listOf(show.id, arrival.id, matrix.id), library.recentlyAddedVideos().first().map { it.id })
        assertEquals(listOf(1, 2), library.seasonsOf(show.id).first().map { it.number })
        assertEquals(listOf(e1, e2), library.episodesOf(show.id, 1).first())
        assertEquals(listOf(e1, e2, e21), library.episodesOf(show.id).first())
    }

    @Test
    fun aMatchSurvivesRescansAndTheFrameStays() {
        val file = Movie(MediaId("local:movie:matrix"), "The Matrix", 1999, artworkUrl = "file:///frames/matrix.jpg")
        library.upsert(file, 1)
        assertEquals(listOf(file.id), library.videosToMatch(0).map { it.id })

        library.saveVideoMatch(
            file.id,
            VideoMatch(603, "The Matrix", 1999, "A hacker learns the truth.", "https://p/m.jpg", "https://b/m.jpg", listOf("Keanu Reeves", "Carrie-Anne Moss")),
            atMs = 5,
        )
        library.upsert(file.copy(title = "the matrix 1080p", year = null), 6)
        val matched = library.item(file.id) as Movie
        assertEquals("The Matrix", matched.title)
        assertEquals(1999, matched.year)
        assertEquals("A hacker learns the truth.", matched.overview)
        assertEquals("https://p/m.jpg", matched.posterUrl)
        assertEquals("file:///frames/matrix.jpg", matched.artworkUrl)
        assertEquals(listOf("Keanu Reeves", "Carrie-Anne Moss"), matched.cast)
        assertEquals(603L, matched.tmdbId)
        assertTrue(library.videosToMatch(100).isEmpty())
    }

    @Test
    fun missesAreTriedAgainOnlyOnceOld() {
        val movie = Movie(MediaId("local:movie:x"), "Home Video")
        library.upsert(movie, 1)
        library.saveNoVideoMatch(movie.id, atMs = 50)
        assertTrue(library.videosToMatch(retryBeforeMs = 50).isEmpty())
        assertEquals(listOf(movie.id), library.videosToMatch(retryBeforeMs = 51).map { it.id })
    }

    @Test
    fun showsMatchedToOneTmdbShowListOnce() = runBlocking {
        val dated = Show(MediaId("local:show:a"), "Doctor Who", 2005)
        val bare = Show(MediaId("local:show:b"), "Doctor Who")
        val classic = Show(MediaId("local:show:c"), "Doctor Who", 1963)
        val a1 = Episode(MediaId("local:ep:a1"), "Rose", dated.id, 1, 1)
        val b2 = Episode(MediaId("local:ep:b2"), "The End of the World", bare.id, 1, 2)
        val b21 = Episode(MediaId("local:ep:b21"), "New Earth", bare.id, 2, 1)
        val c1 = Episode(MediaId("local:ep:c1"), "An Unearthly Child", classic.id, 1, 1)
        listOf(dated, bare, classic, a1, b2, b21, c1).forEach { library.upsert(it, 1) }
        listOf(Season(MediaId("local:season:a1"), dated.id, 1), Season(MediaId("local:season:b1"), bare.id, 1), Season(MediaId("local:season:b2"), bare.id, 2))
            .forEach { library.upsert(it, 1) }
        assertEquals(3, library.shows().first().size)

        library.saveVideoMatch(dated.id, VideoMatch(57243, "Doctor Who", 2005), 2)
        library.saveVideoMatch(bare.id, VideoMatch(57243, "Doctor Who", 2005), 2)
        library.saveVideoMatch(classic.id, VideoMatch(121, "Doctor Who", 1963), 2)

        assertEquals(listOf(dated.id, classic.id), library.shows().first().map { it.id }.sortedBy { it.value })
        for (id in listOf(dated.id, bare.id)) {
            assertEquals(listOf(1, 2), library.seasonsOf(id).first().map { it.number })
            assertEquals(listOf(a1.id, b2.id), library.episodesOf(id, 1).first().map { it.id })
            assertEquals(listOf(a1.id, b2.id, b21.id), library.episodesOf(id).first().map { it.id })
        }
        assertEquals(listOf(c1.id), library.episodesOf(classic.id).first().map { it.id })
        assertEquals(2, library.recentlyAddedVideos().first().size)
        assertEquals(2, library.unwatchedVideos().first().size)
        assertEquals(2, library.search("doctor", setOf(MediaKind.Video)).count { it is Show })
        assertEquals(setOf(a1.id, b2.id, b21.id, c1.id), library.episodesToMatch(0).map { it.id }.toSet())
    }

    @Test
    fun aShowNamedWithoutAYearJoinsTheOneDatedShowOfThatTitle() = runBlocking {
        val dated = Show(MediaId("local:show:dated"), "Severance", 2022)
        val bare = Show(MediaId("local:show:bare"), "severance")
        val e1 = Episode(MediaId("local:ep:1"), "Good News About Hell", dated.id, 1, 1)
        val e2 = Episode(MediaId("local:ep:2"), "Half Loop", bare.id, 1, 2)
        listOf(dated, bare, e1, e2).forEach { library.upsert(it, 1) }

        assertEquals(listOf(dated.id), library.shows().first().map { it.id })
        assertEquals(listOf(e1.id, e2.id), library.episodesOf(bare.id).first().map { it.id })

        // With two dated shows of that title, the bare one can't tell which, so all three list.
        library.upsert(Show(MediaId("local:show:other"), "Severance", 1999), 2)
        assertEquals(3, library.shows().first().size)
    }

    @Test
    fun continueWatchingAndUnwatchedFollowProgress() = runBlocking {
        val movie = Movie(MediaId("local:movie:1"), "Sintel", durationMs = 888_000)
        val show = Show(MediaId("local:show:1"), "Severance")
        val e1 = Episode(MediaId("local:ep:1"), "One", show.id, 1, 1, durationMs = 3_000_000)
        val song = track(1, "Come Together")
        listOf(movie, show, e1, song).forEach { library.upsert(it, 1) }
        library.saveProgress(song.id, PlaybackProgress(10_000, 200_000, played = false, updatedAtMs = 30))
        library.saveProgress(movie.id, PlaybackProgress(60_000, 888_000, played = false, updatedAtMs = 10))
        library.saveProgress(e1.id, PlaybackProgress(60_000, 3_000_000, played = false, updatedAtMs = 20))

        assertEquals(listOf(e1.id, movie.id), library.continueWatching().first().map { it.id })
        assertEquals(listOf(show.id, movie.id), library.unwatchedVideos().first().map { it.id })

        library.setPlayed(e1.id, played = true, nowMs = 40)
        assertEquals(listOf(movie.id), library.continueWatching().first().map { it.id })
        assertEquals(listOf(movie.id), library.unwatchedVideos().first().map { it.id })
        assertEquals(PlaybackProgress(0, 3_000_000, played = true, updatedAtMs = 40), library.progress(e1.id))
        assertEquals(setOf(movie.id, e1.id), library.videoProgress().first().keys)

        library.setPlayed(e1.id, played = false, nowMs = 50)
        assertEquals(PlaybackProgress(0, 3_000_000, played = false, updatedAtMs = 50), library.progress(e1.id))
        assertEquals(listOf(movie.id), library.continueWatching().first().map { it.id })
    }

    @Test
    fun subtitlesRoundTripAndAreReplacedAsAGroup() {
        val movie = Movie(MediaId("local:movie:1"), "Clip")
        library.upsert(movie, 1)
        val file = StoredSource(MediaSource.UserFile("/videos/clip.mkv"), 10, pinned = false, addedAtMs = 1)
        library.addSource(movie.id, file)
        library.setSubtitles(movie.id, listOf("/videos/clip.en.srt", "/videos/clip.srt"), 2)

        val subtitles = library.sources(movie.id).map { it.source }.filterIsInstance<MediaSource.Subtitle>()
        assertEquals(listOf("en", null), subtitles.sortedBy { it.path }.map { it.language })

        library.setSubtitles(movie.id, listOf("/videos/clip.es.srt"), 3)
        assertEquals(
            setOf(file.source, MediaSource.Subtitle("/videos/clip.es.srt", "es")),
            library.sources(movie.id).map { it.source }.toSet(),
        )
    }

    @Test
    fun downloadedSubtitlesOutliveTheSidecarRefresh() {
        val movie = Movie(MediaId("local:movie:1"), "Clip")
        library.upsert(movie, 1)
        val online = MediaSource.Subtitle("/data/subtitles/ab/65509.en.srt", "en", online = true)
        library.addSource(movie.id, StoredSource(online, null, pinned = false, addedAtMs = 1))
        library.setSubtitles(movie.id, listOf("/videos/clip.es.srt"), 2)
        library.setSubtitles(movie.id, emptyList(), 3)
        assertEquals(listOf(online), library.sources(movie.id).map { it.source })
    }

    @Test
    fun musicListsLeaveVideosOut() = runBlocking {
        val song = track(1, "Come Together")
        val movie = Movie(MediaId("local:movie:1"), "Yellow Submarine")
        val show = Show(MediaId("local:show:1"), "The Beatles Anthology")
        val episode = Episode(MediaId("local:ep:1"), "Part 1", show.id, 1, 1)
        listOf(beatles, abbeyRoad, song, movie, show, episode).forEach { library.upsert(it, 1) }
        listOf(song, movie, episode).forEach {
            library.addSource(it.id, StoredSource(MediaSource.UserFile("/${it.id.value}"), 1, pinned = false, addedAtMs = 1))
        }
        library.recordPlay(song.id, 1)
        library.recordPlay(movie.id, 2)
        library.recordPlay(episode.id, 3)

        assertEquals(listOf(song.id), library.recentlyPlayed().map { it.id })
        assertEquals(listOf(song.id), library.recentlyPlayedFlow().first().map { it.id })
        assertEquals(listOf(song.id), library.mostPlayed(MediaKind.Music).first().map { it.id })
        assertEquals(listOf(song), library.tracks().first())
        assertEquals(listOf(abbeyRoad), library.albums().first())
        assertEquals(listOf(beatles), library.artists().first())
        assertTrue(library.search("beatles", setOf(MediaKind.Music)).none { it is Show || it is Episode })
    }

    @Test
    fun leadingArticlesDontDecideTheSortOrder() {
        assertEquals("beatles", MediaLibrary.sortTitle("The Beatles"))
        assertEquals("the", MediaLibrary.sortTitle("The"))
    }
}

class SavedQueueTest {
    private val library = openMediaLibrary(null)
    private fun track(n: Int) = Track(MediaId("local:track:$n"), "T$n", null, null, null, null)

    @Test
    fun queueRoundTripsAndSkipsRemovedTracks() {
        (1..3).forEach { library.upsert(track(it), 1) }
        library.saveQueue(listOf(track(1).id, track(2).id, track(3).id), SavedPosition(2, 42_000, true, "All"))
        assertEquals(SavedQueue(listOf(track(1), track(2), track(3)), SavedPosition(2, 42_000, true, "All")), library.savedQueue())

        library.remove(track(2).id)
        assertEquals(SavedQueue(listOf(track(1), track(3)), SavedPosition(1, 42_000, true, "All")), library.savedQueue())

        library.remove(track(3).id)
        val left = library.savedQueue()
        assertEquals(listOf(track(1)), left?.tracks)
        assertEquals(0L, left?.position?.positionMs)
    }

    @Test
    fun nothingSavedMeansNull() {
        assertNull(library.savedQueue())
    }
}

class FolderTest {
    private val library = openMediaLibrary(null)

    // Folders overlap here when one is a prefix of the other; the real rules live in core/library.
    private val prefix: (String, String) -> Boolean = { a, b -> a.startsWith(b) || b.startsWith(a) }

    @Test
    fun foldersKeepTheirKind() = runBlocking {
        assertEquals(AddFolderResult.Added, library.addFolder("/music", FolderKind.Music, 1, prefix))
        assertEquals(AddFolderResult.Added, library.addFolder("/videos", FolderKind.Watch, 2, prefix))

        val expected = listOf(LibraryFolder("/music", FolderKind.Music), LibraryFolder("/videos", FolderKind.Watch))
        assertEquals(expected, library.folderList())
        assertEquals(expected, library.folders().first())
    }

    @Test
    fun anOverlappingFolderIsRefusedInEitherKind() {
        library.addFolder("/media/music", FolderKind.Music, 1, prefix)

        assertEquals(
            AddFolderResult.Overlaps("/media/music", FolderKind.Music),
            library.addFolder("/media/music/rock", FolderKind.Watch, 2, prefix),
        )
        assertEquals(
            AddFolderResult.Overlaps("/media/music", FolderKind.Music),
            library.addFolder("/media", FolderKind.Music, 2, prefix),
        )
        assertEquals(listOf(LibraryFolder("/media/music", FolderKind.Music)), library.folderList())
    }

    @Test
    fun theSameFolderInTheOtherKindIsRefusedEvenWhenThePredicateSaysNo() {
        library.addFolder("/media", FolderKind.Music, 1) { _, _ -> false }

        assertEquals(
            AddFolderResult.Overlaps("/media", FolderKind.Music),
            library.addFolder("/media", FolderKind.Watch, 2) { _, _ -> false },
        )
        assertEquals(listOf(LibraryFolder("/media", FolderKind.Music)), library.folderList())
    }

    @Test
    fun removingAFolderForgetsWhatWasScannedFromIt() {
        library.addFolder("/music", FolderKind.Music, 1, prefix)
        library.saveScannedFile("/music", ScannedFile("/music/a.mp3", 1, 1, MediaId("local:track:a")))

        library.removeFolder("/music")

        assertTrue(library.folderList().isEmpty())
        assertTrue(library.scannedFiles("/music").isEmpty())
    }
}

class BookLibraryTest {
    private val library = openMediaLibrary(null)
    private val book = Book(
        MediaId("local:book:1"), "Dune", "Frank Herbert", listOf(Chapter("One", 0), Chapter("Two", 25_000)), 40_000,
    )

    private fun part(n: Int) =
        BookPart(MediaId("local:part:$n"), "Dune $n", book.id, book.title, book.author, n, 20_000)

    private fun scan() {
        library.upsert(book, 1)
        listOf(part(1), part(0)).forEach { library.upsert(it, 1) }
        listOf(0, 1).forEach {
            library.saveScannedFile("/books", ScannedFile("/books/dune/$it.mp3", 1, 1, part(it).id))
        }
    }

    @Test
    fun partsComeBackInOrderAndStayOutOfLists() = runBlocking {
        scan()
        assertEquals(listOf(part(0), part(1)), library.children(book.id))
        assertEquals(book, library.item(book.id))
        assertEquals(listOf(book.id), library.search("dune").map { it.id })
        library.recordPlay(book.id, 5)
        assertEquals(listOf(book.id), library.recentlyPlayed().map { it.id })
        assertEquals(listOf(book.id), library.mostPlayed(MediaKind.Audiobook).first().map { it.id })
    }

    @Test
    fun bookListsSkipChaptersAndCarryProgress() = runBlocking {
        scan()
        library.saveProgress(book.id, PlaybackProgress(30_000, 40_000, false, 10))
        val rows = library.books().first()
        assertEquals(listOf(book.copy(chapters = emptyList())), rows.map { it.book })
        assertEquals(30_000, rows.single().progress?.positionMs)
        assertEquals(listOf(book.copy(chapters = emptyList())), library.continueListening().first())
    }

    @Test
    fun aRescanKeepsTheStoredCoverAndOverview() {
        library.upsert(book.copy(artworkUrl = "https://covers/dune.jpg", overview = "Spice."), 1)
        library.upsert(book.copy(chapters = listOf(Chapter("Only", 0))), 2)
        val stored = library.item(book.id) as Book
        assertEquals("https://covers/dune.jpg", stored.artworkUrl)
        assertEquals("Spice.", stored.overview)
        assertEquals(listOf(Chapter("Only", 0)), stored.chapters)
    }

    @Test
    fun removingTheFolderRemovesItsBooksButNotOthers() {
        val other = Book(MediaId("ol:other"), "Other", null, listOf(Chapter("One", 0)))
        library.upsert(other, 1)
        library.addFolder("/books", ca.taibo.mediaplayer.model.FolderKind.Listen, 1) { _, _ -> false }
        scan()
        library.removeFolder("/books")
        assertNull(library.item(book.id))
        assertNull(library.item(part(0).id))
        assertTrue(library.children(book.id).isEmpty())
        assertEquals(other, library.item(other.id))
    }
}

class FolderKindMigrationTest {
    @Test
    fun listenMigrationKeepsMusicAndWatchFolders() {
        val snapshot = File("src/commonMain/sqldelight/databases/8.db")
        val copy = File.createTempFile("schema8", ".db").also { it.deleteOnExit() }
        snapshot.copyTo(copy, overwrite = true)
        val driver = JdbcSqliteDriver("jdbc:sqlite:${copy.absolutePath}", Properties())
        listOf(
            "INSERT INTO folder(uri, kind, added_at) VALUES ('/music', 'music', 1)",
            "INSERT INTO folder(uri, kind, added_at) VALUES ('/videos', 'watch', 2)",
            "INSERT INTO scanned_file(uri, folder_uri, size_bytes, modified_at, track_id) VALUES ('/music/a.mp3', '/music', 1, 1, 'local:track:a')",
        ).forEach { driver.execute(null, it, 0) }

        MediaDatabase.Schema.migrate(driver, 8, 9)

        fun count(sql: String): Long =
            driver.executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0)!! else -1L) }, 0).value

        assertEquals(1, count("SELECT count(*) FROM folder WHERE uri = '/music' AND kind = 'music' AND added_at = 1"))
        assertEquals(1, count("SELECT count(*) FROM folder WHERE uri = '/videos' AND kind = 'watch' AND added_at = 2"))
        assertEquals(1, count("SELECT count(*) FROM scanned_file"))
        driver.execute(null, "INSERT INTO folder(uri, kind, added_at) VALUES ('/books', 'listen', 3)", 0)
        assertEquals(1, count("SELECT count(*) FROM folder WHERE kind = 'listen'"))
        driver.close()
        val library = MediaLibrary(MediaDatabase(JdbcSqliteDriver("jdbc:sqlite:${copy.absolutePath}", Properties())))
        assertEquals(FolderKind.Listen, library.folderList().first { it.uri == "/books" }.kind)
    }


    @Test
    fun migrationDropsFoldersAndLocalItems() {
        val snapshot = File("src/commonMain/sqldelight/databases/6.db")
        val copy = File.createTempFile("schema6", ".db").also { it.deleteOnExit() }
        snapshot.copyTo(copy, overwrite = true)
        val driver = JdbcSqliteDriver("jdbc:sqlite:${copy.absolutePath}", Properties())
        listOf(
            "INSERT INTO folder(uri, added_at) VALUES ('/music', 1)",
            "INSERT INTO scanned_file(uri, folder_uri, size_bytes, modified_at, track_id) VALUES ('/music/a.mp3', '/music', 1, 1, 'local:track:a')",
            "INSERT INTO item(id, kind, title, sort_title, added_at) VALUES ('local:track:a', 'track', 'A', 'a', 1)",
            "INSERT INTO item(id, kind, title, sort_title, added_at) VALUES ('local:album:x', 'album', 'X', 'x', 1)",
            "INSERT INTO item(id, kind, title, sort_title, added_at) VALUES ('local:movie:m', 'movie', 'M', 'm', 1)",
            "INSERT INTO item(id, kind, title, sort_title, added_at) VALUES ('mb:t1', 'track', 'Kept', 'kept', 1)",
            "INSERT INTO source(item_id, kind, location, added_at) VALUES ('local:track:a', 'file', '/music/a.mp3', 1)",
            "INSERT INTO source(item_id, kind, location, added_at) VALUES ('mb:t1', 'torrent', 'abc:0', 1)",
            "INSERT INTO liked(item_id, liked_at) VALUES ('local:track:a', 1)",
            "INSERT INTO liked(item_id, liked_at) VALUES ('mb:t1', 1)",
            "INSERT INTO playlist(id, name, created_at) VALUES (1, 'P', 1)",
            "INSERT INTO playlist_item(playlist_id, position, item_id) VALUES (1, 0, 'local:track:a')",
            "INSERT INTO playlist_item(playlist_id, position, item_id) VALUES (1, 1, 'mb:t1')",
            "INSERT INTO kept(collection, kept_at) VALUES ('local:album:x', 1)",
            "INSERT INTO play(item_id, played_at) VALUES ('local:track:a', 1)",
            "INSERT INTO progress(item_id, position_ms, played, updated_at) VALUES ('local:movie:m', 5, 0, 1)",
            "INSERT INTO saved_queue(position, item_id) VALUES (0, 'local:track:a')",
        ).forEach { driver.execute(null, it, 0) }

        MediaDatabase.Schema.migrate(driver, 6, 7)

        fun count(sql: String): Long =
            driver.executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0)!! else -1L) }, 0).value

        assertEquals(0, count("SELECT count(*) FROM folder"))
        assertEquals(0, count("SELECT count(*) FROM scanned_file"))
        assertEquals(0, count("SELECT count(*) FROM item WHERE id LIKE 'local:%'"))
        listOf("source", "liked", "playlist_item", "play", "progress", "saved_queue").forEach {
            assertEquals(0, count("SELECT count(*) FROM $it WHERE item_id LIKE 'local:%'"), it)
        }
        assertEquals(0, count("SELECT count(*) FROM kept"))
        assertEquals(1, count("SELECT count(*) FROM item WHERE id = 'mb:t1'"))
        assertEquals(1, count("SELECT count(*) FROM liked"))
        assertEquals(1, count("SELECT count(*) FROM playlist_item"))

        // The new table takes a kind.
        driver.execute(null, "INSERT INTO folder(uri, kind, added_at) VALUES ('/videos', 'watch', 1)", 0)
        assertEquals(1, count("SELECT count(*) FROM folder WHERE kind = 'watch'"))
        driver.close()
    }
}

class PodcastLibraryTest {
    private val library = openMediaLibrary(null)
    private val radiolab = Podcast(MediaId("pod:1"), "Radiolab", "WNYC", "https://feeds.example.com/radiolab", "https://img/1.jpg", "Curious.")
    private val day = 24 * 60 * 60 * 1000L
    private val now = 100 * day

    private fun episode(n: Int, ageDays: Long, podcast: Podcast = radiolab) = PodcastEpisode(
        MediaId("${podcast.id.value}:ep:$n"), "Episode $n", podcast.id, publishedAtMs = now - ageDays * day,
        enclosureUrl = "https://cdn.example.com/${podcast.id.value}/$n.mp3", durationMs = 3_600_000, podcastTitle = podcast.title,
        overview = "Notes $n",
    )

    @Test
    fun podcastsAndEpisodesRoundTripWithTheirSource() {
        library.upsert(radiolab, 1)
        val e = episode(1, 1)
        library.upsert(e, 1)
        assertEquals(radiolab, library.item(radiolab.id))
        assertEquals(e, library.item(e.id))
        assertEquals(listOf(MediaSource.Remote(e.enclosureUrl!!)), library.sources(e.id).map { it.source })
        // A new enclosure replaces the old one.
        library.upsert(e.copy(enclosureUrl = "https://cdn.example.com/moved.mp3"), 2)
        assertEquals(listOf(MediaSource.Remote("https://cdn.example.com/moved.mp3")), library.sources(e.id).map { it.source })
    }

    @Test
    fun newEpisodesAreRecentUnplayedAndSubscribed() = runBlocking {
        val other = Podcast(MediaId("pod:2"), "Other", null, "https://feeds.example.com/other")
        listOf(radiolab, other).forEach { library.upsert(it, 1) }
        listOf(episode(1, 1), episode(2, 20), episode(3, 3), episode(4, 2), episode(9, 1, other)).forEach { library.upsert(it, 1) }
        library.subscribe(radiolab.id, 1)
        library.subscribe(radiolab.id, 2)
        assertTrue(library.isSubscribed(radiolab.id).first())
        assertEquals(listOf(radiolab), library.subscriptions().first())
        library.setPlayed(episode(4, 2).id, true, 5)
        val fresh = library.newEpisodes(now - 14 * day).first()
        assertEquals(listOf("Episode 1", "Episode 3"), fresh.map { it.title })
        assertEquals("Radiolab", fresh.first().podcastTitle)
        val rows = library.podcastEpisodes(radiolab.id).first()
        assertEquals(listOf(1, 4, 3, 2), rows.map { it.episode.title.removePrefix("Episode ").toInt() })
        assertEquals(true, rows[1].progress?.played)
        assertNull(rows[0].progress)
    }

    @Test
    fun continueListeningHoldsStartedEpisodesAndBooksOnly() = runBlocking {
        library.upsert(radiolab, 1)
        val started = episode(1, 1)
        val book = Book(MediaId("book:1"), "Dune", "Herbert", durationMs = 1_000_000)
        val movie = Movie(MediaId("tmdb:movie:1"), "Sintel")
        listOf(started, episode(2, 1), book, movie).forEach { library.upsert(it, 1) }
        library.saveProgress(started.id, PlaybackProgress(60_000, 3_600_000, false, 10))
        library.saveProgress(book.id, PlaybackProgress(5_000, 1_000_000, false, 20))
        library.saveProgress(movie.id, PlaybackProgress(5_000, 1_000_000, false, 30))
        assertEquals(listOf(book.id, started.id), library.continueListening().first().map { it.id })
    }

    @Test
    fun unsubscribingKeepsEpisodesWithProgressOrADownload() = runBlocking {
        library.upsert(radiolab, 1)
        val (started, downloaded, untouched) = listOf(episode(1, 1), episode(2, 2), episode(3, 3))
        listOf(started, downloaded, untouched).forEach { library.upsert(it, 1) }
        library.subscribe(radiolab.id, 1)
        library.saveProgress(started.id, PlaybackProgress(60_000, 3_600_000, false, 10))
        library.addSource(downloaded.id, StoredSource(MediaSource.CachedFile("/cache/2.mp3"), 100, pinned = true, addedAtMs = 2))
        assertEquals(mapOf(downloaded.id to "/cache/2.mp3"), library.downloadedEpisodes(radiolab.id).first())
        assertEquals(setOf(downloaded.id), library.downloadedEpisodeIds().first())
        library.unsubscribe(radiolab.id)
        assertEquals(emptyList(), library.subscriptions().first())
        assertEquals(setOf(started.id, downloaded.id), library.podcastEpisodes(radiolab.id).first().map { it.episode.id }.toSet())
        assertNull(library.item(untouched.id))
        assertEquals(emptyList(), library.sources(untouched.id))
    }

    @Test
    fun musicsRecentlyPlayedLeavesEpisodesOut() = runBlocking {
        library.upsert(radiolab, 1)
        val e = episode(1, 1)
        library.upsert(e, 1)
        library.recordPlay(e.id, 5)
        assertEquals(emptyList(), library.recentlyPlayedFlow().first())
        assertEquals(listOf(e.id), library.recentlyPlayed().map { it.id })
    }
}
