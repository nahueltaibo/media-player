package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.engine.CatalogSupersededException
import ca.taibo.mediaplayer.engine.FeedUnreadableException
import ca.taibo.mediaplayer.engine.PodcastHit
import ca.taibo.mediaplayer.library.Podcasts
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Podcast
import ca.taibo.mediaplayer.model.PodcastEpisode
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val DAY_MS = 24 * 60 * 60 * 1000L
private const val NEW_EPISODES_SHOWN = 10
private const val GRID_COLUMNS = 3

/**
 * Podcasts and audiobooks: search, Continue listening, Books, New episodes, Your podcasts and
 * Trending, with pull-to-refresh and an Add by URL menu action. Books come from the device, so
 * they show even when podcasts can't load.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListenHome(services: AppServices, navigator: Navigator, padding: PaddingValues, onSettings: () -> Unit) {
    val library = services.library
    val continuing by remember { library.continueListening() }.collectAsState(emptyList())
    val books by remember { library.books() }.collectAsState(emptyList())
    val podcasts = services.podcasts
    if (podcasts == null) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            item { ScreenHeader("Listen", onSettings) }
            // Episodes can't play without the catalog, so only books continue.
            continueShelf(continuing.filterIsInstance<Book>(), services)
            booksGrid(books, navigator)
            item {
                EmptyState(
                    Icons.Filled.Headphones, "Podcasts can't load",
                    "The app's engine library didn't load, so podcasts can't be searched or read.",
                    Modifier.padding(top = Space.xxl),
                )
            }
        }
        return
    }
    val scope = rememberCoroutineScope()
    val subscriptions by remember { library.subscriptions() }.collectAsState(null)
    val since = remember { services.now() - Podcasts.NEW_EPISODE_DAYS * DAY_MS }
    val fresh by remember { library.newEpisodes(since) }.collectAsState(emptyList())
    val downloaded by remember { library.downloadedEpisodeIds() }.collectAsState(emptySet())
    var query by rememberSaveable { mutableStateOf("") }
    var submitted by rememberSaveable { mutableStateOf("") }
    // iTunes allows about 20 searches a minute, so it searches once typing stops.
    LaunchedEffect(query) {
        if (query.isNotBlank()) delay(400)
        submitted = query.trim()
    }
    val results by produceState<Load<List<PodcastHit>>?>(null, submitted) {
        if (submitted.isEmpty()) {
            value = null
            return@produceState
        }
        value = Load.Loading
        value = try {
            Load.Done(withContext(Dispatchers.IO) { podcasts.search(submitted) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: CatalogSupersededException) {
            value
        } catch (e: Exception) {
            Load.Failed(e.message ?: "The podcast search can't be reached.")
        }
    }
    var trending by remember { mutableStateOf<List<PodcastHit>>(emptyList()) }
    LaunchedEffect(Unit) {
        trending = withContext(Dispatchers.IO) { runCatching { podcasts.trending(20) }.getOrDefault(emptyList()) }
    }
    var refreshing by remember { mutableStateOf(false) }
    var addingByUrl by remember { mutableStateOf(false) }

    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = {
            refreshing = true
            scope.launch {
                withContext(Dispatchers.IO) { podcasts.refreshAll(force = true) }
                refreshing = false
            }
        },
        modifier = Modifier.fillMaxSize(),
    ) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            item { ListenHeader(onSettings, onAddByUrl = { addingByUrl = true }) }
            item { PodcastSearchBox(query, onChange = { query = it }, onSearch = { submitted = query.trim() }) }
            if (submitted.isNotEmpty()) {
                searchResults(submitted, subscriptions.orEmpty(), results, navigator)
                return@LazyColumn
            }
            val subs = subscriptions ?: return@LazyColumn
            if (subs.isEmpty() && continuing.isEmpty() && books.isEmpty()) {
                item {
                    EmptyState(
                        Icons.Filled.Podcasts, "Find a podcast",
                        "Search for a show above, or add one by its feed's address from the menu. " +
                            "Add an audiobook folder in Settings for your books.",
                        Modifier.padding(top = Space.xl),
                    )
                }
            }
            continueShelf(continuing, services)
            booksGrid(books, navigator)
            if (fresh.isNotEmpty()) {
                item { SectionTitle("New episodes") }
                items(fresh.distinctBy { it.id }.take(NEW_EPISODES_SHOWN), key = { "new-" + it.id.value }) { episode ->
                    EpisodeRow(services, episode, progress = null, downloaded = episode.id in downloaded, showArtwork = true)
                }
            }
            if (subs.isNotEmpty()) {
                item { SectionTitle("Your podcasts") }
                items(subs.distinctBy { it.id }.chunked(GRID_COLUMNS), key = { row -> "grid-" + row.first().id.value }) { row ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = Space.screen, vertical = Space.s),
                        horizontalArrangement = Arrangement.spacedBy(Space.m),
                    ) {
                        row.forEach { podcast ->
                            Box(Modifier.weight(1f)) { PodcastTile(podcast) { navigator.open(Route.Podcast(podcast.id, podcast.title)) } }
                        }
                        repeat(GRID_COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            // Absent without a Podcast Index key.
            if (trending.isNotEmpty()) {
                item {
                    Shelf("Trending") {
                        items(trending.distinctBy { it.id }, key = { "trend-" + it.id }) { hit ->
                            MediaCard(
                                hit.title, hit.author, CardStyle.Square,
                                onClick = { navigator.open(Route.Podcast(MediaId(hit.id), hit.title, hit)) },
                                artwork = artworkOrNull(hit.artworkUrl),
                            )
                        }
                    }
                }
            }
            item { Spacer(Modifier.padding(bottom = Space.xl)) }
        }
    }
    if (addingByUrl) {
        AddByUrlDialog(podcasts, onDismiss = { addingByUrl = false }) { podcast ->
            addingByUrl = false
            navigator.open(Route.Podcast(podcast.id, podcast.title))
        }
    }
}

@Composable
private fun ListenHeader(onSettings: () -> Unit, onAddByUrl: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    ScreenHeader("Listen", onSettings) {
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "More", tint = AppTheme.colors.text) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Add by URL") }, onClick = {
                    menu = false
                    onAddByUrl()
                })
            }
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

@Composable
private fun PodcastSearchBox(query: String, onChange: (String) -> Unit, onSearch: () -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onChange,
        placeholder = { Text("Search podcasts") },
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

/** Subscriptions whose title matches first, then iTunes' results. */
private fun LazyListScope.searchResults(
    query: String,
    subscriptions: List<Podcast>,
    results: Load<List<PodcastHit>>?,
    navigator: Navigator,
) {
    val mine = subscriptions.filter { it.title.contains(query, ignoreCase = true) }.distinctBy { it.id }
    if (mine.isNotEmpty()) {
        item { SectionTitle("Your podcasts") }
        items(mine, key = { "mine-" + it.id.value }) { podcast ->
            PodcastRow(podcast.title, podcast.author, podcast.artworkUrl) { navigator.open(Route.Podcast(podcast.id, podcast.title)) }
        }
    }
    when (results) {
        null, Load.Loading -> item { LoadingRow("Searching…") }
        is Load.Failed -> item { MessageRow(results.message) }
        is Load.Done -> {
            val mineIds = mine.map { it.id.value }.toSet()
            // iTunes can list the same feed twice; each key must appear once.
            val found = results.value.filter { it.id !in mineIds }.distinctBy { it.id }
            if (found.isEmpty() && mine.isEmpty()) item { MessageRow("No podcasts found for \"$query\".") }
            if (found.isNotEmpty()) item { SectionTitle("Podcasts") }
            items(found, key = { "hit-" + it.id }) { hit ->
                PodcastRow(hit.title, hit.author, hit.artworkUrl) {
                    navigator.open(Route.Podcast(MediaId(hit.id), hit.title, hit))
                }
            }
        }
    }
}

