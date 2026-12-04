package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaKind
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChapterReaderTest {
    private val reader = JaudiotaggerChapterReader()

    private fun fixture(path: String): AudioFile {
        val file = File(requireNotNull(javaClass.getResource("/audiobooks/$path")).toURI())
        return AudioFile(file.path, file.name, file.length(), file.lastModified())
    }

    @Test
    fun anMp3sChapFramesAreItsChapters() {
        val read = reader.read(fixture("mp3-book/02.mp3"))
        assertEquals(listOf(Chapter("Second File Opening", 0), Chapter("Second File Closing", 10_000)), read.chapters)
        assertTrue(read.durationMs!! in 19_500..20_500, "${read.durationMs}")
    }

    @Test
    fun anMp3WithoutChapFramesHasNone() {
        val read = reader.read(fixture("mp3-book/01.mp3"))
        assertEquals(emptyList(), read.chapters)
        assertTrue(read.durationMs!! in 19_500..20_500, "${read.durationMs}")
    }

    @Test
    fun anM4bPlaysAsOneChapterOnDesktop() {
        val read = reader.read(fixture("chapters.m4b"))
        assertEquals(emptyList(), read.chapters)
        assertTrue(read.durationMs!! in 59_500..60_500, "${read.durationMs}")
    }

    @Test
    fun aFileWithoutAnId3TagHasNoChapters() {
        assertEquals(emptyList(), readId3Chapters(byteArrayOf(1, 2, 3).inputStream()))
    }
}

/** The fixtures scanned as QA scans them, with the desktop's own readers. */
class FixtureScanTest {
    @Test
    fun theFixturesBecomeTwoBooksWithTheirChapters() = runTest {
        val folder = File(requireNotNull(javaClass.getResource("/audiobooks")).toURI()).path
        val library = openMediaLibrary(null)
        library.addFolder(folder, FolderKind.Listen, 1) { _, _ -> false }
        val art = createTempDirectory("art").toFile().apply { deleteOnExit() }
        val scanner = LibraryScanner(
            library, FileFolderReader(), JaudiotaggerTagReader(), FileArtworkStore(art), chapters = JaudiotaggerChapterReader(),
        ) { 1 }
        val done = scanner.scan()
        assertEquals(0, done.failed)
        val books = library.search("fixture", setOf(MediaKind.Audiobook))
            .map { library.item(it.id) as Book }
            .associateBy { it.title }
        assertEquals(setOf("Chapters Fixture", "MP3 Fixture Book"), books.keys)
        val mp3 = books.getValue("MP3 Fixture Book")
        assertEquals("Fixture Author", mp3.author)
        assertEquals(listOf("Part 1", "Second File Opening", "Second File Closing", "Part 3"), mp3.chapters.map { it.title })
        assertEquals(3, library.children(mp3.id).size)
        // Desktop reads no M4B chapters, so the file is one chapter.
        assertEquals(1, books.getValue("Chapters Fixture").chapters.size)
    }
}
