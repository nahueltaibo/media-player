package ca.taibo.mediaplayer.ui.app

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.OfflinePin
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ca.taibo.mediaplayer.db.OfflineKey
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.music.OfflineKeeper
import ca.taibo.mediaplayer.music.OfflineProgress
import ca.taibo.mediaplayer.streaming.CatalogIds
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.ui.design.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Keeps an album, book or playlist offline, or stops; [key] is an [ca.taibo.mediaplayer.db.OfflineKey].
 * [beforeKeep] runs first, off the main thread, as a catalog book's page saves the book.
 */
@Composable
internal fun KeepOfflineButton(key: String, services: AppServices, beforeKeep: suspend () -> Unit = {}) {
    val keeper = services.streaming?.keeper ?: return
    val kept by remember(key) { keeper.isKept(key) }.collectAsState(false)
    val scope = rememberCoroutineScope()
    IconButton(onClick = {
        scope.launch(Dispatchers.IO) {
            if (!kept) beforeKeep()
            keeper.setKept(key, !kept)
        }
    }) {
        Icon(
            if (kept) Icons.Filled.OfflinePin else Icons.Filled.DownloadForOffline,
            contentDescription = if (kept) "Stop keeping offline" else "Keep offline",
            tint = if (kept) AppTheme.colors.accentInk else AppTheme.colors.text,
        )
    }
}

/** "Downloading 3 of 10" while a kept collection downloads, then "Downloaded". */
@Composable
internal fun OfflineStatus(key: String, tracks: List<Track>, services: AppServices, modifier: Modifier = Modifier) =
    OfflineStatusOf(key, tracks, services, "finding a source…", modifier) { it.progress(tracks) }

/** As [OfflineStatus], for a kept book's parts. Before a copy is found it says it is looking. */
@Composable
internal fun BookOfflineStatus(book: MediaId, services: AppServices, modifier: Modifier = Modifier) =
    OfflineStatusOf(OfflineKey.book(book), book, services, "finding a copy…", modifier) { it.bookProgress(book) }

@Composable
private fun OfflineStatusOf(
    key: String,
    input: Any,
    services: AppServices,
    finding: String,
    modifier: Modifier,
    measure: (OfflineKeeper) -> OfflineProgress,
) {
    val keeper = services.streaming?.keeper
    val kept by remember(key) { keeper?.isKept(key) ?: flowOf(false) }.collectAsState(false)
    val changes by remember { services.library.sourcesChanged() }.collectAsState(0L)
    var progress by remember(key) { mutableStateOf<OfflineProgress?>(null) }
    LaunchedEffect(kept, input, changes) {
        progress = if (kept && keeper != null) withContext(Dispatchers.IO) { measure(keeper) } else null
    }
    val p = progress ?: return
    val text = when {
        p.complete -> "Downloaded"
        p.total == 0 -> "Kept offline · $finding"
        else -> "Downloading ${p.done} of ${p.total}"
    }
    Text(text, style = AppTheme.type.caption, color = AppTheme.colors.accentInk, modifier = modifier)
}

/**
 * What keeps [item] offline: catalog albums, tracks and books, and TMDB movies and episodes. Null
 * for the user's own files, already on the device, and for what can't be kept, such as a show.
 */
internal fun offlineKeyOf(item: CatalogItem): String? = when (item) {
    is Album -> OfflineKey.album(item.id).takeIf { CatalogIds.isCatalog(item.id) }
    is Track -> OfflineKey.item(item.id).takeIf { CatalogIds.isCatalog(item.id) }
    is Book -> OfflineKey.book(item.id).takeIf { CatalogIds.workId(item.id) != null }
    is Movie, is Episode -> OfflineKey.item(item.id).takeIf { TmdbIds.isVideo(item.id) }
    else -> null
}

/** Which of some items are kept offline, which are on the device, and how far the kept ones got. */
internal data class KeptState(val kept: Set<MediaId>, val onDevice: Set<MediaId>, val progress: OfflineProgress?)

/**
 * Where kept [ids] are: "Downloading 3 of 10", or "Downloaded" once all are on the device; no
 * progress while none of them is kept. Follows each new download.
 */
@Composable
internal fun rememberKeptProgress(ids: List<MediaId>, services: AppServices): KeptState {
    val keeper = services.streaming?.keeper ?: return KeptState(emptySet(), emptySet(), null)
    val keys = remember(ids) { ids.map { OfflineKey.item(it) } }
    val keptKeys by remember(keys) { keeper.keptAmong(keys) }.collectAsState(emptySet())
    val kept = remember(keptKeys, ids) { ids.filter { OfflineKey.item(it) in keptKeys }.toSet() }
    val changes by remember { services.library.sourcesChanged() }.collectAsState(0L)
    var onDevice by remember(ids) { mutableStateOf(emptySet<MediaId>()) }
    LaunchedEffect(ids, changes) {
        onDevice = if (ids.isEmpty()) emptySet() else withContext(Dispatchers.IO) { keeper.onDevice(ids) }
    }
    val progress = if (kept.isEmpty()) null else OfflineProgress(kept.count { it in onDevice }, kept.size)
    return KeptState(kept, onDevice, progress)
}

/** "Downloading 3 of 10" or "Downloaded", as [OfflineStatus] says it. */
internal fun keptText(p: OfflineProgress): String = when {
    p.complete -> "Downloaded"
    p.total == 0 -> "Downloading · finding a source…"
    else -> "Downloading ${p.done} of ${p.total}"
}
