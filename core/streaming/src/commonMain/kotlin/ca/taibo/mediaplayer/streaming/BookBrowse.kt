package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.engine.BookCatalog
import ca.taibo.mediaplayer.engine.BookDetail
import ca.taibo.mediaplayer.engine.BookHit
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.CatalogRefusedException
import ca.taibo.mediaplayer.engine.CatalogSupersededException
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.MediaKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Listen search results: the library's books, then Open Library's that the library doesn't list.
 * [pending] while Open Library hasn't answered; [catalogError] says why its results are missing.
 */
data class BookResults(
    val local: List<Book>,
    val catalog: List<BookHit> = emptyList(),
    val pending: Boolean = false,
    val catalogError: String? = null,
)

/**
 * Listen search and the catalog book page: the library first, so search works offline, then
 * Open Library. Calls block on the network, so call them from a background dispatcher.
 */
class BookBrowse(
    private val library: MediaLibrary,
    /** Null where the engine didn't load. */
    private val catalog: () -> BookCatalog?,
) {
    /**
     * Library books matching [query] at once, then with Open Library's added once it answers.
     * Fails with [CatalogSupersededException] when a newer search or [cancel] replaced this one.
     */
    fun search(query: String): Flow<BookResults> = flow {
        val local = local(query)
        val books = catalog()
        if (books == null) {
            emit(BookResults(local))
            return@flow
        }
        emit(BookResults(local, pending = true))
        val hits = try {
            books.search(query)
        } catch (e: CatalogSupersededException) {
            throw e
        } catch (_: CatalogRefusedException) {
            emptyList()
        } catch (e: CatalogException) {
            emit(BookResults(local, catalogError = e.message ?: "Open Library can't be reached."))
            return@flow
        }
        // A catalog book played before is in the library already, with its progress.
        val listed = local.map { it.id }.toSet()
        emit(BookResults(local, hits.filter { CatalogIds.book(it.workId) !in listed }.distinctBy { it.workId }))
    }

    /** The library's books matching [query], without asking Open Library. */
    fun local(query: String): List<Book> = library.search(query, setOf(MediaKind.Audiobook)).filterIsInstance<Book>()

    /** Drops a search still waiting for Open Library, as when the search box is cleared. */
    fun cancel() {
        catalog()?.cancelSearch()
    }

    /** The work's description and cover. Throws [CatalogException] when Open Library doesn't answer. */
    fun detail(workId: String): BookDetail =
        (catalog() ?: throw CatalogException("Open Library isn't available.")).work(workId)

    companion object {
        /** The book a catalog page plays and keeps: [hit] with what [detail] adds, once it loaded. */
        fun bookOf(hit: BookHit, detail: BookDetail?): Book = Book(
            CatalogIds.book(hit.workId), hit.title, hit.author,
            artworkUrl = hit.coverUrl ?: detail?.coverUrl, overview = detail?.description, year = hit.year,
        )
    }
}
