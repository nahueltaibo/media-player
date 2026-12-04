package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.BookCatalog
import ca.taibo.mediaplayer.engine.BookDetail
import ca.taibo.mediaplayer.engine.BookHit
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

private class SearchOnly(var down: Boolean = false) : BookCatalog {
    val hits = listOf(
        BookHit("OL66554W", "Pride and Prejudice", "Jane Austen", 1813, "https://covers/pride.jpg"),
        BookHit("OL20600010W", "Pride and Prejudice and Zombies", "Seth Grahame-Smith", 2009, null),
    )

    override fun search(query: String): List<BookHit> = if (down) throw CatalogException("Open Library didn't answer.") else hits

    override fun lookup(title: String, author: String?) = hits

    override fun work(workId: String) = BookDetail(workId, "Pride and Prejudice", "Elizabeth meets Darcy.", "https://covers/other.jpg")
}

class BookBrowseTest {
    private val library = openMediaLibrary(null)
    private val catalog = SearchOnly()
    private val browse = BookBrowse(library) { catalog }
    private val local = Book(MediaId("local:book:1"), "Pride and Prejudice", "Jane Austen")

    init {
        library.upsert(local, 1)
    }

    @Test
    fun theLibraryAnswersFirstThenOpenLibraryAddsItsBooks() = runBlocking {
        val results = browse.search("pride").toList()
        assertEquals(listOf(local.id), results.first().local.map { it.id })
        assertEquals(true, results.first().pending)
        assertEquals(listOf("OL66554W", "OL20600010W"), results.last().catalog.map { it.workId })
        assertEquals(false, results.last().pending)
    }

    @Test
    fun aCatalogBookAlreadyInTheLibraryIsListedOnce() = runBlocking {
        val played = BookBrowse.bookOf(catalog.hits[0], null)
        library.upsert(played, 1)
        library.upsert(BookPart(CatalogIds.part("OL66554W", 0), "Part 1", played.id, played.title, played.author, 0, 60_000), 1)
        val last = browse.search("pride").toList().last()
        assertEquals(setOf(local.id, played.id), last.local.map { it.id }.toSet())
        assertEquals(listOf("OL20600010W"), last.catalog.map { it.workId })
    }

    @Test
    fun anUnreachableCatalogKeepsTheLibrarysBooksAndSaysWhy() = runBlocking {
        catalog.down = true
        val last = browse.search("pride").toList().last()
        assertEquals(listOf(local.id), last.local.map { it.id })
        assertEquals("Open Library didn't answer.", last.catalogError)
    }

    @Test
    fun withoutTheCatalogOnlyTheLibraryAnswers() = runBlocking {
        val results = BookBrowse(library) { null }.search("pride").toList()
        assertEquals(listOf(BookResults(listOf(local))), results)
    }

    @Test
    fun aCatalogBookCarriesTheHitAndItsDescription() {
        val book = BookBrowse.bookOf(catalog.hits[0], catalog.work("OL66554W"))
        assertEquals(CatalogIds.book("OL66554W"), book.id)
        assertEquals("https://covers/pride.jpg", book.artworkUrl)
        assertEquals("Elizabeth meets Darcy.", book.overview)
        assertEquals(1813, book.year)
    }
}
