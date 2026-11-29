package ca.taibo.mediaplayer.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.app.AppController
import ca.taibo.mediaplayer.app.ArtworkRef
import ca.taibo.mediaplayer.app.Page
import ca.taibo.mediaplayer.model.SearchField
import ca.taibo.mediaplayer.search.MergedSong
import ca.taibo.mediaplayer.search.TopResult

private fun List<ca.taibo.mediaplayer.model.Song>.merged() = map { MergedSong(listOf(it)) }

@Composable
fun HomeScreen(controller: AppController, onSettings: () -> Unit) {
    val recent by remember { controller.library.recentlyPlayed(20) }.collectAsState(emptyList())
    val songs by controller.library.songs.collectAsState(emptyList())
    val playlists by controller.library.playlists.collectAsState(emptyList())
    val scanning by controller.scanning.collectAsState()

    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Header("Good listening") {
                IconButton(onClick = onSettings) { Icon(Icons.Filled.Settings, "Settings") }
            }
        }
        if (scanning) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) }
        if (recent.isNotEmpty()) {
            item { SectionTitle("Recently played") }
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    itemsIndexed(recent) { i, song ->
                        Column(Modifier.width(140.dp).clickable { controller.play(recent.merged(), i) }) {
                            Artwork(140.dp, art = ArtworkRef.of(song))
                            Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(top = 8.dp))
                            Text(song.artist.orEmpty(), maxLines = 1, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        item { SectionTitle("Your library") }
        item {
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ShortcutCard("All songs", "${songs.size} songs", Modifier.weight(1f)) { controller.play(songs.merged(), 0) }
                ShortcutCard("Shuffle all", "Random order", Modifier.weight(1f)) {
                    controller.play(songs.shuffled().merged(), 0)
                }
            }
        }
        if (playlists.isNotEmpty()) {
            item { SectionTitle("Playlists") }
            items(playlists, key = { "p${it.id}" }) { p ->
                ListItem(
                    modifier = Modifier.clickable { controller.openPlaylist(p.id, p.name) },
                    leadingContent = { Artwork(48.dp, Icons.AutoMirrored.Filled.QueueMusic) },
                    headlineContent = { Text(p.name) },
                    supportingContent = { Text("${p.songs} songs") },
                    colors = listColors(),
                )
            }
        }
        if (recent.isEmpty() && songs.isEmpty() && !scanning) {
            item { Empty("Add a music folder in Library, or install a source in Sources.") }
        }
    }
}

