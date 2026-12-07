package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Season
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.SelectGesture
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.TextEntry
import ca.taibo.mediaplayer.ui.design.itemClicks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The items picked on the open page, in the order they were picked. A page lists what it shows
 * in [all], for Select all and for Shift+click to pick a run of them.
 */
@Stable
class Selection {
    private val picked = mutableStateListOf<CatalogItem>()

    /** Every item the page shows, in order. */
    var all by mutableStateOf<List<CatalogItem>>(emptyList())
        internal set

    private var anchor: MediaId? = null

    val items: List<CatalogItem> get() = picked
    val active: Boolean get() = picked.isNotEmpty()
    val size: Int get() = picked.size

    operator fun contains(id: MediaId): Boolean = picked.any { it.id == id }

    /** Whether [id] is picked while selecting, for a card's check; null when nothing is. */
    fun mark(id: MediaId): Boolean? = if (active) id in this else null

    fun pick(item: CatalogItem, gesture: SelectGesture) = when (gesture) {
        SelectGesture.Toggle -> toggle(item)
        SelectGesture.Range -> range(item)
    }

    fun toggle(item: CatalogItem) {
        val at = picked.indexOfFirst { it.id == item.id }
        if (at >= 0) picked.removeAt(at) else picked.add(item)
        anchor = item.id
    }

    /** Picks everything between the last item picked and [item], as Shift+click does in a file manager. */
    fun range(item: CatalogItem) {
        val from = all.indexOfFirst { it.id == anchor }
        val to = all.indexOfFirst { it.id == item.id }
        if (from < 0 || to < 0) return toggle(item)
        for (i in minOf(from, to)..maxOf(from, to)) add(all[i])
        anchor = item.id
    }

    fun selectAll() = all.forEach(::add)

    val allPicked: Boolean get() = all.isNotEmpty() && all.all { it.id in this }

    /** The Select all box: on when the page's every item is picked, part-way when some are. */
    val allState: ToggleableState get() = when {
        allPicked -> ToggleableState.On
        picked.isEmpty() -> ToggleableState.Off
        else -> ToggleableState.Indeterminate
    }

    /** Select all, or Select none once all are picked, which ends selecting. */
    fun toggleAll() = if (allPicked) clear() else selectAll()

    fun clear() {
        picked.clear()
        anchor = null
    }

    private fun add(item: CatalogItem) {
        if (item.id !in this) picked.add(item)
    }
}

/** The app's [Selection]. */
val LocalSelection = staticCompositionLocalOf { Selection() }

/** Tells the selection what this page shows, while it shows it. */
@Composable
internal fun SelectableItems(items: List<CatalogItem>) {
    val selection = LocalSelection.current
    DisposableEffect(selection, items) {
        selection.all = items
        onDispose { if (selection.all === items) selection.all = emptyList() }
    }
}

/** [itemClicks] for [item], picking it in the app's selection. */
@Composable
internal fun Modifier.selectableClicks(item: CatalogItem, onClick: () -> Unit, onMenu: (DpOffset?) -> Unit): Modifier {
    val selection = LocalSelection.current
    return itemClicks(onClick, onMenu, onSelect = { selection.pick(item, it) }, selecting = selection.active)
}

/** A picked row's tint. */
@Composable
internal fun Modifier.selectedTint(selected: Boolean?): Modifier =
    if (selected == true) background(AppTheme.colors.accent.copy(alpha = 0.14f)) else this

/**
 * Over the page while items are picked: how many, and what can be done with all of them. Delete
 * goes through [delete], which the Delete key uses too.
 */
