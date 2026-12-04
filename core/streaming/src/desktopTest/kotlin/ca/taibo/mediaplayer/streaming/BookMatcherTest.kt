package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.BookCatalog
import ca.taibo.mediaplayer.engine.BookDetail
import ca.taibo.mediaplayer.engine.BookHit
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.CatalogRefusedException
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Open Library as recorded for a few works, counting what it is asked. */
private class FakeOpenLibrary(var down: Boolean = false, var refuseWorks: Boolean = false) : BookCatalog {
    val asked = mutableListOf<String>()

    private val works = listOf(
        BookHit("OL66554W", "Pride and Prejudice", "Jane Austen", 1813, "https://covers/pride.jpg"),
        BookHit("OL893415W", "Dune", "Frank Herbert", 1965, "https://covers/dune.jpg"),
        BookHit("OL893416W", "Dune Messiah", "Frank Herbert", 1969, null),
    )

    override fun search(query: String) = lookup(query, null)

    override fun lookup(title: String, author: String?): List<BookHit> {
        asked += listOfNotNull(title, author).joinToString(" / ")
        if (down) throw CatalogException("Open Library didn't answer.")
        return works.filter { w ->
            title.lowercase() in w.title.lowercase() && (author == null || author.lowercase() == w.author?.lowercase())
        }
    }

    override fun work(workId: String): BookDetail {
        asked += workId
        if (down) throw CatalogException("Open Library didn't answer.")
        if (refuseWorks) throw CatalogRefusedException("Open Library doesn't know that book.")
        val hit = works.first { it.workId == workId }
        return BookDetail(workId, hit.title, "About ${hit.title}.", hit.coverUrl)
    }
}

class BookMatcherTest {
    private val library = openMediaLibrary(null)
    private val catalog = FakeOpenLibrary()
    private var clock = 1_000L
    private val matcher = BookMatcher(library, { catalog }, { clock })

    private fun book(id: String, title: String, author: String?, cover: String? = null, overview: String? = null) =
        Book(MediaId(id), title, author, artworkUrl = cover, overview = overview).also { library.upsert(it, 1) }

    private fun stored(id: String) = library.item(MediaId(id)) as Book

    @Test
    fun aBookWithoutACoverGetsOpenLibrarysCoverAndDescription() = runBlocking {
        book("local:book:1", "Pride and Prejudice", "Jane Austen; read by Karen Savage")
        assertEquals(BookMatcher.Outcome.Done, matcher.matchPending())
        val pride = stored("local:book:1")
        assertEquals("https://covers/pride.jpg", pride.artworkUrl)
        assertEquals("About Pride and Prejudice.", pride.overview)
    }

    @Test
    fun aWorkOpenLibraryWontGiveStillLeavesTheSearchsCover() = runBlocking {
        catalog.refuseWorks = true
        book("local:book:1", "Pride and Prejudice", "Jane Austen")
        assertEquals(BookMatcher.Outcome.Done, matcher.matchPending())
        val pride = stored("local:book:1")
        assertEquals("https://covers/pride.jpg", pride.artworkUrl)
        assertNull(pride.overview)
        assertTrue(library.booksToMatch(clock).isEmpty(), "it waits for the retry")
    }

    @Test
    fun aBookKeepsItsOwnCoverAndOnlyGainsADescription() = runBlocking {
        book("local:book:1", "Dune", "Frank Herbert", cover = "file:///covers/dune-scan.jpg")
        matcher.matchPending()
        val dune = stored("local:book:1")
        assertEquals("file:///covers/dune-scan.jpg", dune.artworkUrl)
        assertEquals("About Dune.", dune.overview)
        assertTrue(library.booksToMatch(clock).isEmpty(), "matched books wait for the retry")
    }

    @Test
    fun aBookWithBothIsNeverAsked() = runBlocking {
        book("local:book:1", "Dune", "Frank Herbert", cover = "file:///dune.jpg", overview = "Spice.")
        matcher.matchPending()
        assertTrue(catalog.asked.isEmpty())
    }

    @Test
    fun aMissIsAskedAgainOnlyAfterTwoWeeks() = runBlocking {
        book("local:book:1", "My Holiday Recordings", null)
        matcher.matchPending()
        assertEquals(1, catalog.asked.size)
        assertNull(stored("local:book:1").artworkUrl)
        clock += 13 * 24 * 60 * 60_000L
        matcher.matchPending()
        assertEquals(1, catalog.asked.size)
        clock += 2 * 24 * 60 * 60_000L
        matcher.matchPending()
        assertEquals(2, catalog.asked.size)
    }

    @Test
    fun catalogBooksAreNeverMatched() = runBlocking {
        book("ol:work:OL66554W", "Pride and Prejudice", "Jane Austen")
        assertEquals(BookMatcher.Outcome.Done, matcher.matchPending())
        assertTrue(catalog.asked.isEmpty())
        assertTrue(library.booksToMatch(Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun anUnreachableCatalogStopsThePassAndLeavesBooksDue() = runBlocking {
        catalog.down = true
        listOf("Dune", "Emma", "Persuasion", "Pride and Prejudice").forEachIndexed { i, t -> book("local:book:$i", t, null) }
        assertEquals(BookMatcher.Outcome.Unreachable, matcher.matchPending())
        assertEquals(BookMatcher.MAX_FAILURES, catalog.asked.size)
        assertEquals(4, library.booksToMatch(0).size)
    }

    @Test
    fun aTitleThatOnlyHoldsAnotherNeedsItsAuthor() {
        val messiah = BookHit("OL893416W", "Dune Messiah", "Frank Herbert", 1969, null)
        val lookup = { author: String? -> listOf(messiah).filter { author == null || author == it.author } }
        assertNull(BookMatcher.pick("Dune", null, lookup))
        assertEquals("OL893416W", BookMatcher.pick("Dune Messiah", null, lookup)?.workId)
        assertEquals("OL893416W", BookMatcher.pick("Dune Messiah (Unabridged)", "Frank Herbert", lookup)?.workId)
        assertNull(BookMatcher.pick("Dune Messiah", "Someone Else", lookup))
    }
}
