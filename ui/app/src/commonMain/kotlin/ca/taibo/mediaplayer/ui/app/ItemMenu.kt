package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.DpOffset
import ca.taibo.mediaplayer.app.DeletePlan
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Season
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.ui.design.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The open/closed state of an item's menu, and where a right-click put it. */
internal class MenuState {
    var open by mutableStateOf(false)
    var offset by mutableStateOf(DpOffset.Zero)

    fun show(at: DpOffset?) {
        offset = at ?: DpOffset.Zero
        open = true
    }
}

@Composable
internal fun rememberMenuState() = remember { MenuState() }

/** A ⋮ button that opens [item]'s menu, for page headers and rows. */
@Composable
internal fun ItemMenuButton(
    item: CatalogItem,
    services: AppServices,
    navigator: Navigator,
    played: Boolean? = null,
    onDeleted: () -> Unit = {},
) {
    val menu = rememberMenuState()
    Box {
        IconButton(onClick = { menu.show(null) }) {
            Icon(Icons.Filled.MoreVert, contentDescription = "More for ${titleOf(item)}", tint = AppTheme.colors.muted)
        }
        ItemMenu(item, menu, services, navigator, played, onDeleted)
    }
}

/**
 * What can be done with [item], anchored to its parent Box. [played] is whether it was watched
 * or finished, where that applies. [onDeleted] runs once a delete took the item off the device,
 * as for a page to close.
 */
@Composable
internal fun ItemMenu(
    item: CatalogItem,
    menu: MenuState,
    services: AppServices,
    navigator: Navigator,
    played: Boolean? = null,
    onDeleted: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    fun close() {
        menu.open = false
    }
    fun tracks(block: suspend () -> List<Track>, then: (List<Track>) -> Unit) {
        close()
        scope.launch {
            val list = withContext(Dispatchers.IO) { block() }
            if (list.isNotEmpty()) then(list)
        }
    }
    fun episodes(): suspend () -> List<MediaId> = {
        when (item) {
            is Show -> services.library.episodesOf(item.id).first().map { it.id }
            is Season -> services.library.episodesOf(item.showId, item.number).first().map { it.id }
            else -> listOf(item.id)
        }
    }
    DropdownMenu(expanded = menu.open, onDismissRequest = ::close, offset = menu.offset) {
        when (item) {
            is Album -> {
                val list = suspend { services.library.playableTracksOf(item.id).first() }
                Entry("Play", Icons.Filled.PlayArrow) { tracks(list) { services.player.playAll(it) } }
                Entry("Shuffle", Icons.Filled.Shuffle) { tracks(list) { services.player.playAll(it, shuffle = true) } }
                Entry("Play next", Icons.Filled.SkipNext) { tracks(list) { services.player.playNext(it) } }
                Entry("Add to queue", Icons.AutoMirrored.Filled.QueueMusic) { tracks(list) { services.player.addToQueue(it) } }
                val artist = item.artistId
                if (artist != null) {
                    Entry("Go to artist", Icons.Filled.Person) {
                        close()
                        navigator.open(Route.Artist(artist, item.artistName.orEmpty()))
                    }
                }
            }
            is Artist -> {
                val list = suspend { services.library.tracksBy(item.id).first() }
                Entry("Play", Icons.Filled.PlayArrow) { tracks(list) { services.player.playAll(it) } }
                Entry("Shuffle", Icons.Filled.Shuffle) { tracks(list) { services.player.playAll(it, shuffle = true) } }
            }
            is Movie, is Episode -> {
                if (played != null) {
                    Entry(if (played) "Mark unwatched" else "Mark watched", if (played) Icons.Filled.RadioButtonUnchecked else Icons.Filled.CheckCircle) {
                        close()
                        services.actions.setPlayed(listOf(item.id), !played)
                    }
                }
                // A TMDB episode's show is the page it is listed on.
                if (item is Episode && !TmdbIds.isVideo(item.id)) {
                    Entry("Go to show", Icons.Filled.Tv) {
                        close()
                        navigator.open(Route.Show(item.showId))
                    }
                }
            }
            is Show, is Season -> {
                val ids = episodes()
                Entry("Mark all watched", Icons.Filled.CheckCircle) {
                    close()
                    scope.launch { services.actions.setPlayed(withContext(Dispatchers.IO) { ids() }, true) }
                }
                Entry("Mark all unwatched", Icons.Filled.RadioButtonUnchecked) {
                    close()
                    scope.launch { services.actions.setPlayed(withContext(Dispatchers.IO) { ids() }, false) }
                }
            }
            is Book -> {
                Entry("Play", Icons.Filled.PlayArrow) {
                    close()
                    scope.launch { services.books.play(item.id) }
                }
                if (played != null) {
                    Entry(if (played) "Mark not finished" else "Mark finished", if (played) Icons.Filled.RadioButtonUnchecked else Icons.Filled.CheckCircle) {
                        close()
                        services.actions.setPlayed(listOf(item.id), !played)
                    }
                }
            }
            else -> Unit
        }
        DownloadEntry(item, services, ::close)
        DeleteEntries(item, menu.open, services, ::close, onDeleted)
    }
}

