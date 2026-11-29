package ca.taibo.mediaplayer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.app.AppController
import ca.taibo.mediaplayer.app.ArtworkRef
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.search.MergedSong

/** A square cover, or a round photo for artists. [art] says what to load; the icon shows until it arrives. */
@Composable
fun Artwork(size: Dp, icon: ImageVector = Icons.Filled.MusicNote, round: Boolean = false, art: ArtworkRef? = null) {
    Box(
        Modifier.size(size).clip(if (round) CircleShape else RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        ArtworkContent(art, icon, iconSize = size / 2, imageSize = size)
    }
}

@Composable
fun Header(text: String, onBack: (() -> Unit)? = null, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        Text(
            text,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = if (onBack == null) 8.dp else 0.dp),
        )
        actions()
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp),
    )
}

@Composable
fun Empty(text: String) {
    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun listColors() = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background)

/** A song row with a menu for playlists, downloads and its artist and album pages. */
@Composable
fun SongRow(
    song: MergedSong,
    controller: AppController,
    extraMenu: @Composable (close: () -> Unit) -> Unit = {},
    onPlay: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    val s = song.primary
    ListItem(
        modifier = Modifier.clickable(onClick = onPlay),
        leadingContent = { Artwork(48.dp, art = ArtworkRef.of(s)) },
        headlineContent = { Text(s.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Text(
                listOfNotNull(s.artist, s.album, sourceLabel(song)).joinToString(" · "),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Add to playlist") }, onClick = { menu = false; picking = true })
                    if (song.variants.none { it.pluginId == controller.graph.localFiles.manifest.id }) {
                        DropdownMenuItem(text = { Text("Download") }, onClick = { menu = false; controller.download(song) })
                    }
                    s.artistId?.let { id ->
                        DropdownMenuItem(text = { Text("Go to artist") }, onClick = {
                            menu = false
                            controller.openArtist(s.pluginId, id, s.artist ?: id)
                        })
                    }
                    s.albumId?.let { id ->
                        DropdownMenuItem(text = { Text("Go to album") }, onClick = {
                            menu = false
                            controller.openAlbum(s.pluginId, id, s.album ?: id)
                        })
                    }
                    extraMenu { menu = false }
                }
            }
        },
        colors = listColors(),
    )
    if (picking) PlaylistPicker(controller, s) { picking = false }
}

private fun sourceLabel(song: MergedSong): String? =
    if (song.variants.size > 1) "${song.variants.size} sources" else null

@Composable
fun PlaylistPicker(controller: AppController, song: Song, onDismiss: () -> Unit) {
    val playlists by controller.library.playlists.collectAsState(emptyList())
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to playlist") },
        text = {
            Column {
                LazyColumn(Modifier.fillMaxWidth()) {
                    items(playlists, key = { it.id }) { p ->
                        ListItem(
                            modifier = Modifier.clickable { controller.addToPlaylist(p.id, song); onDismiss() },
                            headlineContent = { Text(p.name) },
                            supportingContent = { Text("${p.songs} songs") },
                        )
                    }
                }
                OutlinedTextField(name, { name = it }, placeholder = { Text("New playlist name") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = { controller.createPlaylist(name, listOf(song)); onDismiss() }) {
                Text("Create")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ArtistRow(name: String, art: ArtworkRef = ArtworkRef.artist(name), onClick: () -> Unit) = ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    leadingContent = { Artwork(48.dp, Icons.Filled.Person, round = true, art = art) },
    headlineContent = { Text(name) },
    supportingContent = { Text("Artist") },
    colors = listColors(),
)

@Composable
fun AlbumRow(title: String, artist: String?, art: ArtworkRef = ArtworkRef.album(title, artist), onClick: () -> Unit) = ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    leadingContent = { Artwork(48.dp, Icons.Filled.Album, art = art) },
    headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    supportingContent = { Text(listOfNotNull("Album", artist).joinToString(" · ")) },
    colors = listColors(),
)

@Composable
fun Loading() = Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    androidx.compose.material3.CircularProgressIndicator()
}
