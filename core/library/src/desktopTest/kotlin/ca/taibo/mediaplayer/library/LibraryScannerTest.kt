package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.Track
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

    private val folders = object : FolderReader {
        override fun audioFiles(folder: String) = files.filter { it.uri.startsWith(folder) }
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

    private fun add(uri: String, tags: AudioTags, size: Long = 10, cover: String? = null) {
        files.removeAll { it.uri == uri }
        files += AudioFile(uri, uri.substringAfterLast('/'), size, 1, cover)
        tagged[uri] = tags
    }

    @Test
    fun buildsArtistsAlbumsAndTracksWithCovers() = runTest {
        library.addFolder("/music", 1)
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
        library.addFolder("/music", 1)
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
        library.addFolder("/music", 1)
        add("/music/Track 07.flac", AudioTags())
        scanner.scan()
        val track = library.tracks().first().single()
        assertEquals("Track 07", track.title)
        assertEquals(LibraryScanner.UNKNOWN_ARTIST, track.artistName)
        assertNull(track.artworkUrl)
    }

    @Test
    fun unreadableFilesAreCountedAndSkipped() = runTest {
        library.addFolder("/music", 1)
        files += AudioFile("/music/broken.mp3", "broken.mp3", 1, 1)
        val done = scanner.scan()
        assertEquals(1, done.failed)
        assertTrue(library.tracks().first().isEmpty())
    }

    @Test
    fun removingAFolderRemovesItsMusic() = runTest {
        library.addFolder("/music", 1)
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
        library.addFolder("/music", 1)
        add("/music/a.mp3", AudioTags(title = "A", artist = "X", album = "One"))
        addVideo("/music/clip.mkv")
        scanner.scan()
        assertEquals(listOf("A"), library.tracks().first().map { it.title })
        assertEquals(1, reads)
    }

    @Test
    fun albumArtistGroupsCompilations() = runTest {
        library.addFolder("/music", 1)
        val va = AudioTags(album = "Hits", albumArtist = "Various Artists")
        add("/music/1.mp3", va.copy(title = "One", artist = "A"))
        add("/music/2.mp3", va.copy(title = "Two", artist = "B"))
        scanner.scan()
        val album = library.albums().first().single()
        assertEquals("Various Artists", album.artistName)
        val byA = library.tracksBy(LibraryScanner.artistId("A")).first()
        assertEquals(listOf("One"), byA.map(Track::title))
    }
}
