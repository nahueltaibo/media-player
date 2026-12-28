package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.engine.CatalogSupersededException
import ca.taibo.mediaplayer.engine.VideoHit
import ca.taibo.mediaplayer.engine.VideoKind
import ca.taibo.mediaplayer.jellyfin.MediaServer
import ca.taibo.mediaplayer.library.ScanState
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.VideoItem
import ca.taibo.mediaplayer.playback.code
import ca.taibo.mediaplayer.playback.nextToWatch
import ca.taibo.mediaplayer.playback.timeLeft
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.focusRing
import ca.taibo.mediaplayer.ui.design.CardStyle
import ca.taibo.mediaplayer.ui.design.EmptyState
import ca.taibo.mediaplayer.ui.design.MediaCard
import ca.taibo.mediaplayer.ui.design.Shelf
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.SelectMark
import ca.taibo.mediaplayer.ui.design.scaledWidth
import ca.taibo.mediaplayer.ui.design.textEntry
import ca.taibo.mediaplayer.video.WatchBrowse
import ca.taibo.mediaplayer.video.WatchEntry
import ca.taibo.mediaplayer.video.WatchResults
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class WatchFilter(val label: String) { All("All"), Movies("Movies"), Shows("Shows"), Unwatched("Unwatched") }

@Composable
fun WatchHome(services: AppServices, navigator: Navigator, padding: PaddingValues, onSettings: () -> Unit) {
    if (services.video == null) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            item { ScreenHeader("Watch", onSettings) }
            item {
                EmptyState(
                    Icons.Filled.Movie, "Video needs the Android app",
                    "Movies and shows play on the Android app for now.", Modifier.padding(top = Space.xxl),
                )
            }
        }
        return
    }
    val library = services.library
    val movies by remember { library.movies() }.collectAsState(null)
    val shows by remember { library.shows() }.collectAsState(null)
    val recent by remember { library.recentlyAddedVideos() }.collectAsState(emptyList())
    val continuing by remember { library.continueWatching() }.collectAsState(emptyList())
    val unwatched by remember { library.unwatchedVideos() }.collectAsState(emptyList())
    val progress by remember { library.videoProgress() }.collectAsState(emptyMap())
    val scan by services.scanner.state.collectAsState()
    var filter by rememberSaveable { mutableStateOf(WatchFilter.All) }
    val scope = rememberCoroutineScope()
    var folderMessage by remember { mutableStateOf<String?>(null) }
    val browse = rememberWatchBrowse(services)
    var query by rememberSaveable { mutableStateOf("") }
    var submitted by rememberSaveable { mutableStateOf("") }
    // Searches a moment after typing stops, so each key press doesn't ask TMDB.
    LaunchedEffect(query) {
        if (query.isNotBlank()) delay(400)
        submitted = query.trim()
    }
    val results by produceState<Load<WatchResults>?>(null, submitted) {
        value = if (submitted.isEmpty()) null else Load.Loading
        if (submitted.isEmpty()) return@produceState
        try {
            browse.search(submitted).flowOn(Dispatchers.IO).collect { value = Load.Done(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val shown = (value as? Load.Done)?.value?.copy(pending = false)
            value = when {
                // A newer search is already on its way; until it answers, the library's results stand.
                e is CatalogSupersededException -> shown?.let { Load.Done(it) } ?: value
                shown != null -> Load.Done(shown.copy(catalogError = e.message ?: "TMDB can't be reached."))
                else -> Load.Failed(e.message ?: "Something went wrong.")
            }
        }
    }
    var trending by remember { mutableStateOf<List<WatchEntry>>(emptyList()) }
    LaunchedEffect(Unit) {
        trending = withContext(Dispatchers.IO) { runCatching { browse.trending() }.getOrDefault(emptyList()) }
    }
    val titles by remember(services) { services.server?.recent ?: MutableStateFlow(emptyList()) }.collectAsState()
    val onServer by produceState(emptyList<WatchEntry>(), titles) {
        val hits = titles.map {
            VideoHit(it.tmdbId, if (it.isShow) VideoKind.Show else VideoKind.Movie, it.title, null, it.year, null, it.posterUrl, null)
        }
        value = withContext(Dispatchers.IO) { browse.entriesFor(hits) }
    }

    // Select all and Shift+click run over the movies, then the shows, as the shelves list them.
    SelectableItems(
        remember(movies, shows, filter) {
            val m: List<CatalogItem> = if (filter != WatchFilter.Shows) movies.orEmpty() else emptyList()
            val sh: List<CatalogItem> = if (filter != WatchFilter.Movies) shows.orEmpty() else emptyList()
            m + sh
        },
    )
    PullToRefreshServer(services.server) { LazyColumn(contentPadding = padding) {
        item { ScreenHeader("Watch", onSettings) }
        item { SearchBox(query, onChange = { query = it }, onSearch = { submitted = query.trim() }) }
        results?.let {
            searchResults(it, navigator, onSettings)
            return@LazyColumn
        }
        if (scan is ScanState.Scanning) item { ScanProgress(scan as ScanState.Scanning) }
        val loadedMovies = movies ?: return@LazyColumn
        val loadedShows = shows ?: return@LazyColumn
        if (loadedMovies.isEmpty() && loadedShows.isEmpty()) {
            // What streamed and was left part watched comes first, as on a full library.
            continuing.firstOrNull()?.let { item { Hero(it, progress, services, navigator) } }
            videoShelf("Continue watching", continuing, progress, services, navigator)
            posterShelf(ON_SERVER, onServer, WatchFilter.All, navigator)
            // Something already streamed, so saying no videos were found would be wrong; folders stay in Settings.
            if (continuing.isEmpty() && onServer.isEmpty()) item {
                FolderEmptyState(
                    services, FolderKind.Watch, Icons.Filled.Movie,
                    "Add your movies and shows",
                    "Pick a folder with video files. Movies and shows appear here, named from their files.",
                    action = "Add a watch folder",
                    modifier = Modifier.padding(top = Space.xl),
                )
            }
            posterShelf(TRENDING, trending, WatchFilter.All, navigator)
            return@LazyColumn
        }
        val hero = continuing.firstOrNull() ?: recent.firstOrNull()
        if (hero != null) item { Hero(hero, progress, services, navigator) }
        item {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = Space.screen, vertical = Space.s),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                WatchFilter.entries.forEach {
                    FilterChip(selected = filter == it, onClick = { filter = it }, label = { Text(it.label) })
                }
            }
        }
        fun keep(item: CatalogItem) = when (filter) {
            WatchFilter.All, WatchFilter.Unwatched -> true
            WatchFilter.Movies -> item is Movie
            WatchFilter.Shows -> item is Show || item is Episode
        }
        if (filter == WatchFilter.Unwatched) {
            videoShelf("Unwatched", unwatched, progress, services, navigator)
        } else {
            videoShelf("Continue watching", continuing.filter(::keep), progress, services, navigator)
            posterShelf(ON_SERVER, onServer, filter, navigator)
            videoShelf("Recently added", recent.filter(::keep), progress, services, navigator)
            if (filter != WatchFilter.Shows) videoShelf("Movies", loadedMovies, progress, services, navigator)
            if (filter != WatchFilter.Movies) videoShelf("Shows", loadedShows, progress, services, navigator)
            posterShelf(TRENDING, trending, filter, navigator)
        }
        item { Spacer(Modifier.padding(bottom = Space.xl)) }
    } }
}

