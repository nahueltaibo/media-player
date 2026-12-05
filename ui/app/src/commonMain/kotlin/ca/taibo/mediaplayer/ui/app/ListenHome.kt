package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoStories
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.db.BookRow
import ca.taibo.mediaplayer.engine.BookHit
import ca.taibo.mediaplayer.engine.CatalogSupersededException
import ca.taibo.mediaplayer.library.ScanState
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.streaming.BookBrowse
import ca.taibo.mediaplayer.streaming.BookResults
import ca.taibo.mediaplayer.streaming.CatalogIds
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.CardStyle
import ca.taibo.mediaplayer.ui.design.EmptyState
import ca.taibo.mediaplayer.ui.design.MediaCard
import ca.taibo.mediaplayer.ui.design.Shelf
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Audiobooks: a search over the library's books and Open Library's, Continue listening and the
 * Books grid. Without any book it offers to add an audiobook folder.
 */
@Composable
fun ListenHome(services: AppServices, navigator: Navigator, padding: PaddingValues, onSettings: () -> Unit) {
    val library = services.library
    val continuing by remember { library.continueListening() }.collectAsState(emptyList())
    val books by remember { library.books() }.collectAsState(null)
    val scan by services.scanner.state.collectAsState()
    val scope = rememberCoroutineScope()
    var folderMessage by remember { mutableStateOf<String?>(null) }
    val browse = remember(services) { BookBrowse(library) { services.openLibrary } }
    // Opening Open Library can block, so it is asked off the main thread.
    val catalogOn by produceState(false, services) { value = withContext(Dispatchers.IO) { services.openLibrary != null } }
    var query by rememberSaveable { mutableStateOf("") }
    var submitted by rememberSaveable { mutableStateOf("") }
    // Searches a moment after typing stops, so each key press doesn't ask Open Library.
    LaunchedEffect(query) {
        if (query.isNotBlank()) delay(400)
        submitted = query.trim()
        if (submitted.isEmpty()) withContext(Dispatchers.IO) { browse.cancel() }
    }
    // Open Library is asked once per search; the library's part is searched again as books come
    // and go (a scan's new book, a progress save), keeping the catalog's results on screen.
    // Tagged with its query, so a new query never shows the last one's books.
    val localSearch by produceState<Pair<String, List<Book>>?>(null, submitted, books) {
        val asked = submitted
        if (value?.first != asked) value = null
        if (asked.isNotEmpty()) value = asked to withContext(Dispatchers.IO) { browse.local(asked) }
    }
    val localFound = localSearch?.takeIf { it.first == submitted }?.second
    val search by produceState<BookSearch?>(null, submitted) {
        if (submitted.isEmpty()) {
            value = null
            return@produceState
        }
        val asked = submitted
        fun show(load: Load<BookResults>) {
            value = BookSearch(asked, load)
        }
        if (value?.query != asked) show(Load.Loading)
        try {
            browse.search(asked).flowOn(Dispatchers.IO).collect { show(Load.Done(it)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val shown = (value?.load as? Load.Done)?.value?.copy(pending = false)
            when {
                // A newer search is already on its way; until it answers, the library's results stand.
                e is CatalogSupersededException -> shown?.let { show(Load.Done(it)) }
                shown != null -> show(Load.Done(shown.copy(catalogError = e.message ?: "Open Library can't be reached.")))
                else -> show(Load.Failed(e.message ?: "Something went wrong."))
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
    val columns = bookColumns(maxWidth)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
        item { ScreenHeader("Listen", onSettings) }
        if (scan is ScanState.Scanning) item { ScanProgress(scan as ScanState.Scanning) }
        val loaded = books ?: return@LazyColumn
        if (loaded.isNotEmpty() || catalogOn) {
            item { BookSearchBox(query, catalogOn, onChange = { query = it }, onSearch = { submitted = query.trim() }) }
        }
        if (submitted.isNotEmpty()) {
            search?.takeIf { it.query == submitted }?.let { bookResults(it, localFound, loaded, navigator, columns) } ?: item { LoadingRow("Searching…") }
            return@LazyColumn
        }
        if (loaded.isEmpty()) {
            item {
                EmptyState(
                    Icons.Filled.Headphones,
                    "Add your audiobooks",
                    "Pick a folder with your audiobooks. Each book's own folder or file appears here as it's read.",
                    Modifier.padding(top = Space.xl),
                    action = "Add an audiobook folder",
                    onAction = {
                        folderMessage = null
                        scope.launch { folderMessage = services.pickAndAddFolder(FolderKind.Listen) }
                    },
                )
            }
            folderMessage?.let { item { FolderMessage(it) } }
            return@LazyColumn
        }
        continueShelf(continuing, services)
        booksGrid(loaded, navigator, columns)
        item { Spacer(Modifier.padding(bottom = Space.xl)) }
    }
    }
}

@Composable
internal fun SectionTitle(title: String) {
    Text(
        title,
        style = AppTheme.type.section,
        color = AppTheme.colors.text,
        modifier = Modifier.padding(horizontal = Space.screen, vertical = Space.m),
    )
}

/** A Listen search: what was asked and how far its answer got. */
private data class BookSearch(val query: String, val load: Load<BookResults>)

/** The library's books in the grid, then Open Library's as rows, with its progress or why it's missing. */
private fun LazyListScope.bookResults(search: BookSearch, localFound: List<Book>?, books: List<BookRow>, navigator: Navigator, columns: Int) {
    when (val load = search.load) {
        Load.Loading -> item { LoadingRow("Searching…") }
        is Load.Failed -> item { MessageRow(load.message) }
        is Load.Done -> {
            val found = load.value
            val rows = books.associateBy { it.book.id }
            val local = (localFound ?: found.local).map { rows[it.id] ?: BookRow(it, null) }
            val listed = local.map { it.book.id }.toSet()
            val catalog = found.catalog.filter { CatalogIds.book(it.workId) !in listed }
            booksGrid(local, navigator, columns)
            if (catalog.isNotEmpty()) {
                item { SectionTitle("From Open Library") }
                items(catalog, key = { "ol-" + it.workId }) { hit ->
                    CatalogBookRow(hit) { navigator.open(Route.CatalogBook(hit)) }
                }
            }
            if (found.pending) item { LoadingRow("Searching Open Library…") }
            found.catalogError?.let { item { MessageRow("Showing your books only. $it") } }
            if (local.isEmpty() && catalog.isEmpty() && !found.pending && found.catalogError == null) {
                item { MessageRow("No books found for \"${search.query}\".") }
            }
        }
    }
    item { Spacer(Modifier.padding(bottom = Space.xl)) }
}

/** An Open Library book in search: its cover, title, author and year. */
@Composable
private fun CatalogBookRow(hit: BookHit, onClick: () -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = Space.screen, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Artwork(hit.coverUrl, Modifier.width(56.dp).aspectRatio(2f / 3f), RoundedCornerShape(6.dp), placeholder = Icons.Filled.AutoStories)
        Column(Modifier.weight(1f)) {
            Text(hit.title, style = AppTheme.type.title, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val line = listOfNotNull(hit.author, hit.year?.toString()).joinToString(" · ")
            if (line.isNotEmpty()) Text(line, style = AppTheme.type.caption, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun BookSearchBox(query: String, catalogOn: Boolean, onChange: (String) -> Unit, onSearch: () -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onChange,
        placeholder = { Text(if (catalogOn) "Search books" else "Search your books") },
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) IconButton(onClick = { onChange("") }) { Icon(Icons.Filled.Close, contentDescription = "Clear search") }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch() }),
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.screen, vertical = Space.s),
    )
}

/** Books started and not finished, most recent first. */
private fun LazyListScope.continueShelf(continuing: List<Book>, services: AppServices) {
    if (continuing.isEmpty()) return
    item {
        Shelf("Continue listening") {
            items(continuing.distinctBy { it.id }, key = { "continue-" + it.id.value }) { book -> ContinueCard(book, services) }
        }
    }
}

// A tap plays the book on from where it stopped, at its own speed.
@Composable
private fun ContinueCard(book: Book, services: AppServices) {
    val scope = rememberCoroutineScope()
    MediaCard(
        book.title, book.author, CardStyle.Square,
        onClick = { scope.launch { playBook(services, book.id) } },
        artwork = artworkOrNull(book.artworkUrl),
    )
}

@Composable
internal fun LoadingRow(text: String) {
    Text(text, style = AppTheme.type.body, color = AppTheme.colors.muted, modifier = Modifier.padding(horizontal = Space.screen, vertical = Space.m))
}

@Composable
internal fun MessageRow(text: String) {
    Text(text, style = AppTheme.type.body, color = AppTheme.colors.accentInk, modifier = Modifier.padding(horizontal = Space.screen, vertical = Space.m))
}
