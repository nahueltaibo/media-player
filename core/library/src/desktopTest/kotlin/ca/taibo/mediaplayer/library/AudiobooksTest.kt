package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.model.Chapter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AudiobooksTest {
    private fun file(path: String): AudioFile {
        val parts = path.split('/')
        return AudioFile("/root/$path", parts.last(), 1, 1, folders = parts.dropLast(1))
    }

    private fun books(vararg paths: String) = groupBooks(paths.map(::file)).map { g -> g.files.map { it.uri.removePrefix("/root/") } }

    @Test
    fun aSingleM4bIsOneBook() {
        val groups = groupBooks(listOf(file("Dune.m4b")))
        assertEquals(listOf(listOf("/root/Dune.m4b")), groups.map { g -> g.files.map { it.uri } })
        assertEquals(emptyList(), groups.single().path)
    }

    @Test
    fun anMp3FolderIsOneBookInNaturalOrder() {
        assertEquals(
            listOf(listOf("Dune/1.mp3", "Dune/2.mp3", "Dune/10.mp3")),
            books("Dune/10.mp3", "Dune/2.mp3", "Dune/1.mp3"),
        )
    }

    @Test
    fun cdFoldersJoinIntoOneBookAfterItsOwnFiles() {
        assertEquals(
            listOf(listOf("Dune/intro.mp3", "Dune/CD 1/01.mp3", "Dune/CD 1/02.mp3", "Dune/CD 2/01.mp3", "Dune/cd 10/01.mp3")),
            books("Dune/CD 2/01.mp3", "Dune/cd 10/01.mp3", "Dune/CD 1/02.mp3", "Dune/CD 1/01.mp3", "Dune/intro.mp3"),
        )
        val group = groupBooks(listOf(file("Dune/Disc 1/a.mp3"), file("Dune/Part 2/b.mp3"))).single()
        assertEquals(listOf("Dune"), group.path)
    }

    @Test
    fun authorFoldersHoldOneBookPerTitleFolder() {
        val groups = groupBooks(
            listOf("Herbert/Dune/1.mp3", "Herbert/Dune/2.mp3", "Herbert/Messiah/1.mp3", "Asimov/Foundation/1.mp3").map(::file),
        )
        assertEquals(
            listOf(listOf("Asimov", "Foundation"), listOf("Herbert", "Dune"), listOf("Herbert", "Messiah")),
            groups.map { it.path }.sortedBy { it.joinToString("/") },
        )
    }

    @Test
    fun aBookFolderPickedDirectlyIsOneBook() {
        val groups = groupBooks(listOf(file("02.mp3"), file("01.mp3")))
        assertEquals(1, groups.size)
        assertEquals(listOf("01.mp3", "02.mp3"), groups.single().files.map { it.name })
        assertEquals("/books", groups.single().key("/books"))
    }

    @Test
    fun looseFilesBesideBookFoldersAreOneBookEach() {
        val groups = groupBooks(listOf(file("Dune.m4b"), file("Emma.m4b"), file("Messiah/1.mp3"), file("Messiah/2.mp3")))
        assertEquals(3, groups.size)
        assertEquals(listOf("/root/Dune.m4b", "/root/Emma.m4b"), groups.mapNotNull { it.file })
        assertEquals(listOf("Messiah"), groups.single { it.file == null }.path)
    }

    @Test
    fun naturalOrderComparesNumbersAsNumbers() {
        val names = listOf("Chapter 10.mp3", "chapter 2.mp3", "Chapter 1.mp3", "Chapter 02b.mp3", "Appendix.mp3")
        assertEquals(
            listOf("Appendix.mp3", "Chapter 1.mp3", "chapter 2.mp3", "Chapter 02b.mp3", "Chapter 10.mp3"),
            names.sortedWith(naturalOrder),
        )
    }

    @Test
    fun partFoldersAreRecognised() {
        listOf("CD 1", "cd1", "Disc 2", "disk03", "Part 3", "PART_4").forEach { assertTrue(isPartFolder(it), it) }
        listOf("Dune", "Chapter 1", "CD", "1").forEach { assertFalse(isPartFolder(it), it) }
    }

    @Test
    fun namesBecomeTitles() {
        assertEquals("Dune", bookTitleOf("Dune [MP3 64kbps] (Unabridged)"))
        assertEquals("The Time Machine", bookTitleOf("The_Time_Machine"))
        assertEquals("Intro", partTitleOf("01 - Intro.mp3"))
        assertEquals("Chapter 3", partTitleOf("Chapter 3.mp3"))
        assertEquals("03", partTitleOf("03.mp3"))
    }

    @Test
    fun chaptersAreOffsetByEarlierParts() {
        val chapters = bookChapters(
            listOf(
                PartChapters(20_000, emptyList(), "One"),
                PartChapters(20_000, listOf(Chapter("Two A", 0), Chapter("Two B", 10_000)), "Two"),
                PartChapters(20_000, emptyList(), "Three"),
            ),
        )
        assertEquals(
            listOf(Chapter("One", 0), Chapter("Two A", 20_000), Chapter("Two B", 30_000), Chapter("Three", 40_000)),
            chapters,
        )
    }

    @Test
    fun aPartsFirstChapterStartsWithItAndDuplicatesKeepTheFirst() {
        val chapters = bookChapters(
            listOf(PartChapters(60_000, listOf(Chapter("B", 30_000), Chapter("A", 23), Chapter("Again", 30_000)), "x")),
        )
        assertEquals(listOf(Chapter("A", 0), Chapter("B", 30_000)), chapters)
    }
}