@Composable
internal fun SelectionBar(selection: Selection, services: AppServices, navigator: Navigator, delete: () -> Unit, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val scope = rememberCoroutineScope()
    val items = selection.items
    Row(
        modifier.fillMaxWidth().background(c.surface2)
            // Fills in behind the status bar, and keeps its buttons clear of the system bars and
            // camera cutout, which sit at the side in landscape.
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(horizontal = Space.xs, vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = selection::clear) { Icon(Icons.Filled.Close, contentDescription = "Clear selection", tint = c.text) }
        // Select all, part-way while some are picked; once all are, it selects none.
        if (selection.all.isNotEmpty()) {
            TriStateCheckbox(
                state = selection.allState,
                onClick = selection::toggleAll,
                modifier = Modifier.semantics { contentDescription = if (selection.allPicked) "Select none" else "Select all" },
            )
        }
        // Takes what the buttons leave, and gives way to them on a narrow phone.
        Text(
            "${selection.size} selected", style = AppTheme.type.title, color = c.text, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = Space.xs).weight(1f),
        )
        if (items.all { it is Movie || it is Episode || it is Show || it is Season }) {
            IconButton(onClick = {
                scope.launch {
                    val ids = withContext(Dispatchers.IO) { episodesAndMovies(items, services) }
                    services.actions.setPlayed(ids, true)
                    selection.clear()
                }
            }) { Icon(Icons.Filled.CheckCircle, contentDescription = "Mark watched", tint = c.text) }
        }
        if (items.all { it is Track || it is Album }) {
            fun queue(next: Boolean) = scope.launch {
                val tracks = withContext(Dispatchers.IO) { tracksOf(items, services) }
                if (tracks.isEmpty()) return@launch
                if (next) services.player.playNext(tracks) else services.player.addToQueue(tracks)
                selection.clear()
            }
            IconButton(onClick = { queue(next = true) }) { Icon(Icons.Filled.SkipNext, contentDescription = "Play next", tint = c.text) }
            IconButton(onClick = { queue(next = false) }) {
                Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = "Add to queue", tint = c.text)
            }
        }
        val keeper = services.streaming?.keeper
        val deletions = LocalDeletions.current
        val downloadable = items.filter { offlineKeyOf(it) != null }
        if (keeper != null && downloadable.isNotEmpty()) {
            IconButton(onClick = {
                val keys = downloadable.mapNotNull(::offlineKeyOf)
                val what = whatOfMany(downloadable)
                scope.launch {
                    withContext(Dispatchers.IO) { keeper.setKept(keys, true) }
                    selection.clear()
                    deletions?.notify("Downloading $what")
                }
            }) { Icon(Icons.Filled.DownloadForOffline, contentDescription = "Download", tint = c.text) }
        }
        IconButton(onClick = delete) { Icon(Icons.Filled.Delete, contentDescription = "Delete", tint = c.text) }
        // One item picked gets its whole menu, which on a phone is how a long-pressed card gets one.
        // With more, its place stays empty, so the other buttons don't move under a finger.
        val single = items.singleOrNull()
        if (single != null) {
            Box { ItemMenuButton(single, services, navigator, onDeleted = selection::clear) }
        } else {
            Spacer(Modifier.size(48.dp))
        }
    }
}

private suspend fun episodesAndMovies(items: List<CatalogItem>, services: AppServices): List<MediaId> = items.flatMap {
    when (it) {
        is Show -> services.library.episodesOf(it.id).first().map { e -> e.id }
        is Season -> services.library.episodesOf(it.showId, it.number).first().map { e -> e.id }
        else -> listOf(it.id)
    }
}.distinct()

private suspend fun tracksOf(items: List<CatalogItem>, services: AppServices): List<Track> = items.flatMap {
    when (it) {
        is Album -> services.library.playableTracksOf(it.id).first()
        is Track -> listOf(it)
        else -> emptyList()
    }
}

/** How messages name several items: "3 episodes", "2 albums", or "5 items" for a mix. */
internal fun whatOfMany(items: List<CatalogItem>): String {
    items.singleOrNull()?.let { return whatOf(it) }
    val word = when {
        items.all { it is Episode } -> "episode"
        items.all { it is Movie } -> "movie"
        items.all { it is Track } -> "song"
        items.all { it is Album } -> "album"
        items.all { it is Book } -> "book"
        items.all { it is Season } -> "season"
        items.all { it is Show } -> "show"
        else -> "item"
    }
    return plural(items.size, word)
}

/**
 * The selection's desktop keys, ahead of anything on screen: Esc clears it, Delete deletes it,
 * Ctrl+A picks all the page lists. Typing in a text field and an open dialog keep their keys.
 */
object SelectionKeys {
    // Only the UI thread reads or writes these.
    internal var selection: Selection? = null
    internal var delete: (() -> Unit)? = null
    internal var busy: () -> Boolean = { false }

    fun handle(event: KeyEvent): Boolean {
        val s = selection ?: return false
        if (TextEntry.active || busy()) return false
        val ctrl = event.isCtrlPressed || event.isMetaPressed
        val ours = when (event.key) {
            Key.Escape, Key.Delete -> s.active
            Key.A -> ctrl && s.all.isNotEmpty()
            else -> false
        }
        if (!ours) return false
        if (event.type == KeyEventType.KeyDown) {
            when (event.key) {
                Key.Escape -> s.clear()
                Key.Delete -> delete?.invoke()
                else -> s.selectAll()
            }
        }
        return true
    }
}