@Composable
private fun ShortcutCard(title: String, subtitle: String, modifier: Modifier, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = modifier, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.padding(16.dp)) {
            Text(title, fontWeight = FontWeight.Bold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun SearchScreen(controller: AppController) {
    val state by controller.search.collectAsState()
    LazyColumn(Modifier.fillMaxSize()) {
        item { Header("Search") }
        item {
            OutlinedTextField(
                value = state.text,
                onValueChange = { controller.search(it) },
                placeholder = { Text("What do you want to listen to?") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
        }
        item {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SearchField.entries.forEach { f ->
                    FilterChip(selected = state.field == f, onClick = { controller.search(state.text, f) }, label = { Text(f.name) })
                }
            }
        }
        if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) }
        val outcome = state.outcome ?: return@LazyColumn
        outcome.failures.forEach { (plugin, error) ->
            item {
                Text("$plugin: $error", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
            }
        }
        if (outcome.songs.isEmpty() && outcome.artists.isEmpty() && outcome.albums.isEmpty()) {
            item { Empty("Nothing matched \"${state.text}\"") }
            return@LazyColumn
        }
        outcome.top?.let { top ->
            item { SectionTitle("Top result") }
            item {
                when (top) {
                    is TopResult.SongResult -> SongRow(top.song, controller) { controller.play(listOf(top.song), 0) }
                    is TopResult.ArtistResult -> ArtistRow(top.artist.name, ArtworkRef.of(top.artist)) {
                        controller.openArtist(top.artist.pluginId, top.artist.id, top.artist.name)
                    }
                }
            }
        }
        if (outcome.songs.isNotEmpty()) {
            item { SectionTitle("Songs") }
            itemsIndexed(outcome.songs.take(20), key = { _, s -> "s" + s.key }) { i, song ->
                SongRow(song, controller) { controller.play(outcome.songs, i) }
            }
        }
        if (outcome.artists.isNotEmpty()) {
            item { SectionTitle("Artists") }
            items(outcome.artists.take(10), key = { "a" + it.pluginId + it.id }) { a ->
                ArtistRow(a.name, ArtworkRef.of(a)) { controller.openArtist(a.pluginId, a.id, a.name) }
            }
        }
        if (outcome.albums.isNotEmpty()) {
            item { SectionTitle("Albums") }
            items(outcome.albums.take(10), key = { "l" + it.pluginId + it.id }) { a ->
                AlbumRow(a.title, a.artist, ArtworkRef.of(a)) { controller.openAlbum(a.pluginId, a.id, a.title) }
            }
        }
    }
}

@Composable
fun ArtistScreen(page: Page.ArtistPg, controller: AppController) {
    val content = page.page
    LazyColumn(Modifier.fillMaxSize()) {
        item { Header(page.name, onBack = controller::back) }
        if (content == null) {
            item { Loading() }
            return@LazyColumn
        }
        val songs = content.topSongs.merged()
        if (songs.isNotEmpty()) {
            item { SectionTitle("Popular") }
            itemsIndexed(songs, key = { _, s -> s.key }) { i, s -> SongRow(s, controller) { controller.play(songs, i) } }
        }
        if (content.albums.isNotEmpty()) {
            item { SectionTitle("Albums") }
            items(content.albums, key = { it.id }) { a -> AlbumRow(a.title, a.year?.toString(), ArtworkRef.of(a)) { controller.openAlbum(a.pluginId, a.id, a.title) } }
        }
    }
}

@Composable
fun AlbumScreen(page: Page.AlbumPg, controller: AppController) {
    val content = page.page
    LazyColumn(Modifier.fillMaxSize()) {
        item { Header(page.title, onBack = controller::back) }
        if (content == null) {
            item { Loading() }
            return@LazyColumn
        }
        item {
            Text(listOfNotNull(content.album.artist, content.album.year?.toString(), "${content.songs.size} songs").joinToString(" · "),
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
        }
        val songs = content.songs.merged()
        itemsIndexed(songs, key = { _, s -> s.key }) { i, s -> SongRow(s, controller) { controller.play(songs, i) } }
    }
}

private enum class LibraryTab { Songs, Playlists, Folders }

@Composable
fun LibraryScreen(controller: AppController, platform: PlatformUi) {
    var tab by rememberSaveable { mutableStateOf(LibraryTab.Songs) }
    val songs by controller.library.songs.collectAsState(emptyList())
    val playlists by controller.library.playlists.collectAsState(emptyList())
    val folders by controller.library.folders.collectAsState(emptyList())
    val scanning by controller.scanning.collectAsState()
    var newPlaylist by remember { mutableStateOf(false) }
    var typingFolder by remember { mutableStateOf(false) }

    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Header("Your library") {
                IconButton(onClick = controller::rescan, enabled = !scanning) { Icon(Icons.Filled.Refresh, "Rescan") }
            }
        }
        item {
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LibraryTab.entries.forEach { FilterChip(tab == it, { tab = it }, label = { Text(it.name) }) }
            }
        }
        if (scanning) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp)) }
        when (tab) {
            LibraryTab.Songs -> {
                if (songs.isEmpty()) item { Empty("No music yet. Add a folder under Folders.") }
                val merged = songs.merged()
                itemsIndexed(merged, key = { _, s -> s.key }) { i, s -> SongRow(s, controller) { controller.play(merged, i) } }
            }
            LibraryTab.Playlists -> {
                item {
                    ListItem(
                        modifier = Modifier.clickable { newPlaylist = true },
                        leadingContent = { Icon(Icons.Filled.Add, null) },
                        headlineContent = { Text("New playlist") },
                        colors = listColors(),
                    )
                }
                items(playlists, key = { it.id }) { p ->
                    ListItem(
                        modifier = Modifier.clickable { controller.openPlaylist(p.id, p.name) },
                        leadingContent = { Artwork(48.dp, Icons.AutoMirrored.Filled.QueueMusic) },
                        headlineContent = { Text(p.name) },
                        supportingContent = { Text("${p.songs} songs") },
                        colors = listColors(),
                    )
                }
            }
            LibraryTab.Folders -> {
                item {
                    ListItem(
                        modifier = Modifier.clickable {
                            val pick = platform.pickFolder
                            if (pick != null) pick { controller.addFolder(it) } else typingFolder = true
                        },
                        leadingContent = { Icon(Icons.Filled.Add, null) },
                        headlineContent = { Text("Add a music folder") },
                        colors = listColors(),
                    )
                }
                items(folders, key = { it }) { f ->
                    ListItem(
                        leadingContent = { Icon(Icons.Filled.Folder, null) },
                        headlineContent = { Text(platform.folderLabel(f), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        trailingContent = { IconButton(onClick = { controller.removeFolder(f) }) { Icon(Icons.Filled.Delete, "Remove") } },
                        colors = listColors(),
                    )
                }
            }
        }
    }
    if (newPlaylist) TextPrompt("New playlist", "Name", "Create", { controller.createPlaylist(it) }) { newPlaylist = false }
    if (typingFolder) TextPrompt("Add a music folder", "Folder path", "Add", { controller.addFolder(it) }) { typingFolder = false }
}

@Composable
fun PlaylistScreen(page: Page.PlaylistPg, controller: AppController) {
    val songs by remember(page.id) { controller.library.playlistSongs(page.id) }.collectAsState(emptyList())
    var renaming by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val merged = songs.merged()
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Header(page.name, onBack = controller::back) {
                TextButton(onClick = { renaming = true }) { Text("Rename") }
                IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Filled.Delete, "Delete playlist") }
            }
        }
        if (songs.isEmpty()) item { Empty("Add songs from their menu.") }
        itemsIndexed(merged, key = { i, s -> "$i${s.key}" }) { i, s ->
            SongRow(s, controller, extraMenu = { close ->
                if (i > 0) DropdownMenuItem(text = { Text("Move up") }, onClick = { close(); controller.movePlaylistItem(page.id, i, i - 1) })
                if (i < merged.lastIndex) DropdownMenuItem(text = { Text("Move down") }, onClick = { close(); controller.movePlaylistItem(page.id, i, i + 1) })
                DropdownMenuItem(text = { Text("Remove from playlist") }, onClick = { close(); controller.removeFromPlaylist(page.id, i) })
            }) { controller.play(merged, i) }
        }
    }
    if (renaming) TextPrompt("Rename playlist", "Name", "Save", { controller.renamePlaylist(page.id, it) }, page.name) { renaming = false }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete '${page.name}'?") },
            text = { Text("The songs stay in your library.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; controller.deletePlaylist(page.id) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

@Composable
fun TextPrompt(title: String, label: String, action: String, onSubmit: (String) -> Unit, initial: String = "", onDismiss: () -> Unit) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value, { value = it }, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
        confirmButton = { TextButton(enabled = value.isNotBlank(), onClick = { onSubmit(value.trim()); onDismiss() }) { Text(action) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
