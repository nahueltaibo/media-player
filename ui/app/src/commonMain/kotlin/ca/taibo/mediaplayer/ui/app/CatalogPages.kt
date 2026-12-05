package ca.taibo.mediaplayer.ui.app

import ca.taibo.mediaplayer.app.StreamingServices
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.db.OfflineKey
import ca.taibo.mediaplayer.engine.CatalogAlbum
import ca.taibo.mediaplayer.engine.CatalogArtist
import ca.taibo.mediaplayer.engine.CatalogSupersededException
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.music.AlbumAvailability
import ca.taibo.mediaplayer.streaming.CatalogIds
import ca.taibo.mediaplayer.music.TrackAvailability
import ca.taibo.mediaplayer.music.saveCatalogAlbum
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.CardStyle
import ca.taibo.mediaplayer.ui.design.MediaCard
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A catalog call's outcome, for pages that load one thing. */
internal sealed interface Load<out T> {
    data object Loading : Load<Nothing>

    data class Done<T>(val value: T) : Load<T>

    data class Failed(val message: String) : Load<Nothing>
}

@Composable
internal fun <T> load(key: Any, block: suspend () -> T): Load<T> {
    var state by remember(key) { mutableStateOf<Load<T>>(Load.Loading) }
    LaunchedEffect(key) {
        state = withContext(Dispatchers.IO) {
            runCatching<Load<T>> { Load.Done(block()) }.getOrElse {
                // A newer search is already on its way; its answer replaces this one.
                if (it is CatalogSupersededException) Load.Loading else Load.Failed(it.message ?: "Something went wrong.")
            }
        }
    }
    return state
}

@Composable
fun CatalogPage(route: Route, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val streaming = services.streaming ?: return
    when (route) {
        Route.CatalogSearch -> CatalogSearchPage(streaming, navigator, padding)
        is Route.CatalogArtist -> CatalogArtistPage(route, streaming, navigator, padding)
        is Route.CatalogAlbum -> CatalogAlbumPage(route, services, streaming, navigator, padding)
        else -> Unit
    }
}

@Composable
private fun CatalogSearchPage(streaming: StreamingServices, navigator: Navigator, padding: PaddingValues) {
    var query by rememberSaveable { mutableStateOf("") }
    var submitted by rememberSaveable { mutableStateOf("") }
    // Searches a moment after typing stops: the catalog allows one request a second.
    LaunchedEffect(query) {
        delay(600)
        submitted = query.trim()
    }
    val results = if (submitted.length >= 2) load(submitted) { streaming.catalog.searchArtists(submitted) } else null
    // Leaving the page frees the queue for the artist or album page that comes next.
    DisposableEffect(Unit) { onDispose { streaming.catalog.cancelSearch() } }
    LazyColumn(contentPadding = padding) {
        item { PageBar("Search artists", navigator) }
        item {
            // Typing starts in the box as soon as the page opens.
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { if (query.isEmpty()) focus.requestFocus() }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("An artist or band") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submitted = query.trim() }),
                modifier = Modifier.fillMaxWidth().padding(horizontal = Space.screen, vertical = Space.s).focusRequester(focus),
            )
        }
        when (results) {
            null -> Unit
            Load.Loading -> item { Spinner() }
            is Load.Failed -> item { Message(results.message) }
            is Load.Done -> {
                if (results.value.isEmpty()) item { Message("No artist by that name.") }
                items(results.value, key = { it.id }) { ArtistRow(it, navigator) }
            }
        }
    }
}

@Composable
private fun ArtistRow(artist: CatalogArtist, navigator: Navigator) {
    val c = AppTheme.colors
    Column(
        Modifier.fillMaxWidth()
            .clickable { navigator.open(Route.CatalogArtist(artist.id, artist.name)) }
            .padding(horizontal = Space.screen, vertical = Space.m),
    ) {
        Text(artist.name, style = AppTheme.type.title, color = c.text)
        val detail = listOfNotNull(artist.disambiguation, artist.country).joinToString(" · ")
        if (detail.isNotEmpty()) Text(detail, style = AppTheme.type.caption, color = c.muted)
    }
}

@Composable
private fun CatalogArtistPage(route: Route.CatalogArtist, streaming: StreamingServices, navigator: Navigator, padding: PaddingValues) {
    val albums = load(route.id) { streaming.catalog.artistAlbums(route.id) }
    LazyVerticalGrid(
        GridCells.Adaptive(150.dp),
        contentPadding = PaddingValues(
            start = Space.screen, end = Space.screen,
            top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + Space.l,
        ),
        horizontalArrangement = Arrangement.spacedBy(Space.m),
        verticalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) { PageBar(route.name, navigator) }
        when (albums) {
            Load.Loading -> item(span = { GridItemSpan(maxLineSpan) }) { Spinner() }
            is Load.Failed -> item(span = { GridItemSpan(maxLineSpan) }) { Message(albums.message) }
            is Load.Done -> items(albums.value, key = { it.id }) { album -> AlbumCard(album, navigator) }
        }
    }
}

@Composable
private fun AlbumCard(album: CatalogAlbum, navigator: Navigator) {
    val subtitle = listOfNotNull(album.year?.toString(), album.kind.takeIf { it != "Album" }).joinToString(" · ")
    MediaCard(
        album.title, subtitle.ifEmpty { null }, CardStyle.Square,
        onClick = { navigator.open(Route.CatalogAlbum(album.id, album.title)) },
        artwork = artworkOrNull(album.coverUrl),
    )
}