/** Pulling the page down asks the user's server what it holds now; nothing to pull without one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PullToRefreshServer(server: MediaServer?, content: @Composable () -> Unit) {
    val account by remember(server) { server?.account ?: MutableStateFlow(null) }.collectAsState()
    if (server == null || account == null) return content()
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    PullToRefreshBox(
        refreshing,
        onRefresh = {
            scope.launch {
                refreshing = true
                try {
                    withContext(Dispatchers.IO) { server.refresh() }
                } finally {
                    refreshing = false
                }
            }
        },
    ) { content() }
}

// The newest unfinished item, or else the newest added, with a frame big enough to pick from.
@Composable
private fun Hero(item: CatalogItem, progress: Map<MediaId, PlaybackProgress>, services: AppServices, navigator: Navigator) {
    val c = AppTheme.colors
    val saved = progress[item.id]
    val resumes = item is Playable && saved != null && !saved.played && saved.positionMs > 0
    // A show plays what its page would: the unfinished episode, or else the next unwatched one.
    val episodes by remember(item.id) { if (item is Show) services.library.episodesOf(item.id) else flowOf(emptyList()) }
        .collectAsState(emptyList())
    val next = if (item is Show) nextToWatch(episodes, progress) else null
    val wide = AppTheme.window.wide
    BoxWithConstraints(Modifier.padding(horizontal = Space.screen, vertical = Space.s).fillMaxWidth()) {
    // A phone gets a 16:9 frame; a big screen a cinema-wide banner, as Netflix and Prime Video do,
    // so the shelves still show below it.
    val height = if (wide) (maxWidth * 0.42f).coerceAtMost(HERO_MAX_HEIGHT) else maxWidth * 9f / 16f
    // The frame grows past its height when the text needs it, as a narrow wide-class window's does,
    // so the buttons are never cut off; the picture fills whatever the frame comes to.
    Box(Modifier.fillMaxWidth().heightIn(min = height).clip(RoundedCornerShape(if (wide) 16.dp else 12.dp))) {
        Artwork(wideArtwork(item), Modifier.matchParentSize(), fallback = item.artworkUrl)
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f)))))
        if (wide) {
            // Darkens the left side, where the title and synopsis sit.
            Box(
                Modifier.matchParentSize().background(
                    Brush.horizontalGradient(0f to Color.Black.copy(alpha = 0.8f), 0.6f to Color.Transparent),
                ),
            )
        }
        Column(
            Modifier.align(Alignment.BottomStart).padding(if (wide) Space.xxl else Space.l).padding(top = Space.xl).widthIn(max = 560.dp),
        ) {
            Text(
                heroTitle(item), style = if (wide) AppTheme.type.display else AppTheme.type.section, color = Color.White,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            cardLine(item, saved)?.let { Text(it, style = AppTheme.type.caption, color = Color.White.copy(alpha = 0.8f)) }
            val overview = (item as? VideoItem)?.overview
            if (wide && overview != null) {
                Text(
                    overview, style = AppTheme.type.body, color = Color.White.copy(alpha = 0.85f), maxLines = 3,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = Space.s),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Button(
                onClick = {
                    when {
                        item is Playable -> navigator.playVideo(item, if (resumes) saved.positionMs else 0)
                        next != null -> navigator.playVideo(next.episode, next.startMs)
                        else -> open(item, navigator)
                    }
                },
                modifier = Modifier.padding(top = Space.s).focusRing(),
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null)
                Text(
                    when {
                        resumes -> "Resume"
                        item is Playable -> "Play"
                        next != null -> next.label
                        else -> "Open"
                    },
                )
            }
            // Big screens add the way to the page, beside Play, as Netflix's "More info".
            if (wide && (item is Playable || next != null)) {
                OutlinedButton(
                    onClick = { open(item, navigator) },
                    modifier = Modifier.padding(top = Space.s).focusRing(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                ) {
                    Icon(Icons.Outlined.Info, contentDescription = null)
                    Text("Details", modifier = Modifier.padding(start = Space.xs))
                }
            }
            }
        }
    }
    }
}

private val HERO_MAX_HEIGHT = 520.dp

private fun heroTitle(item: CatalogItem) = when (item) {
    is Movie -> item.year?.let { "${item.title} ($it)" } ?: item.title
    is Episode -> item.showTitle ?: item.title
    else -> item.title
}

private fun LazyListScope.videoShelf(
    title: String,
    items: List<CatalogItem>,
    progress: Map<MediaId, PlaybackProgress>,
    services: AppServices,
    navigator: Navigator,
) {
    if (items.isEmpty()) return
    item(key = title) {
        Shelf(title) {
            items(items.take(SHELF_SIZE), key = { it.id.value }) { item ->
                VideoCard(item, progress[item.id], services, navigator)
            }
        }
    }
}

/**
 * A 16:9 card with the item's frame, a progress bar when it is part watched and a check when
 * watched. Episodes and continue-watching items play; movies and shows open their page.
 * A right-click opens its menu; a long press, Ctrl+click or Shift+click selects it.
 */
