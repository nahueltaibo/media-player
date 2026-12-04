package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import ca.taibo.mediaplayer.db.BookRow
import ca.taibo.mediaplayer.library.ScanState
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.CardStyle
import ca.taibo.mediaplayer.ui.design.EmptyState
import ca.taibo.mediaplayer.ui.design.MediaCard
import ca.taibo.mediaplayer.ui.design.Shelf
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Audiobooks: a search over the books on the device, Continue listening and the Books grid.
 * Without any book it offers to add an audiobook folder.
 */
@Composable
fun ListenHome(services: AppServices, navigator: Navigator, padding: PaddingValues, onSettings: () -> Unit) {
    val library = services.library
    val continuing by remember { library.continueListening() }.collectAsState(emptyList())
    val books by remember { library.books() }.collectAsState(null)
    val scan by services.scanner.state.collectAsState()
    val scope = rememberCoroutineScope()
    var folderMessage by remember { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var submitted by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(query) {
        if (query.isNotBlank()) delay(200)
        submitted = query.trim()
    }
    // Searched again as books come and go, so a scan's new book shows up in the results.
    val results by produceState<List<BookRow>?>(null, submitted, books) {
        val all = books
        value = if (submitted.isEmpty() || all == null) {
            null
        } else {
            val found = withContext(Dispatchers.IO) { library.search(submitted, kinds = setOf(MediaKind.Audiobook)) }
            val rows = all.associateBy { it.book.id }
            found.filterIsInstance<Book>().map { rows[it.id] ?: BookRow(it, null) }
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
        item { ScreenHeader("Listen", onSettings) }
        if (scan is ScanState.Scanning) item { ScanProgress(scan as ScanState.Scanning) }
        val loaded = books ?: return@LazyColumn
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
        item { BookSearchBox(query, onChange = { query = it }, onSearch = { submitted = query.trim() }) }
        if (submitted.isNotEmpty()) {
            val found = results
            when {
                found == null -> item { LoadingRow("Searching…") }
                found.isEmpty() -> item { MessageRow("No books found for \"$submitted\".") }
                else -> booksGrid(found, navigator)
            }
            return@LazyColumn
        }
        continueShelf(continuing.filterIsInstance<Book>(), services)
        booksGrid(loaded, navigator)
        item { Spacer(Modifier.padding(bottom = Space.xl)) }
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

@Composable
private fun BookSearchBox(query: String, onChange: (String) -> Unit, onSearch: () -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onChange,
        placeholder = { Text("Search your books") },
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
