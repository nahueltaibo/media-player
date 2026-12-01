package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material3.AssistChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import ca.taibo.mediaplayer.db.SuggestedAlbum
import androidx.compose.ui.Modifier
import ca.taibo.mediaplayer.library.ScanState
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.CardStyle
import ca.taibo.mediaplayer.ui.design.EmptyState
import ca.taibo.mediaplayer.ui.design.MediaCard
import ca.taibo.mediaplayer.ui.design.Shelf
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun MusicHome(services: AppServices, navigator: Navigator, padding: PaddingValues, onSettings: () -> Unit) {
    val library = services.library
    val albums by remember { library.albums() }.collectAsState(null)
    val artists by remember { library.artists() }.collectAsState(emptyList())
    val recent by remember { library.recentlyPlayedFlow() }.collectAsState(emptyList())
    val most by remember { library.mostPlayed(MediaKind.Music) }.collectAsState(emptyList())
    val scan by services.scanner.state.collectAsState()
    val scope = rememberCoroutineScope()
    // Read once each time the page opens, so an album that stops playing leaves the row at
    // the next visit, never under the user's finger.
    var forYou by remember { mutableStateOf(emptyList<SuggestedAlbum>()) }
    LaunchedEffect(Unit) {
        val discovery = services.streaming?.discovery ?: return@LaunchedEffect
        forYou = withContext(Dispatchers.IO) { discovery.row() }
    }

    LazyColumn(contentPadding = padding) {
        val search = services.streaming?.let { { navigator.open(Route.CatalogSearch) } }
        item { ScreenHeader("Music", onSettings, onSearch = search) }
        if (scan is ScanState.Scanning) item { ScanProgress(scan as ScanState.Scanning) }
        val loaded = albums ?: return@LazyColumn
        if (loaded.isEmpty()) {
            item {
                EmptyState(
                    Icons.Filled.LibraryMusic,
                    "Add your music",
                    if (search == null) {
                        "Pick a folder with your music. Artists, albums and playlists appear here as it's read."
                    } else {
                        "Pick a folder with your music, or search for an artist to stream their albums."
                    },
                    Modifier.padding(top = Space.xl),
                    action = "Add a music folder",
                    onAction = {
                        scope.launch {
                            val folder = services.pickFolder() ?: return@launch
                            withContext(Dispatchers.Default) {
                                library.addFolder(folder, services.now())
                                services.scanner.scan()
                            }
                        }
                    },
                )
            }
            return@LazyColumn
        }
        item { BrowseChips(navigator) }
        if (forYou.isNotEmpty()) {
            item {
                Shelf("For you") {
                    items(forYou, key = { it.albumId.value }) { s ->
                        MediaCard(
                            s.title, s.artistName, CardStyle.Square,
                            onClick = { navigator.open(Route.CatalogAlbum(s.catalogId, s.title)) },
                            artwork = artworkOrNull(s.coverUrl),
                        )
                    }
                }
            }
        }
        playedShelf("Recently played", recent, services)
        playedShelf("Most played", most, services)
        item {
            Shelf("Albums") {
                items(loaded.take(SHELF_SIZE), key = { it.id.value }) { album ->
                    MediaCard(
                        album.title, album.artistName, CardStyle.Square,
                        onClick = { navigator.open(Route.Album(album.id)) },
                        artwork = artworkOrNull(album.artworkUrl),
                    )
                }
            }
        }
        item {
            Shelf("Artists") {
                items(artists.take(SHELF_SIZE), key = { it.id.value }) { artist ->
                    MediaCard(
                        artist.title, null, CardStyle.Circle,
                        onClick = { navigator.open(Route.Artist(artist.id, artist.title)) },
                        artwork = artworkOrNull(artist.artworkUrl),
                    )
                }
            }
        }
        item { androidx.compose.foundation.layout.Spacer(Modifier.padding(bottom = Space.xl)) }
    }
}

// Tapping a played track plays its album from that track, so the music keeps going.
private fun LazyListScope.playedShelf(title: String, items: List<CatalogItem>, services: AppServices) {
    val tracks = items.filterIsInstance<Track>()
    if (tracks.isEmpty()) return
    item {
        val scope = rememberCoroutineScope()
        Shelf(title) {
            items(tracks, key = { it.id.value }) { track ->
                MediaCard(
                    track.title, track.artistName, CardStyle.Square,
                    onClick = {
                        scope.launch {
                            val album = track.albumId
                            val context = if (album == null) listOf(track) else withContext(Dispatchers.Default) {
                                services.library.children(album).filterIsInstance<Track>()
                            }
                            services.player.playAll(context, context.indexOfFirst { it.id == track.id }.coerceAtLeast(0))
                        }
                    },
                    artwork = artworkOrNull(track.artworkUrl),
                )
            }
        }
    }
}

@Composable
private fun BrowseChips(navigator: Navigator) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = Space.screen, vertical = Space.s),
        horizontalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        listOf(
            "Liked songs" to Route.Liked,
            "Playlists" to Route.Playlists,
            "Artists" to Route.Artists,
            "Albums" to Route.Albums,
            "Songs" to Route.Songs,
            "Genres" to Route.Genres,
        ).forEach { (label, route) ->
            AssistChip(onClick = { navigator.open(route) }, label = { Text(label) })
        }
    }
}

@Composable
fun ScanProgress(scan: ScanState.Scanning) {
    val c = AppTheme.colors
    androidx.compose.foundation.layout.Column(Modifier.padding(horizontal = Space.screen, vertical = Space.s)) {
        Text("Reading your files: ${scan.read} of ${scan.toRead}", style = AppTheme.type.caption, color = c.muted)
        if (scan.toRead > 0) {
            LinearProgressIndicator(
                progress = { scan.read.toFloat() / scan.toRead },
                modifier = Modifier.padding(top = Space.xs),
            )
        }
    }
}

/** Artist and year, the line under an album's title. */
internal fun Album.label() = listOfNotNull(artistName, year?.toString()).joinToString(" · ")

private const val SHELF_SIZE = 20