@Composable
internal fun VideoCard(item: CatalogItem, saved: PlaybackProgress?, services: AppServices, navigator: Navigator) {
    val c = AppTheme.colors
    val style = CardStyle.Wide
    val menu = rememberMenuState()
    val selected = LocalSelection.current.mark(item.id)
    Column(
        Modifier.width(style.scaledWidth).clip(RoundedCornerShape(8.dp)).selectableClicks(
            item,
            onClick = {
                if (item is Episode || (item is Movie && saved != null && !saved.played && saved.positionMs > 0)) {
                    navigator.playVideo(item as Playable, saved?.takeIf { !it.played }?.positionMs ?: 0)
                } else {
                    open(item, navigator)
                }
            },
            onMenu = menu::show,
        ),
    ) {
        ItemMenu(item, menu, services, navigator, played = if (item is Playable) saved?.played == true else null)
        Box(Modifier.fillMaxWidth().aspectRatio(style.aspect).clip(RoundedCornerShape(8.dp))) {
            Artwork(wideArtwork(item), Modifier.fillMaxSize(), fallback = item.artworkUrl)
            if (selected != null) SelectMark(selected, Modifier.align(Alignment.TopStart).padding(Space.xs))
            // The watched check looks like a picked mark, so it steps aside while picking.
            if (saved?.played == true && selected == null) {
                Icon(
                    Icons.Filled.CheckCircle, contentDescription = "Watched", tint = c.accent,
                    modifier = Modifier.align(Alignment.TopEnd).padding(Space.xs),
                )
            }
            val fraction = fractionOf(saved, (item as? Playable)?.durationMs)
            if (fraction != null) {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp),
                    color = c.accent,
                    trackColor = Color.Black.copy(alpha = 0.4f),
                )
            }
        }
        Text(
            heroTitle(item), style = AppTheme.type.title, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = Space.s),
        )
        cardLine(item, saved)?.let {
            Text(it, style = AppTheme.type.caption, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** How far through [saved] is, for a progress bar; null when not started or finished. */
internal fun fractionOf(saved: PlaybackProgress?, itemDurationMs: Long?): Float? {
    if (saved == null || saved.played || saved.positionMs <= 0) return null
    val duration = saved.durationMs ?: itemDurationMs ?: return null
    return (saved.positionMs.toFloat() / duration).coerceIn(0f, 1f)
}

// "S1:E3 · Lord Snow · 12 min left" for a part-watched episode; a movie's year is in its title already.
private fun cardLine(item: CatalogItem, saved: PlaybackProgress?): String? {
    val left = saved?.takeIf { !it.played && it.positionMs > 0 }
        ?.let { timeLeft(it.positionMs, it.durationMs ?: (item as? Playable)?.durationMs) }
    return when (item) {
        is Episode -> listOfNotNull(item.code(), item.title, left).joinToString(" · ")
        is Movie -> left
        else -> null
    }
}

@Composable
internal fun rememberWatchBrowse(services: AppServices): WatchBrowse =
    remember(services) { WatchBrowse(services.library, { services.tmdb.catalog() }, onKey = { services.tmdb.reportKey(it) }) }

@Composable
private fun SearchBox(query: String, onChange: (String) -> Unit, onSearch: () -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onChange,
        placeholder = { Text("Search movies and shows") },
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) IconButton(onClick = { onChange("") }) { Icon(Icons.Filled.Close, contentDescription = "Clear search") }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch() }),
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.screen, vertical = Space.s).textEntry(),
    )
}

