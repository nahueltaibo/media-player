package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.focusRing
import ca.taibo.mediaplayer.ui.design.SelectMark
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.textEntry

/** Play and Shuffle, side by side, at the top of every list of songs. */
@Composable
fun PlayButtons(tracks: List<Track>, services: AppServices, modifier: Modifier = Modifier) {
    Row(modifier.padding(horizontal = Space.screen), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
        Button(modifier = Modifier.focusRing(), onClick = { services.player.playAll(tracks) }, enabled = tracks.isNotEmpty()) {
            Icon(Icons.Filled.PlayArrow, contentDescription = null)
            Text("Play", modifier = Modifier.padding(start = Space.xs))
        }
        OutlinedButton(modifier = Modifier.focusRing(), onClick = { services.player.playAll(tracks, shuffle = true) }, enabled = tracks.isNotEmpty()) {
            Icon(Icons.Filled.Shuffle, contentDescription = null)
            Text("Shuffle", modifier = Modifier.padding(start = Space.xs))
        }
    }
}

/**
 * One song. Tapping plays [context] from this song, so the album or list keeps playing after
 * it, as in Spotify. [number] shows a track number instead of the cover.
 */
@Composable
fun TrackRow(
    track: Track,
    context: List<Track>,
    services: AppServices,
    navigator: Navigator,
    number: Int? = null,
    /** Where the track plays from, such as "Ready to stream", under its artist. */
    badge: String? = null,
    enabled: Boolean = true,
) {
    val c = AppTheme.colors
    val playing by services.player.state.collectAsState()
    val isCurrent = playing.current?.item?.id == track.id
    val menu = rememberMenuState()
    // A right-click opens the menu at the pointer; ⋮ opens it under the button.
    val pointerMenu = rememberMenuState()
    val selected = LocalSelection.current.mark(track.id)
    Box { Row(
        Modifier.fillMaxWidth()
            .selectableClicks(
                track,
                onClick = { if (enabled) services.player.playAll(context, start = context.indexOf(track).coerceAtLeast(0)) },
                onMenu = { at -> if (at == null) menu.show(null) else pointerMenu.show(at) },
            )
            .selectedTint(selected)
            .padding(start = Space.screen, end = Space.xs, top = Space.s, bottom = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (number != null) {
            Text(
                number.toString(),
                style = AppTheme.type.label,
                color = if (isCurrent) c.accentInk else c.muted,
                modifier = Modifier.width(28.dp),
            )
        } else {
            Artwork(track.artworkUrl, Modifier.size(48.dp), RoundedCornerShape(4.dp))
        }
        Column(Modifier.weight(1f).padding(horizontal = Space.m)) {
            Text(
                track.title,
                style = AppTheme.type.title,
                color = if (isCurrent) c.accentInk else if (enabled) c.text else c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                listOfNotNull(track.artistName, track.albumTitle.takeIf { number == null }, badge).joinToString(" · "),
                style = AppTheme.type.caption,
                color = c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected != null) {
            // Same 48dp slot as the ⋮ button, so rows keep their height.
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { SelectMark(selected) }
        } else {
            Box {
                IconButton(onClick = { menu.show(null) }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = "More for ${track.title}", tint = AppTheme.colors.muted)
                }
                TrackMenu(track, services, navigator, menu)
            }
        }
    }
    TrackMenu(track, services, navigator, pointerMenu) }
}

/** A song's menu, anchored to its parent Box and opened through [menu]. */
@Composable
internal fun TrackMenu(track: Track, services: AppServices, navigator: Navigator, menu: MenuState) {
    var choosingPlaylist by remember { mutableStateOf(false) }
    val liked by remember(track.id) { services.library.isLiked(track.id) }.collectAsState(false)
    DropdownMenu(expanded = menu.open, onDismissRequest = { menu.open = false }, offset = menu.offset) {
        MenuItem("Play next", Icons.Filled.SkipNext) { menu.open = false; services.player.playNext(listOf(track)) }
        MenuItem("Add to queue", Icons.AutoMirrored.Filled.QueueMusic) { menu.open = false; services.player.addToQueue(listOf(track)) }
        MenuItem("Add to playlist", Icons.AutoMirrored.Filled.PlaylistAdd) { menu.open = false; choosingPlaylist = true }
        MenuItem(if (liked) "Remove from Liked" else "Like", if (liked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder) {
            menu.open = false
            services.actions.setLiked(track.id, !liked)
        }
        val album = track.albumId
        if (album != null) MenuItem("Go to album", Icons.Filled.Album) { menu.open = false; navigator.open(Route.Album(album)) }
        val artist = track.artistId
        val name = track.artistName
        if (artist != null && name != null) {
            MenuItem("Go to artist", Icons.Filled.Person) { menu.open = false; navigator.open(Route.Artist(artist, name)) }
        }
        DeleteEntries(track, menu.open, services, close = { menu.open = false })
    }
    if (choosingPlaylist) AddToPlaylistDialog(listOf(track), services, onDone = { choosingPlaylist = false })
}

@Composable
private fun MenuItem(label: String, icon: ImageVector, onClick: () -> Unit) = DropdownMenuItem(
    text = { Text(label) },
    leadingIcon = { Icon(icon, contentDescription = null) },
    onClick = onClick,
)

@Composable
fun AddToPlaylistDialog(tracks: List<Track>, services: AppServices, onDone: () -> Unit) {
    val playlists by remember { services.library.playlists() }.collectAsState(emptyList())
    var name by remember { mutableStateOf("") }
    val ids = tracks.map { it.id }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Add to playlist") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                LazyColumn(Modifier.fillMaxWidth()) {
                    items(playlists, key = { it.id }) { playlist ->
                        Text(
                            playlist.name,
                            style = AppTheme.type.body,
                            color = AppTheme.colors.text,
                            modifier = Modifier.fillMaxWidth().clickable {
                                services.actions.addToPlaylist(playlist.id, ids)
                                onDone()
                            }.padding(vertical = Space.m),
                        )
                    }
                }
                OutlinedTextField(name, { name = it }, label = { Text("New playlist") }, singleLine = true, modifier = Modifier.textEntry())
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank(),
                onClick = {
                    services.actions.createPlaylist(name, ids)
                    onDone()
                },
            ) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}