/**
 * Download for what streams, so it plays offline, or Cancel download while it is kept and not yet
 * on the device. Once it is, the delete entry removes it.
 */
@Composable
private fun DownloadEntry(item: CatalogItem, services: AppServices, close: () -> Unit) {
    val keeper = services.streaming?.keeper ?: return
    val key = offlineKeyOf(item) ?: return
    val kept by remember(key) { keeper.isKept(key) }.collectAsState(false)
    // Albums and books show their progress on their pages; a lone item shows it here.
    val single = item is Track || item is Movie || item is Episode
    val state = rememberKeptProgress(if (single) listOf(item.id) else emptyList(), services)
    val progress = state.progress
    val deletions = LocalDeletions.current
    val scope = rememberCoroutineScope()
    fun keep(on: Boolean) {
        close()
        scope.launch {
            withContext(Dispatchers.IO) { keeper.setKept(key, on) }
            deletions?.notify(if (on) "Downloading ${whatOf(item)}" else "Stopped downloading ${whatOf(item)}")
        }
    }
    when {
        // Already on the device, as a finished download that was then let go: Remove download covers it.
        !kept && item.id in state.onDevice -> Unit
        !kept -> Entry("Download", Icons.Filled.DownloadForOffline) { keep(true) }
        !single -> Entry("Stop keeping offline", Icons.Filled.Close) { keep(false) }
        progress?.complete != true -> Entry("Cancel download", Icons.Filled.Close) { keep(false) }
    }
}

/**
 * The end of an item's menu: Show in folder for one of the user's files where the platform can,
 * and the delete that fits where its bytes are. Worked out each time the menu [open]s.
 */
@Composable
internal fun DeleteEntries(item: CatalogItem, open: Boolean, services: AppServices, close: () -> Unit, onDeleted: () -> Unit = {}) {
    val deletions = LocalDeletions.current ?: return
    var plan by remember(item.id) { mutableStateOf<DeletePlan?>(null) }
    var streamed by remember(item.id) { mutableStateOf(false) }
    LaunchedEffect(open, item.id) {
        if (!open) return@LaunchedEffect
        val p = deletions.plan(listOf(item.id))
        // Torrent data counts only while the engine holds some of it.
        val live = withContext(Dispatchers.IO) { services.streaming?.engine?.torrents()?.toSet().orEmpty() }
        // A TMDB video shares its season pack with the other episodes: only its own download counts.
        streamed = !TmdbIds.isVideo(item.id) && p.torrents.any { it in live }
        plan = p
    }
    val p = plan ?: return
    val reveal = services.pickers.reveal
    val single = p.files.singleOrNull()
    if (reveal != null && single != null) {
        Entry("Show in folder", Icons.Filled.FolderOpen) {
            close()
            reveal(single.uri)
        }
    }
    val label = deleteLabel(p, streamed) ?: return
    HorizontalDivider()
    Entry(label, if (p.files.isNotEmpty()) Icons.Filled.Delete else Icons.Filled.RemoveCircleOutline) {
        close()
        // Runs after the menu closed, on the window's scope: a page whose item went closes.
        deletions.delete(listOf(item.id), whatOf(item)) { if (services.library.item(item.id) == null) onDeleted() }
    }
}

/** "Delete from device" for the user's files, "Remove download" for torrent data; null with neither. */
internal fun deleteLabel(plan: DeletePlan, streamed: Boolean): String? = when {
    plan.files.isNotEmpty() -> "Delete from device"
    plan.downloads.isNotEmpty() || streamed -> "Remove download"
    else -> null
}

/** How messages name [item]: its title, with the show for a season. */
internal fun whatOf(item: CatalogItem): String = when (item) {
    is Season -> item.title
    is Episode -> "“${item.title}”"
    else -> "“${titleOf(item)}”"
}

private fun titleOf(item: CatalogItem) = item.title

@Composable
private fun Entry(label: String, icon: ImageVector, onClick: () -> Unit) = DropdownMenuItem(
    text = { Text(label) },
    leadingIcon = { Icon(icon, contentDescription = null) },
    onClick = onClick,
)
