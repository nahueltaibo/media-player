package ca.taibo.mediaplayer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ca.taibo.mediaplayer.app.AppController
import ca.taibo.mediaplayer.app.ArtworkRef
import ca.taibo.mediaplayer.library.key
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.search.MergedSong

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

/** A screen title. Top-level screens get the display style; pages with [onBack] a smaller one. */
@Composable
fun Header(text: String, onBack: (() -> Unit)? = null, actions: @Composable () -> Unit = {}) {
    if (onBack == null) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 20.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, style = AppTheme.type.display, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) { actions() }
        }
    } else {
        Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", onBack)
            Text(
                text,
                style = AppTheme.type.display.copy(fontSize = 22.sp, letterSpacing = 0.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 4.dp),
            )
            actions()
        }
    }
}

@Composable
fun SectionTitle(text: String, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = AppTheme.type.section, modifier = Modifier.weight(1f))
        trailing()
    }
}

@Composable
fun Empty(text: String) {
    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, style = AppTheme.type.small, color = AppTheme.colors.muted)
    }
}

/** A tappable row: art on the left, a title and a muted line, and optional trailing content. */
@Composable
fun MediaRow(
    title: String,
    onClick: () -> Unit,
    art: @Composable () -> Unit,
    subtitle: @Composable () -> Unit = {},
    height: Dp = 64.dp,
    trailing: @Composable () -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().height(height).clickable(onClick = onClick).padding(start = 20.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        art()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = AppTheme.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
            subtitle()
        }
        trailing()
    }
}

@Composable
fun MutedLine(text: String) =
    Text(text, style = AppTheme.type.small, color = AppTheme.colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)

/** A song row with source badges and a menu for playlists, likes, downloads and its artist and album pages. */
@Composable
fun SongRow(
    song: MergedSong,
    controller: AppController,
    extraMenu: @Composable (close: () -> Unit) -> Unit = {},
    onPlay: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    val liked by controller.likedKeys.collectAsState()
    val s = song.primary
    MediaRow(
        title = s.title,
        onClick = onPlay,
        height = 60.dp,
        art = { Artwork(48.dp, art = ArtworkRef.of(s)) },
        subtitle = {
            BadgedLine(controller.badges(song), listOfNotNull(s.artist, s.album, s.durationMs?.let(::formatTime)).joinToString(" · "))
        },
    ) {
        Box {
            RoundIconButton(Icons.Rounded.MoreVert, "More for ${s.title}", { menu = true }, tint = AppTheme.colors.muted, iconSize = 20.dp)
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                val isLiked = s.key in liked
                DropdownMenuItem(text = { Text(if (isLiked) "Remove from liked songs" else "Add to liked songs") }, onClick = {
                    menu = false
                    controller.setLiked(s, !isLiked)
                })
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
    }
    if (picking) PlaylistPicker(controller, s) { picking = false }
}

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
fun ArtistRow(name: String, art: ArtworkRef = ArtworkRef.artist(name), subtitle: String = "Artist", onClick: () -> Unit) =
    MediaRow(name, onClick, art = { Artwork(56.dp, Icons.Filled.Person, round = true, art = art) }, subtitle = { MutedLine(subtitle) })

@Composable
fun AlbumRow(title: String, artist: String?, art: ArtworkRef = ArtworkRef.album(title, artist), onClick: () -> Unit) =
    MediaRow(title, onClick, art = { Artwork(56.dp, Icons.Filled.Album, art = art) }, subtitle = { MutedLine(listOfNotNull("Album", artist).joinToString(" · ")) })

@Composable
fun Loading() = Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    androidx.compose.material3.CircularProgressIndicator(color = AppTheme.colors.accent)
}
