package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.model.Chapter
import java.io.File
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