private fun LazyListScope.searchResults(results: Load<WatchResults>, navigator: Navigator, onSettings: () -> Unit) {
    when (results) {
        Load.Loading -> item { Spinner() }
        is Load.Failed -> item { Message(results.message) }
        is Load.Done -> {
            val found = results.value
            if (found.entries.isEmpty() && !found.pending) {
                item { Message(if (found.noKey) "Nothing in your library by that name." else "No movie or show by that name.") }
            }
            items(found.entries, key = { entryKey(it) }) { ResultRow(it, navigator) }
            if (found.pending) item { Spinner() }
            found.catalogError?.let { item { Message("Showing your library only. $it") } }
            // Without a key only the library is searched, so say why nothing comes up to stream.
            if (found.noKey) item { NoKeyNote(onSettings) }
        }
    }
}

@Composable
private fun NoKeyNote(onSettings: () -> Unit) {
    Column(Modifier.padding(horizontal = Space.screen, vertical = Space.s), verticalArrangement = Arrangement.spacedBy(Space.s)) {
        Text(
            "Movies and shows to stream come from TMDB, and this copy of the app has no TMDB key. Add one in Settings to search them.",
            style = AppTheme.type.body, color = AppTheme.colors.muted,
        )
        OutlinedButton(modifier = Modifier.focusRing(), onClick = onSettings) { Text("Open Settings") }
    }
}

