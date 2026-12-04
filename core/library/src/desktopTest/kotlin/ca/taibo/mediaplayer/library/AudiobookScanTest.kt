package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.db.AddFolderResult
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.model.MediaSource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AudiobookScanTest {
    private val library = openMediaLibrary(null)
    private val files = mutableListOf<AudioFile>()
    private val tagged = mutableMapOf<String, AudioTags>()
    private val chaptered = mutableMapOf<String, FileChapters>()
    private val logged = mutableListOf<String>()
    private var reads = 0
    private val unreadable = mutableSetOf<String>()

    private val folders = object : FolderReader {
        override fun audioFiles(folder: String, extraExtensions: Set<String>) =
            files.filter { it.uri.startsWith("$folder/") && (!it.uri.endsWith(".m4b") || "m4b" in extraExtensions) }
                .map { it.copy(folders = it.uri.removePrefix("$folder/").split('/').dropLast(1)) }
        override fun readBytes(uri: String) = if (uri.endsWith(".jpg")) byteArrayOf(1) else null
        override fun label(folder: String) = folder
    }
    private val tags = object : TagReader {
        override fun read(file: AudioFile): AudioTags {
            reads++
            if (file.uri in unreadable) error("can't read ${file.name}")
            return tagged[file.uri] ?: AudioTags()
        }
        override fun embeddedArtwork(file: AudioFile): ByteArray? = null
    }
    private val chapterReader = object : ChapterReader {
        override fun read(file: AudioFile) = chaptered[file.uri] ?: FileChapters()
    }
    private val artwork = object : ArtworkStore {
        val saved = mutableMapOf<String, String>()
        override fun find(key: String) = saved[key]
        override fun save(key: String, bytes: ByteArray) = "file:/art/$key".also { saved[key] = it }
    }
    private val scanner = LibraryScanner(library, folders, tags, artwork, chapters = chapterReader, log = { logged += it }) { 1000 }

    private fun addFolder(uri: String, kind: FolderKind) =
        assertEquals(AddFolderResult.Added, library.addFolder(uri, kind, 1, ::foldersOverlap))

    private fun add(uri: String, tags: AudioTags = AudioTags(durationMs = 20_000), size: Long = 10, cover: String? = null) {
        files.removeAll { it.uri == uri }
        files += AudioFile(uri, uri.substringAfterLast('/'), size, 1, bookCoverUri = cover)
        tagged[uri] = tags
    }

    private fun book(title: String): Book =
        library.search(title, setOf(MediaKind.Audiobook)).single().let { library.item(it.id) as Book }

    private fun parts(book: Book) = library.children(book.id).map { it as BookPart }

    @Test
    fun aListenFolderBecomesBooksWithChaptersAcrossTheirParts() = runTest {
        addFolder("/books", FolderKind.Listen)
        val dune = AudioTags(album = "Dune", artist = "Frank Herbert", durationMs = 20_000)
        add("/books/Dune/02.mp3", dune.copy(title = "Part Two"), cover = "/books/Dune/cover.jpg")
        add("/books/Dune/01.mp3", dune.copy(title = "Part One"), cover = "/books/Dune/cover.jpg")
        add("/books/Dune/10.mp3", dune, cover = "/books/Dune/cover.jpg")
        chaptered["/books/Dune/02.mp3"] = FileChapters(20_000, listOf(Chapter("Arrakis", 0), Chapter("The Desert", 12_000)))
        add("/books/Emma [Unabridged].m4b", AudioTags(artist = "Jane Austen", durationMs = 60_000))
        chaptered["/books/Emma [Unabridged].m4b"] = FileChapters(60_000, listOf(Chapter("I", 0), Chapter("II", 30_000)))

        val done = scanner.scan()
        assertEquals(4, done.added)

        val book = book("dune")
        assertEquals("Frank Herbert", book.author)
        assertEquals(60_000, book.durationMs)
        assertEquals("file:/art/${book.id.value.substringAfterLast(':')}", book.artworkUrl)
        assertEquals(
            listOf(Chapter("Part One", 0), Chapter("Arrakis", 20_000), Chapter("The Desert", 32_000), Chapter("10", 40_000)),
            book.chapters,
        )
        assertEquals(listOf("Part One", "Part Two", "10"), parts(book).map { it.title })
        assertEquals(listOf(0, 1, 2), parts(book).map { it.number })
        assertEquals(listOf("Dune"), parts(book).map { it.bookTitle }.distinct())
        assertEquals(
            listOf(MediaSource.UserFile("/books/Dune/01.mp3")),
            library.sources(parts(book).first().id).map { it.source },
        )

        val emma = book("emma")
        assertEquals("Emma", emma.title)
        assertEquals("Jane Austen", emma.author)
        assertEquals(listOf(Chapter("I", 0), Chapter("II", 30_000)), emma.chapters)
        // Parts never show in search.
        assertTrue(library.search("part").isEmpty())
    }

    @Test
    fun theFolderAboveNamesTheAuthorAndPartFoldersJoin() = runTest {
        addFolder("/books", FolderKind.Listen)
        add("/books/Herbert/Dune/CD 2/01.mp3")
        add("/books/Herbert/Dune/CD 1/01.mp3")
        scanner.scan()
        val book = book("dune")
        assertEquals("Dune", book.title)
        assertEquals("Herbert", book.author)
        assertEquals(listOf("/books/Herbert/Dune/CD 1/01.mp3", "/books/Herbert/Dune/CD 2/01.mp3"),
            parts(book).map { (library.sources(it.id).single().source as MediaSource.UserFile).path })
    }

    @Test
    fun onlyListenFoldersReadM4bFiles() = runTest {
        addFolder("/music", FolderKind.Music)
        add("/music/Emma.m4b", AudioTags(album = "Emma", durationMs = 1_000))
        scanner.scan()
        assertTrue(library.search("emma").isEmpty())
        assertEquals(0, reads)
    }

    @Test
    fun aChangedFileRereadsItsWholeBookAndAGoneOneShrinksIt() = runTest {
        addFolder("/books", FolderKind.Listen)
        listOf(1, 2, 3).forEach { add("/books/Dune/0$it.mp3", AudioTags(album = "Dune", durationMs = 20_000)) }
        add("/books/Emma/01.mp3", AudioTags(album = "Emma", durationMs = 20_000))
        scanner.scan()
        assertEquals(4, reads)

        scanner.scan()
        assertEquals(4, reads)

        add("/books/Dune/02.mp3", AudioTags(album = "Dune", durationMs = 30_000), size = 11)
        scanner.scan()
        assertEquals(7, reads)
        assertEquals(70_000, book("dune").durationMs)

        files.removeAll { it.uri == "/books/Dune/01.mp3" }
        scanner.scan()
        val dune = book("dune")
        assertEquals(50_000, dune.durationMs)
        assertEquals(listOf(0L, 30_000L), dune.chapters.map { it.startMs })
        assertEquals(2, parts(dune).size)

        files.removeAll { it.uri.startsWith("/books/Dune/") }
        scanner.scan()
        assertTrue(library.search("dune").isEmpty())
        assertEquals("Emma", book("emma").title)

        library.removeFolder("/books")
        assertTrue(library.search("emma").isEmpty())
    }

    @Test
    fun aPartWithoutALengthTakesTheChapterReadersOrIsSkipped() = runTest {
        addFolder("/books", FolderKind.Listen)
        add("/books/Dune/01.mp3", AudioTags(album = "Dune"))
        chaptered["/books/Dune/01.mp3"] = FileChapters(durationMs = 15_000)
        add("/books/Dune/02.mp3", AudioTags(album = "Dune"))
        val done = scanner.scan()
        assertEquals(1, done.failed)
        assertEquals(15_000, book("dune").durationMs)
        assertEquals(listOf("Skipped 02.mp3: its length is unknown"), logged)
    }

    @Test
    fun aSkippedPartIsRememberedUntilItChanges() = runTest {
        addFolder("/books", FolderKind.Listen)
        add("/books/Dune/01.mp3", AudioTags(album = "Dune", durationMs = 20_000))
        add("/books/Dune/02.mp3", AudioTags(album = "Dune"))
        assertEquals(1, scanner.scan().failed)
        assertEquals(2, reads)
        // Nothing changed: nothing is read, and nothing fails again.
        val again = scanner.scan()
        assertEquals(0, again.failed)
        assertEquals(2, reads)
        assertEquals(1, parts(book("dune")).size)
        // Once the file changes, its book is read again.
        add("/books/Dune/02.mp3", AudioTags(album = "Dune", durationMs = 10_000), size = 11)
        scanner.scan()
        assertEquals(4, reads)
        assertEquals(30_000, book("dune").durationMs)
    }

    @Test
    fun aPartThatFailedToReadIsTriedAgainNextScan() = runTest {
        addFolder("/books", FolderKind.Listen)
        add("/books/Dune/01.mp3", AudioTags(album = "Dune", durationMs = 20_000))
        add("/books/Dune/02.mp3", AudioTags(album = "Dune", durationMs = 20_000))
        unreadable += "/books/Dune/02.mp3"
        assertEquals(1, scanner.scan().failed)
        assertEquals(1, parts(book("dune")).size)
        // The read error passed: the next scan reads the book again and gets both parts.
        unreadable.clear()
        assertEquals(0, scanner.scan().failed)
        assertEquals(2, parts(book("dune")).size)
        assertEquals(40_000, book("dune").durationMs)
    }

    @Test
    fun aBookFolderPickedDirectlyIsNamedAfterIt() = runTest {
        addFolder("/sdcard/The_Time_Machine", FolderKind.Listen)
        add("/sdcard/The_Time_Machine/01.mp3")
        add("/sdcard/The_Time_Machine/02.mp3")
        scanner.scan()
        val book = book("time machine")
        assertEquals("The Time Machine", book.title)
        assertNull(book.author)
        assertEquals(listOf(Chapter("01", 0), Chapter("02", 20_000)), book.chapters)
    }
}
