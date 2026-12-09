package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.db.AddFolderResult
import ca.taibo.mediaplayer.db.ScannedFile
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.model.VideoQuality
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryScannerTest {
    private val library = openMediaLibrary(null)
    private val files = mutableListOf<AudioFile>()
    private val tagged = mutableMapOf<String, AudioTags>()
    private var reads = 0

    private val unmounted = mutableSetOf<String>()

    private val folders = object : FolderReader {
        override fun audioFiles(folder: String, extraExtensions: Set<String>) =
            if (folder in unmounted) {
                error("not mounted")
            } else {
                files.filter { it.uri.startsWith(folder) && (!it.uri.endsWith(".m4b") || "m4b" in extraExtensions) }
            }
        override fun readBytes(uri: String) = if (uri.endsWith("cover.jpg")) byteArrayOf(1, 2, 3) else null
        override fun label(folder: String) = folder
    }
    private val tags = object : TagReader {
        override fun read(file: AudioFile): AudioTags {
            reads++
            return tagged[file.uri] ?: error("unreadable")
        }
        override fun embeddedArtwork(file: AudioFile): ByteArray? = null
    }
    private val artwork = object : ArtworkStore {
        val saved = mutableMapOf<String, String>()
        override fun find(key: String) = saved[key]
        override fun save(key: String, bytes: ByteArray) = "file:/art/$key".also { saved[key] = it }
    }
    private val scanner = LibraryScanner(library, folders, tags, artwork) { 1000 }

    private fun addFolder(uri: String, kind: FolderKind) =
        assertEquals(AddFolderResult.Added, library.addFolder(uri, kind, 1, ::foldersOverlap))

    private fun add(uri: String, tags: AudioTags, size: Long = 10, cover: String? = null) {
        files.removeAll { it.uri == uri }
        files += AudioFile(uri, uri.substringAfterLast('/'), size, 1, cover)
        tagged[uri] = tags
    }

    @Test
    fun aDownloadSavedIntoAFolderStaysWithItsCatalogItemUntilItGoes() = runTest {
        addFolder("/music", FolderKind.Music)
        val track = MediaId("mb:track:t1")
        val uri = "/music/Artist/Album/01 - Song.mp3"
        files += AudioFile(uri, "01 - Song.mp3", 10, 1, null)
        library.addSource(track, StoredSource(MediaSource.UserFile(uri), 10, pinned = false, 0L))
        library.saveScannedFile("/music", ScannedFile(uri, 10, 1, track))

        val done = scanner.scan()

        // Not read as a local track: no tags were read and no item was added.
        assertEquals(0, reads)
        assertEquals(0, done.added)
        assertTrue(library.albums().first().isEmpty())
        assertEquals(listOf<MediaSource>(MediaSource.UserFile(uri)), library.sources(track).map { it.source })

        files.removeAll { it.uri == uri }
        scanner.scan()

        assertTrue(library.sources(track).isEmpty())
        assertNull(library.folderOf(uri))
    }

    @Test
    fun aFolderThatCantBeListedIsCounted() = runTest {
        addFolder("/music", FolderKind.Music)
        addFolder("/sdcard", FolderKind.Music)
        assertEquals(0, scanner.scan().unreachable)
        unmounted += "/sdcard"
        assertEquals(1, scanner.scan().unreachable)
    }

    @Test
    fun buildsArtistsAlbumsAndTracksWithCovers() = runTest {
        addFolder("/music", FolderKind.Music)
        val abbey = AudioTags(artist = "The Beatles", album = "Abbey Road", year = 1969)
        add("/music/ar/1.mp3", abbey.copy(title = "Come Together", trackNumber = 1), cover = "/music/ar/cover.jpg")
        add("/music/ar/2.mp3", abbey.copy(title = "Something", trackNumber = 2), cover = "/music/ar/cover.jpg")

        val done = scanner.scan()

        assertEquals(2, done.added)
        val album = library.albums().first().single()
        assertEquals("Abbey Road", album.title)
        assertEquals("file:/art/${album.id.value.substringAfterLast(':')}", album.artworkUrl)
        assertEquals(listOf("Come Together", "Something"), library.tracksOf(album.id).first().map { it.title })
        assertEquals(listOf("The Beatles"), library.artists().first().map { it.title })
    }

    @Test
    fun rescansReadOnlyChangedFilesAndDropRemovedOnes() = runTest {
        addFolder("/music", FolderKind.Music)
        add("/music/a.mp3", AudioTags(title = "A", artist = "X", album = "One"))
        add("/music/b.mp3", AudioTags(title = "B", artist = "Y", album = "Two"))
        scanner.scan()
        assertEquals(2, reads)

        add("/music/a.mp3", AudioTags(title = "A (remaster)", artist = "X", album = "One"), size = 11)
        files.removeAll { it.uri == "/music/b.mp3" }
        val done = scanner.scan()

        assertEquals(3, reads)
        assertEquals(1, done.removed)
        assertEquals(listOf("A (remaster)"), library.tracks().first().map { it.title })
        assertEquals(listOf("One"), library.albums().first().map { it.title })
        assertEquals(listOf("X"), library.artists().first().map { it.title })
    }

    @Test
    fun missingTagsFallBackToTheFileName() = runTest {
        addFolder("/music", FolderKind.Music)
        add("/music/Track 07.flac", AudioTags())
        scanner.scan()
        val track = library.tracks().first().single()
        assertEquals("Track 07", track.title)
        assertEquals(LibraryScanner.UNKNOWN_ARTIST, track.artistName)
        assertNull(track.artworkUrl)
    }

    @Test
    fun unreadableFilesAreCountedAndSkipped() = runTest {
        addFolder("/music", FolderKind.Music)
        files += AudioFile("/music/broken.mp3", "broken.mp3", 1, 1)
        val done = scanner.scan()
        assertEquals(1, done.failed)
        assertTrue(library.tracks().first().isEmpty())
    }

    @Test
    fun removingAFolderRemovesItsMusic() = runTest {
        addFolder("/music", FolderKind.Music)
        add("/music/a.mp3", AudioTags(title = "A", artist = "X", album = "One"))
        scanner.scan()
        library.removeFolder("/music")
        assertTrue(library.tracks().first().isEmpty())
        assertTrue(library.artists().first().isEmpty())
    }

    private fun addVideo(uri: String, size: Long = 100, subtitles: List<String> = emptyList()) {
        files.removeAll { it.uri == uri }
        val parts = uri.split('/').filter { it.isNotEmpty() }
        files += AudioFile(uri, parts.last(), size, 1, isVideo = true, subtitles = subtitles, folders = parts.drop(1).dropLast(1))
    }

    @Test
    fun videosNeverBecomeTracks() = runTest {
        addFolder("/music", FolderKind.Music)
        add("/music/a.mp3", AudioTags(title = "A", artist = "X", album = "One"))
        addVideo("/music/clip.mkv")
        scanner.scan()
        assertEquals(listOf("A"), library.tracks().first().map { it.title })
        assertEquals(1, reads)
    }

    private var frames = 0
    private val infos = mutableMapOf<String, VideoInfo>()
    private var clock = 1000L
    private val videos = object : VideoReader {
        override fun read(file: AudioFile) = infos[file.uri] ?: VideoInfo(durationMs = 1_000_000, width = 1920, height = 800, codec = "hevc")
        override fun frame(file: AudioFile, atMs: Long): ByteArray {
            frames++
            return byteArrayOf(9)
        }
    }
    private val videoScanner = LibraryScanner(library, folders, tags, artwork, videos) { clock }

    private fun subtitles(id: MediaId) =
        library.sources(id).map { it.source }.filterIsInstance<MediaSource.Subtitle>().map { it.path }.sorted()

    @Test
    fun videosBecomeMoviesAndShowsWithStills() = runTest {
        addFolder("/videos", FolderKind.Watch)
        addVideo("/videos/The.Matrix.1999.1080p.BluRay.x264.mkv")
        addVideo("/videos/Breaking Bad/Season 1/Breaking.Bad.S01E02.720p.mkv")
        addVideo("/videos/Breaking Bad/Season 1/1x03.mkv")
        val done = videoScanner.scan()

        assertEquals(3, done.added)
        assertEquals(0, reads)
        val movie = library.movies().first().single()
        assertEquals("The Matrix" to 1999, movie.title to movie.year)
        assertEquals(VideoQuality(1080, codec = "hevc"), movie.quality)
        assertTrue(movie.artworkUrl != null)
        val show = library.shows().first().single()
        assertEquals("Breaking Bad", show.title)
        assertTrue(show.artworkUrl != null)
        assertEquals(listOf(1), library.seasonsOf(show.id).first().map { it.number })
        val episodes = library.episodesOf(show.id, 1).first()
        assertEquals(listOf(2, 3), episodes.map { it.episodeNumber })
        assertTrue(episodes.all { it.showTitle == "Breaking Bad" })
        assertEquals(3, frames)

        videoScanner.scan()
        assertEquals(3, frames)
    }

    @Test
    fun aSavedEpisodeAnEarlierScanReadAsAMovieGoesBackToItsEpisode() = runTest {
        addFolder("/videos", FolderKind.Watch)
        val uri = "/videos/Pilot.mkv"
        addVideo(uri)
        // A scan ran while the download was being copied in, and read it as the user's own movie.
        videoScanner.scan()
        assertEquals(listOf("Pilot"), library.movies().first().map { it.title })
        val episode = MediaId("tmdb:episode:1399:1:3")
        library.addSource(episode, StoredSource(MediaSource.UserFile(uri), 100, pinned = false, 0L))

        videoScanner.scan()

        assertTrue(library.movies().first().isEmpty())
        assertEquals(listOf<MediaSource>(MediaSource.UserFile(uri)), library.sources(episode).map { it.source })
        assertEquals("/videos", library.folderOf(uri))
    }

    @Test
    fun aVideoNamedAsTheCacheNamesDownloadsBelongsToItsTmdbItem() = runTest {
        addFolder("/videos", FolderKind.Watch)
        addVideo("/videos/tmdb_episode_171802_1_1 (3).mkv")
        addVideo("/videos/tmdb_movie_603.mp4")

        videoScanner.scan()

        assertTrue(library.movies().first().isEmpty())
        assertTrue(library.shows().first().isEmpty())
        assertEquals(1, library.sources(MediaId("tmdb:episode:171802:1:1")).size)
        assertEquals(1, library.sources(MediaId("tmdb:movie:603")).size)
        assertEquals(0, frames)
    }

    @Test
    fun aScanThatReadsAFileWhileItIsSavedLeavesItToItsItem() = runTest {
        addFolder("/videos", FolderKind.Watch)
        val uri = "/videos/Some.Show.S01E03.mkv"
        addVideo(uri)
        val episode = MediaId("tmdb:episode:1399:1:3")
        // The save finished after the scan listed the folder and before it wrote what it read.
        val slow = object : VideoReader {
            override fun read(file: AudioFile): VideoInfo {
                library.addSource(episode, StoredSource(MediaSource.UserFile(file.uri), 100, pinned = false, 0L))
                return VideoInfo(durationMs = 1_000)
            }
            override fun frame(file: AudioFile, atMs: Long): ByteArray? = null
        }

        LibraryScanner(library, folders, tags, artwork, slow) { clock }.scan()

        assertTrue(library.shows().first().isEmpty())
        assertEquals("/videos", library.folderOf(uri))
        assertEquals(listOf<MediaSource>(MediaSource.UserFile(uri)), library.sources(episode).map { it.source })
    }

    @Test
    fun aCacheNameIsReadAsItsTmdbId() {
        assertEquals(MediaId("tmdb:episode:1399:1:3"), LibraryScanner.cachedVideoName("tmdb_episode_1399_1_3.mkv"))
        assertEquals(MediaId("tmdb:episode:1399:1:3"), LibraryScanner.cachedVideoName("tmdb_episode_1399_1_3 (2).mkv"))
        assertEquals(MediaId("tmdb:movie:603"), LibraryScanner.cachedVideoName("tmdb_movie_603.mp4"))
        assertNull(LibraryScanner.cachedVideoName("Breaking.Bad.S01E02.mkv"))
        assertNull(LibraryScanner.cachedVideoName("tmdb_episode_1399_1.mkv"))
    }

    @Test
    fun sameNamedShowsOfDifferentYearsStayApart() = runTest {
        addFolder("/videos", FolderKind.Watch)
        addVideo("/videos/Doctor Who (1963)/Season 1/Doctor.Who.S01E01.mkv")
        addVideo("/videos/Doctor Who (2005)/Season 1/Doctor.Who.S01E01.mkv")
        videoScanner.scan()

        val shows = library.shows().first().sortedBy { it.year }
        assertEquals(listOf(1963, 2005), shows.map { it.year })
        assertTrue(shows.all { library.episodesOf(it.id).first().size == 1 })
    }

    @Test
    fun anEpisodeNamedWithoutTheYearStaysWithItsShow() = runTest {
        addFolder("/videos", FolderKind.Watch)
        addVideo("/videos/Show.2019.S01E01.mkv")
        addVideo("/videos/Show.S01E02.mkv")
        videoScanner.scan()

        val show = library.shows().first().single()
        assertEquals(2019, show.year)
        assertEquals(listOf(1, 2), library.episodesOf(show.id).first().map { it.episodeNumber })
    }

    @Test
    fun renamingAndRemovingVideosFollowsTheFiles() = runTest {
        addFolder("/videos", FolderKind.Watch)
        addVideo("/videos/Arrival.2016.mkv")
        addVideo("/videos/Fargo/Season 2/01.mkv")
        videoScanner.scan()

        files.removeAll { it.uri == "/videos/Arrival.2016.mkv" }
        addVideo("/videos/Arrival (2016).mkv")
        files.removeAll { it.uri.contains("Fargo") }
        val done = videoScanner.scan()

        assertEquals(2, done.removed)
        assertEquals(listOf("Arrival"), library.movies().first().map { it.title })
        assertTrue(library.shows().first().isEmpty())
        assertTrue(library.children(MediaId("local:show:${LibraryScanner.key("fargo")}")).isEmpty())
    }

    @Test
    fun unchangedSidecarsAreNotRewritten() = runTest {
        addFolder("/videos", FolderKind.Watch)
        addVideo("/videos/clip.mkv", subtitles = listOf("/videos/clip.en.srt"))
        videoScanner.scan()
        val movie = library.movies().first().single()
        clock = 5000
        videoScanner.scan()
        assertEquals(listOf(1000L), library.sources(movie.id).filter { it.source is MediaSource.Subtitle }.map { it.addedAtMs })
    }

    @Test
    fun aPortraitClipIsNamedByItsHeight() = runTest {
        addFolder("/videos", FolderKind.Watch)
        addVideo("/videos/phone.mp4")
        addVideo("/videos/wide.mkv")
        infos["/videos/phone.mp4"] = VideoInfo(durationMs = 10_000, width = 1080, height = 1920)
        infos["/videos/wide.mkv"] = VideoInfo(durationMs = 10_000, width = 1920, height = 800)
        videoScanner.scan()
        val labels = library.movies().first().associate { it.title to it.quality?.resolution }
        assertEquals(mapOf("phone" to "1080p", "wide" to "1080p"), labels)
    }

    @Test
    fun sidecarsAddedOrDeletedLaterFollowTheScan() = runTest {
        addFolder("/videos", FolderKind.Watch)
        addVideo("/videos/clip.mkv")
        videoScanner.scan()
        val movie = library.movies().first().single()
        assertTrue(subtitles(movie.id).isEmpty())

        files.replaceAll { if (it.uri == "/videos/clip.mkv") it.copy(subtitles = listOf("/videos/clip.en.srt")) else it }
        videoScanner.scan()
        assertEquals(listOf("/videos/clip.en.srt"), subtitles(movie.id))
        assertEquals(1, library.sources(movie.id).count { it.source is MediaSource.UserFile })

        files.replaceAll { if (it.uri == "/videos/clip.mkv") it.copy(subtitles = emptyList()) else it }
        videoScanner.scan()
        assertTrue(subtitles(movie.id).isEmpty())
    }

    @Test
    fun removingAFolderRemovesItsMoviesShowsAndSeasons() = runTest {
        addFolder("/videos", FolderKind.Watch)
        addVideo("/videos/Dune (2021)/Dune.mkv", subtitles = listOf("/videos/Dune (2021)/Dune.en.srt"))
        addVideo("/videos/Severance/Season 1/Severance.S01E01.mkv")
        addVideo("/videos/Severance/Season 2/Severance.S02E01.mkv")
        videoScanner.scan()
        val movie = library.movies().first().single()
        val show = library.shows().first().single()

        library.removeFolder("/videos")

        assertTrue(library.movies().first().isEmpty())
        assertTrue(library.shows().first().isEmpty())
        assertTrue(library.children(show.id).isEmpty())
        assertTrue(library.sources(movie.id).isEmpty())
    }

    @Test
    fun withoutAVideoReaderVideosAreSkipped() = runTest {
        addFolder("/videos", FolderKind.Watch)
        addVideo("/videos/clip.mkv")
        val done = scanner.scan()
        assertEquals(0, done.added + done.failed)
        assertTrue(library.movies().first().isEmpty())
    }

    @Test
    fun albumArtistGroupsCompilations() = runTest {
        addFolder("/music", FolderKind.Music)
        val va = AudioTags(album = "Hits", albumArtist = "Various Artists")
        add("/music/1.mp3", va.copy(title = "One", artist = "A"))
        add("/music/2.mp3", va.copy(title = "Two", artist = "B"))
        scanner.scan()
        val album = library.albums().first().single()
        assertEquals("Various Artists", album.artistName)
        val byA = library.tracksBy(LibraryScanner.artistId("A")).first()
        assertEquals(listOf("One"), byA.map(Track::title))
    }

    private fun mixed() {
        add("/mixed/song.mp3", AudioTags(title = "Song", artist = "X", album = "One"))
        addVideo("/mixed/The.Matrix.1999.mkv")
    }

    @Test
    fun aMixedFolderAddedAsMusicGivesNoMovies() = runTest {
        addFolder("/mixed", FolderKind.Music)
        mixed()
        videoScanner.scan()
        assertEquals(listOf("Song"), library.tracks().first().map { it.title })
        assertTrue(library.movies().first().isEmpty())
        assertEquals(0, frames)
    }

    @Test
    fun aMixedFolderAddedAsWatchGivesNoTracks() = runTest {
        addFolder("/mixed", FolderKind.Watch)
        mixed()
        videoScanner.scan()
        assertEquals(listOf("The Matrix"), library.movies().first().map { it.title })
        assertTrue(library.tracks().first().isEmpty())
        assertTrue(library.artists().first().isEmpty())
        assertEquals(0, reads)
    }
}
