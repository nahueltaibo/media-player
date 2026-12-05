package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.db.StoredFile
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.SelectMark
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/** One album, show, book or movie on the device: how many files it has there and their size. */
internal data class StorageEntry(val item: CatalogItem, val files: Int, val bytes: Long)

/** The entries in one of the user's folders, or in the downloads when [folder] is null. */
internal data class StorageGroup(val folder: String?, val entries: List<StorageEntry>) {
    val bytes: Long get() = entries.sumOf { it.bytes }
}

/**
 * Sorts [files] into the user's folders and the downloads, biggest first, with each file under
 * what a person would delete: a song's album, an episode's show, a part's book. [itemOf] reads
 * the library; files of items it no longer knows are left out.
 */
internal fun storageGroups(files: List<StoredFile>, itemOf: (MediaId) -> CatalogItem?): List<StorageGroup> {
    fun owner(item: CatalogItem): CatalogItem = when (item) {
        is Track -> item.albumId?.let(itemOf) as? Album ?: item
        is Episode -> itemOf(item.showId) as? Show ?: item
        is BookPart -> itemOf(item.bookId) as? Book ?: item
        else -> item
    }
    val owners = HashMap<MediaId, CatalogItem?>()
    return files.groupBy { it.folder }.map { (folder, inFolder) ->
        val entries = inFolder.mapNotNull { file ->
            val owner = owners.getOrPut(file.item) { itemOf(file.item)?.let(::owner) } ?: return@mapNotNull null
            owner to file
        }.groupBy({ it.first.id }) { it }.map { (_, pairs) ->
            StorageEntry(pairs.first().first, pairs.size, pairs.sumOf { it.second.sizeBytes })
        }.sortedByDescending { it.bytes }
        StorageGroup(folder, entries)
    }.filter { it.entries.isNotEmpty() }
        // The user's folders by size, then the downloads.
        .sortedWith(compareBy<StorageGroup> { it.folder == null }.thenByDescending { it.bytes })
}

/**
 * Everything the library keeps on this device, per folder and in the downloads, biggest first,
 * for cleaning up. A tap picks an entry; the selection bar deletes what is picked.
 */
@Composable
internal fun StoragePage(services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val c = AppTheme.colors
    val groups by remember {
        services.library.storedFiles().map { storageGroups(it, services.library::item) }.flowOn(Dispatchers.Default)
    }.collectAsState(null)
    val selection = LocalSelection.current
    SelectableItems(remember(groups) { groups.orEmpty().flatMap { g -> g.entries.map { it.item } }.distinctBy { it.id } })
    LazyColumn(contentPadding = padding) {
        item { PageBar("Storage", navigator) }
        val loaded = groups ?: return@LazyColumn
        item {
            val total = loaded.sumOf { it.bytes }
            Text(
                if (loaded.isEmpty()) {
                    "Nothing from your folders or downloads is in the library yet."
                } else {
                    "${bytesLabel(total)} on this device. Tap items to pick them, then delete them from the bar at the top."
                },
                style = AppTheme.type.body, color = c.muted,
                modifier = Modifier.padding(horizontal = Space.screen, vertical = Space.s),
            )
        }
        loaded.forEach { group ->
            item(key = "group:${group.folder}") {
                Row(Modifier.fillMaxWidth().padding(horizontal = Space.screen, vertical = Space.m), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        group.folder?.let(services.pickers.folderLabel) ?: "Downloads",
                        style = AppTheme.type.section, color = c.text,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                    Text(bytesLabel(group.bytes), style = AppTheme.type.label, color = c.muted)
                }
            }
            items(group.entries, key = { "${group.folder}:${it.item.id.value}" }) { entry ->
                val selected = selection.mark(entry.item.id)
                val menu = rememberMenuState()
                Row(
                    Modifier.fillMaxWidth()
                        .selectableClicks(entry.item, onClick = { selection.toggle(entry.item) }, onMenu = menu::show)
                        .selectedTint(selected)
                        .padding(start = Space.screen, end = Space.xs, top = Space.s, bottom = Space.s),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(entry.item.title, style = AppTheme.type.title, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${kindOf(entry.item)} · ${plural(entry.files, "file")}",
                            style = AppTheme.type.caption, color = c.muted,
                        )
                    }
                    Text(bytesLabel(entry.bytes), style = AppTheme.type.label, color = c.muted, modifier = Modifier.padding(horizontal = Space.s))
                    if (selected != null) {
                        // Same 48dp slot as the ⋮ button, so rows keep their height.
                        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { SelectMark(selected) }
                    } else {
                        ItemMenuButton(entry.item, services, navigator)
                    }
                    ItemMenu(entry.item, menu, services, navigator)
                }
            }
        }
        item { Spacer(Modifier.padding(bottom = Space.xl)) }
    }
}

private fun kindOf(item: CatalogItem): String = when (item) {
    is Album -> "Album"
    is Show -> "Show"
    is Book -> "Audiobook"
    is Movie -> "Movie"
    is Episode -> "Episode"
    is Track -> "Song"
    is BookPart -> "Audiobook part"
    else -> "Item"
}