@Composable
private fun CatalogAlbumPage(
    route: Route.CatalogAlbum,
    services: AppServices,
    streaming: StreamingServices,
    navigator: Navigator,
    padding: PaddingValues,
) {
    val saved = load(route.id) { services.library.saveCatalogAlbum(streaming.catalog.album(route.id), services.now()) }
    var availability by remember(route) { mutableStateOf<AlbumAvailability>(AlbumAvailability.Unknown) }
    // A cached download changes a badge from Ready to stream to Downloaded.
    val changes by remember { services.library.sourcesChanged() }.collectAsState(0L)
    LaunchedEffect(saved, changes) {
        val (album, tracks) = (saved as? Load.Done)?.value ?: return@LaunchedEffect
        availability = withContext(Dispatchers.IO) { streaming.resolver.availability(album, tracks) }
    }
    LaunchedEffect(saved) {
        val (album, tracks) = (saved as? Load.Done)?.value ?: return@LaunchedEffect
        if (availability is AlbumAvailability.Unknown) availability = AlbumAvailability.Checking
        availability = withContext(Dispatchers.IO) { streaming.resolver.resolve(album, tracks) }
    }
    var versionsOpen by remember(route) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LazyColumn(contentPadding = padding) {
        item {
            PageBar("", navigator) {
                (saved as? Load.Done)?.let {
                    IconButton(onClick = { versionsOpen = true }) {
                        Icon(Icons.Filled.SwapHoriz, contentDescription = "Choose another version", tint = AppTheme.colors.text)
                    }
                    KeepOfflineButton(OfflineKey.album(it.value.first.id), services)
                }
            }
        }
        when (saved) {
            Load.Loading -> item { Spinner() }
            is Load.Failed -> item { Message(saved.message) }
            is Load.Done -> {
                val (album, tracks) = saved.value
                val known = (availability as? AlbumAvailability.Known)?.tracks.orEmpty()
                val playable = tracks.filter { known[it.id].let { a -> a != null && a != TrackAvailability.NotFound } }
                item {
                    AlbumHeader(album, availability, navigator, onRetry = {
                        availability = AlbumAvailability.Checking
                        scope.launch { availability = withContext(Dispatchers.IO) { streaming.resolver.retry(album, tracks) } }
                    })
                }
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        OfflineStatus(OfflineKey.album(album.id), tracks, services)
                    }
                }
                item { PlayButtons(playable, services, Modifier.padding(vertical = Space.m)) }
                itemsIndexed(tracks, key = { _, t -> t.id.value }) { i, track ->
                    TrackRow(
                        track, playable, services, navigator,
                        number = track.trackNumber ?: (i + 1),
                        badge = badge(known[track.id], availability),
                        enabled = track in playable,
                    )
                }
            }
        }
    }
    val done = (saved as? Load.Done)?.value
    if (versionsOpen && done != null) {
        VersionSheet(done.first, done.second, services, onChanged = { availability = it }, onDismiss = { versionsOpen = false })
    }
}

@Composable
private fun AlbumHeader(album: Album, availability: AlbumAvailability, navigator: Navigator, onRetry: () -> Unit) {
    val c = AppTheme.colors
    CoverHeader(album.artworkUrl) {
        Text(album.title, style = pageTitle, color = c.text, modifier = Modifier.padding(top = Space.l))
        val artist = album.artistId
        Text(
            album.label(),
            style = AppTheme.type.label,
            color = c.muted,
            modifier = Modifier.clickable(enabled = artist != null) {
                val id = artist?.let(CatalogIds::catalogId)
                if (id != null) navigator.open(Route.CatalogArtist(id, album.artistName ?: ""))
            }.padding(vertical = Space.xs),
        )
        val summary = when (availability) {
            AlbumAvailability.Unknown, AlbumAvailability.Checking -> "Finding a source…"
            is AlbumAvailability.Known -> {
                val values = availability.tracks.values
                when {
                    values.all { it == TrackAvailability.Downloaded } -> "Downloaded"
                    values.all { it == TrackAvailability.NotFound } -> NOT_FOUND
                    values.any { it == TrackAvailability.NotFound } ->
                        "Ready to stream · ${values.count { it == TrackAvailability.NotFound }} not found"
                    else -> "Ready to stream"
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (availability is AlbumAvailability.Checking) {
                CircularProgressIndicator(Modifier.padding(end = Space.xs).size(16.dp), strokeWidth = 2.dp)
            }
            Text(summary, style = AppTheme.type.caption, color = c.accentInk)
            if (summary == NOT_FOUND) {
                TextButton(onClick = onRetry) { Text("Retry") }
            }
        }
    }
}

private const val NOT_FOUND = "Not found"

private fun badge(track: TrackAvailability?, album: AlbumAvailability): String? = when (track) {
    TrackAvailability.Downloaded -> "Downloaded"
    TrackAvailability.ReadyToStream -> "Ready to stream"
    TrackAvailability.NotFound -> "Not found"
    null -> if (album is AlbumAvailability.Checking) "Checking…" else null
}

@Composable
internal fun Spinner() {
    Row(Modifier.fillMaxWidth().padding(Space.xl), horizontalArrangement = Arrangement.Center) { CircularProgressIndicator() }
}

@Composable
internal fun Message(text: String) {
    Text(text, style = AppTheme.type.body, color = AppTheme.colors.muted, modifier = Modifier.padding(Space.screen))
}
