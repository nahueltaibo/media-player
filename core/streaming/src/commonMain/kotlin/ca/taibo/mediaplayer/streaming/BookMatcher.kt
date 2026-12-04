package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.engine.BookCatalog
import ca.taibo.mediaplayer.engine.BookHit
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.CatalogRefusedException
import ca.taibo.mediaplayer.model.Book
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * Gives local books without a cover or a description Open Library's, matched by title and
 * author. Lookups run one at a time and the catalog caches every answer. A book with its own
 * cover or description keeps it. While Open Library can't be reached the pass stops and tries
 * again after [retryMs]; a book with no match is asked again after two weeks, checked daily.
 */
class BookMatcher(
    private val library: MediaLibrary,
    /** Null where the engine didn't load. */
    private val catalog: () -> BookCatalog?,
    private val now: () -> Long,
    private val retryMs: Long = 15 * 60_000L,
    /** How often to look again without a change, so misses come due after their two weeks. */
    private val recheckMs: Long = 24 * 60 * 60_000L,
) {
    enum class Outcome { Done, NoCatalog, Unreachable }

    fun follow(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        val daily = flow {
            while (true) {
                delay(recheckMs)
                emit(Unit)
            }
        }
        merge(library.unmatchedBooks().map { }, daily).conflate().collect {
            while (matchPending() == Outcome.Unreachable) delay(retryMs)
        }
    }

    /** One pass over every book due a match. Blocks on the network. */
    suspend fun matchPending(): Outcome {
        val books = catalog() ?: return Outcome.NoCatalog
        // A title Open Library refuses or a work it doesn't know is a miss for that book alone;
        // any other failure is skipped, and several in a row mean it is out of reach.
        var failures = 0
        for (book in library.booksToMatch(now() - RETRY_MISSES_MS)) {
            currentCoroutineContext().ensureActive()
            try {
                match(books, book)
                failures = 0
            } catch (_: CatalogRefusedException) {
                library.saveBookMatch(book.id, null, null, now())
                failures = 0
            } catch (_: CatalogException) {
                if (++failures >= MAX_FAILURES) return Outcome.Unreachable
            }
        }
        return if (failures > 0) Outcome.Unreachable else Outcome.Done
    }

    private fun match(books: BookCatalog, book: Book) {
        val pick = pick(book.title, book.author) { author -> books.lookup(book.title.take(200), author?.take(200)) }
        if (pick == null) return library.saveBookMatch(book.id, null, null, now())
        // The description is the work's own record: only asked for when the book lacks one. A work
        // Open Library won't give still leaves the search's cover.
        val detail = if (book.overview == null) {
            try {
                books.work(pick.workId)
            } catch (_: CatalogRefusedException) {
                null
            }
        } else {
            null
        }
        library.saveBookMatch(book.id, pick.coverUrl ?: detail?.coverUrl, detail?.description, now())
    }

    internal companion object {
        const val MAX_FAILURES = 3
        const val RETRY_MISSES_MS = 14 * 24 * 60 * 60_000L

        /**
         * The best hit for a book titled [title] by [author]. Asked with the author first, then
         * without, as tags often name the narrator too. A title that only holds the other's, as
         * "Dune" in "Dune Messiah", needs the author to agree; with no author only the same title counts.
         */
        fun pick(title: String, author: String?, lookup: (author: String?) -> List<BookHit>): BookHit? {
            if (normalized(title).isEmpty()) return null
            val byAuthor = author?.let { a -> lookup(a).filter { fit(title, it) > 0 }.maxByOrNull { fit(title, it) } }
            if (byAuthor != null) return byAuthor
            return lookup(null).filter { authorFits(author, it.author) }.maxByOrNull { fit(title, it) }?.takeIf {
                val fit = fit(title, it)
                fit == 2 || (fit == 1 && author != null)
            }
        }

        /** 2 when the titles are the same, ignoring case and punctuation; 1 when one holds the other; else 0. */
        fun fit(title: String, hit: BookHit): Int {
            val mine = normalized(title)
            val theirs = normalized(hit.title)
            return when {
                mine == theirs -> 2
                mine.length >= 4 && theirs.length >= 4 && (theirs in mine || mine in theirs) -> 1
                else -> 0
            }
        }

        /** Whether a word of the book's [author] of three letters or more names the hit's; true when either is unknown. */
        fun authorFits(author: String?, hitAuthor: String?): Boolean {
            if (author == null || hitAuthor == null) return true
            val theirs = words(hitAuthor)
            return words(author).any { it.length >= 3 && it in theirs }
        }

        fun normalized(text: String) = text.lowercase().replace("&", "and").filter(Char::isLetterOrDigit)

        private fun words(text: String) = text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.toSet()
    }
}