@Composable
private fun PodcastRow(title: String, author: String?, artworkUrl: String?, onClick: () -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = Space.screen, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Artwork(artworkUrl, Modifier.size(56.dp), RoundedCornerShape(6.dp), placeholder = Icons.Filled.Podcasts)
        Column(Modifier.weight(1f).padding(start = Space.m)) {
            Text(title, style = AppTheme.type.title, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            author?.let { Text(it, style = AppTheme.type.caption, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}

@Composable
private fun PodcastTile(podcast: Podcast, onClick: () -> Unit) {
    val c = AppTheme.colors
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Artwork(
            podcast.artworkUrl, Modifier.fillMaxWidth().aspectRatio(1f), RoundedCornerShape(8.dp),
            fallback = null, placeholder = Icons.Filled.Podcasts,
        )
        Text(
            podcast.title, style = AppTheme.type.caption, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = Space.xs),
        )
    }
}

/** Episodes and books started and not finished, most recent first. */
private fun LazyListScope.continueShelf(continuing: List<Playable>, services: AppServices) {
    if (continuing.isEmpty()) return
    item {
        Shelf("Continue listening") {
            items(continuing.distinctBy { it.id }, key = { "continue-" + it.id.value }) { item -> ContinueCard(item, services) }
        }
    }
}

// A tap plays it on from where it stopped: an episode at its podcast's speed, a book at its own.
@Composable
private fun ContinueCard(item: Playable, services: AppServices) {
    val scope = rememberCoroutineScope()
    val subtitle = when (item) {
        is PodcastEpisode -> item.podcastTitle
        is Book -> item.author
        else -> null
    }
    MediaCard(
        item.title, subtitle, CardStyle.Square,
        onClick = {
            when (item) {
                is PodcastEpisode -> scope.launch { playEpisode(services, item) }
                is Book -> scope.launch { playBook(services, item.id) }
                else -> Unit
            }
        },
        artwork = artworkOrNull(item.artworkUrl),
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

/** Subscribes to a feed typed by its address; a page or any other address says it can't be read. */
@Composable
private fun AddByUrlDialog(podcasts: Podcasts, onDismiss: () -> Unit, onAdded: (Podcast) -> Unit) {
    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add by URL") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                OutlinedTextField(
                    url, { url = it; message = null }, label = { Text("Feed address") }, singleLine = true,
                    placeholder = { Text("https://example.com/feed.xml") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (busy) Text("Reading the feed…", style = AppTheme.type.caption, color = AppTheme.colors.muted)
                message?.let { Text(it, style = AppTheme.type.body, color = AppTheme.colors.accentInk) }
            }
        },
        confirmButton = {
            TextButton(enabled = url.isNotBlank() && !busy, onClick = {
                busy = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) { runCatching { podcasts.addByUrl(url) } }
                    busy = false
                    result.onSuccess(onAdded).onFailure {
                        message = when (it) {
                            is FeedUnreadableException -> "This feed can't be read"
                            else -> it.message ?: "This feed can't be read"
                        }
                    }
                }
            }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