private fun entryKey(entry: WatchEntry) = when (entry) {
    is WatchEntry.Local -> entry.item.id.value
    is WatchEntry.Catalog -> "tmdb:${entry.hit.kind}:${entry.hit.id}"
}

@Composable
private fun ResultRow(entry: WatchEntry, navigator: Navigator) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().clickable { openEntry(entry, navigator) }.padding(horizontal = Space.screen, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        val fallback = (entry as? WatchEntry.Local)?.item?.let(::wideArtwork)
        Artwork(entry.posterUrl, Modifier.width(56.dp).aspectRatio(2f / 3f), RoundedCornerShape(6.dp), fallback = fallback)
        Column(Modifier.weight(1f)) {
            Text(entry.title, style = AppTheme.type.title, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val kind = if (entryKind(entry) == VideoKind.Movie) "Movie" else "Show"
            val where = if (entry is WatchEntry.Local) "In your library" else null
            Text(listOfNotNull(kind, entry.year?.toString(), where).joinToString(" · "), style = AppTheme.type.caption, color = c.muted)
        }
    }
}

private fun entryKind(entry: WatchEntry) = when (entry) {
    is WatchEntry.Local -> if (entry.item is Movie) VideoKind.Movie else VideoKind.Show
    is WatchEntry.Catalog -> entry.hit.kind
}

private fun LazyListScope.posterShelf(title: String, entries: List<WatchEntry>, filter: WatchFilter, navigator: Navigator) {
    val shown = when (filter) {
        WatchFilter.All -> entries
        WatchFilter.Movies -> entries.filter { entryKind(it) == VideoKind.Movie }
        WatchFilter.Shows -> entries.filter { entryKind(it) == VideoKind.Show }
        WatchFilter.Unwatched -> emptyList()
    }
    if (shown.isEmpty()) return
    item(key = title) {
        Shelf(title) {
            items(shown, key = { entryKey(it) }) { entry ->
                MediaCard(
                    entry.title, entry.year?.toString(), CardStyle.Poster,
                    onClick = { openEntry(entry, navigator) },
                    artwork = artworkOrNull(entry.posterUrl),
                )
            }
        }
    }
}

/** A library entry opens the library's page; a TMDB one its catalog page. */
internal fun openEntry(entry: WatchEntry, navigator: Navigator) {
    when (entry) {
        is WatchEntry.Local -> open(entry.item, navigator)
        is WatchEntry.Catalog -> navigator.open(
            if (entry.hit.kind == VideoKind.Movie) Route.CatalogMovie(entry.hit.id, entry.hit.title) else Route.CatalogShow(entry.hit.id, entry.hit.title),
        )
    }
}

internal fun open(item: CatalogItem, navigator: Navigator) {
    when (item) {
        is Movie -> navigator.open(Route.Movie(item.id))
        is Show -> navigator.open(Route.Show(item.id))
        is Episode -> navigator.open(Route.Show(item.showId))
        else -> Unit
    }
}

private const val SHELF_SIZE = 20
private const val ON_SERVER = "On your server"
private const val TRENDING = "Trending this week"
