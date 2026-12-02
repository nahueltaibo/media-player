package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.library.ScanState
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.playback.code
import ca.taibo.mediaplayer.playback.nextToWatch
import ca.taibo.mediaplayer.playback.timeLeft
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.CardStyle
import ca.taibo.mediaplayer.ui.design.EmptyState
import ca.taibo.mediaplayer.ui.design.Shelf
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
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

    LazyColumn(contentPadding = padding) {
        item { ScreenHeader("Watch", onSettings) }
        if (scan is ScanState.Scanning) item { ScanProgress(scan as ScanState.Scanning) }
        val loadedMovies = movies ?: return@LazyColumn
        val loadedShows = shows ?: return@LazyColumn
        if (loadedMovies.isEmpty() && loadedShows.isEmpty()) {
            item {
                EmptyState(
                    Icons.Filled.Movie, "Add your movies and shows",
                    "Pick a folder with video files. Movies and shows appear here, named from their files.",
                    Modifier.padding(top = Space.xl),
                    action = "Add a folder",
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
            videoShelf("Recently added", recent.filter(::keep), progress, services, navigator)
            if (filter != WatchFilter.Shows) videoShelf("Movies", loadedMovies, progress, services, navigator)
            if (filter != WatchFilter.Movies) videoShelf("Shows", loadedShows, progress, services, navigator)
        }
        item { Spacer(Modifier.padding(bottom = Space.xl)) }
    }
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
    Box(
        Modifier.padding(horizontal = Space.screen, vertical = Space.s).fillMaxWidth().aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(12.dp)),
    ) {
        Artwork(wideArtwork(item), Modifier.fillMaxSize(), fallback = item.artworkUrl)
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f)))))
        Column(Modifier.align(Alignment.BottomStart).padding(Space.l)) {
            Text(heroTitle(item), style = AppTheme.type.section, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
            cardLine(item, saved)?.let { Text(it, style = AppTheme.type.caption, color = Color.White.copy(alpha = 0.8f)) }
            Button(
                onClick = {
                    when {
                        item is Playable -> navigator.playVideo(item, if (resumes) saved?.positionMs ?: 0 else 0)
                        next != null -> navigator.playVideo(next.episode, next.startMs)
                        else -> open(item, navigator)
                    }
                },
                modifier = Modifier.padding(top = Space.s),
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
        }
    }
}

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
 * Long-press marks a movie or an episode watched or unwatched.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun VideoCard(item: CatalogItem, saved: PlaybackProgress?, services: AppServices, navigator: Navigator) {
    val c = AppTheme.colors
    val scope = rememberCoroutineScope()
    val style = CardStyle.Wide
    Column(
        Modifier.width(style.width).clip(RoundedCornerShape(8.dp)).combinedClickable(
            onClick = {
                if (item is Episode || (item is Movie && saved != null && !saved.played && saved.positionMs > 0)) {
                    navigator.playVideo(item as Playable, saved?.takeIf { !it.played }?.positionMs ?: 0)
                } else {
                    open(item, navigator)
                }
            },
            onLongClick = {
                if (item is Playable) scope.launch { toggleWatched(item, saved, services) }
            },
        ),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(style.aspect).clip(RoundedCornerShape(8.dp))) {
            Artwork(wideArtwork(item), Modifier.fillMaxSize(), fallback = item.artworkUrl)
            if (saved?.played == true) {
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

// "S1:E3 · 12 min left" for a part-watched episode, the year for a movie.
private fun cardLine(item: CatalogItem, saved: PlaybackProgress?): String? {
    val left = saved?.takeIf { !it.played && it.positionMs > 0 }
        ?.let { timeLeft(it.positionMs, it.durationMs ?: (item as? Playable)?.durationMs) }
    return when (item) {
        is Episode -> listOfNotNull(item.code(), left ?: item.title).joinToString(" · ")
        is Movie -> left ?: item.year?.toString()
        else -> null
    }
}

internal suspend fun toggleWatched(item: Playable, saved: PlaybackProgress?, services: AppServices) =
    withContext(Dispatchers.Default) { services.library.setPlayed(item.id, saved?.played != true, services.now()) }

internal fun open(item: CatalogItem, navigator: Navigator) {
    when (item) {
        is Movie -> navigator.open(Route.Movie(item.id))
        is Show -> navigator.open(Route.Show(item.id))
        is Episode -> navigator.open(Route.Show(item.showId))
        else -> Unit
    }
}

private const val SHELF_SIZE = 20
