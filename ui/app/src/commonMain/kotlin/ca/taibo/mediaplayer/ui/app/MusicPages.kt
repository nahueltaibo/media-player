package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.db.OfflineKey
import ca.taibo.mediaplayer.db.PlaylistSummary
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.streaming.CatalogIds
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.CardStyle
import ca.taibo.mediaplayer.ui.design.MediaCard
import ca.taibo.mediaplayer.ui.design.Shelf
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.WindowClass
import ca.taibo.mediaplayer.ui.design.textEntry

/** The big title at the top of a tab's first page, with Settings beside it. */
@Composable
fun ScreenHeader(title: String, onSettings: () -> Unit, onSearch: (() -> Unit)? = null, actions: @Composable () -> Unit = {}) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(start = Space.screen, end = Space.s, top = Space.l),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = AppTheme.type.display, color = c.text, modifier = Modifier.weight(1f))
        if (onSearch != null) {
            IconButton(onClick = onSearch) { Icon(Icons.Filled.Search, contentDescription = "Search", tint = c.text) }
        }
        actions()
        // The desktop sidebar has Settings at its foot.
        if (AppTheme.window != WindowClass.Expanded) {
            IconButton(onClick = onSettings) { Icon(Icons.Outlined.Settings, contentDescription = "Settings", tint = c.text) }
        }
    }
}

/** A page's top bar: back, then the title. */
@Composable
internal fun PageBar(title: String, navigator: Navigator, action: @Composable () -> Unit = {}) {
    val c = AppTheme.colors
    Row(Modifier.fillMaxWidth().padding(top = Space.s, end = Space.s), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = navigator::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = c.text) }
        Text(title, style = AppTheme.type.section, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        action()
    }
}

@Composable
fun MusicPage(route: Route, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    when (route) {
        is Route.Album -> AlbumPage(route, services, navigator, padding)
        is Route.Artist -> ArtistPage(route, services, navigator, padding)
        is Route.Genre -> {
            val tracks by remember(route) { services.library.tracksIn(route.name) }.collectAsState(emptyList())
            SongsPage(route.name, tracks, services, navigator, padding)
        }
        is Route.Playlist -> PlaylistPage(route, services, navigator, padding)
        Route.Liked -> {
            val tracks by remember { services.library.likedTracks() }.collectAsState(emptyList())
            val playable by remember { services.library.likedTracks(playableOnly = true) }.collectAsState(null)
            SongsPage("Liked songs", tracks, services, navigator, padding, empty = "Songs you like show up here.", playable = playable)
        }
        Route.Songs -> {
            val tracks by remember { services.library.tracks() }.collectAsState(emptyList())
            SongsPage("Songs", tracks, services, navigator, padding)
        }
        Route.Albums -> AlbumsPage(services, navigator, padding)
        Route.Artists -> ArtistsPage(services, navigator, padding)
        Route.Genres -> GenresPage(services, navigator, padding)
        Route.Playlists -> PlaylistsPage(services, navigator, padding)
        Route.CatalogSearch, is Route.CatalogArtist, is Route.CatalogAlbum -> CatalogPage(route, services, navigator, padding)
        Route.Diagnostics -> DiagnosticsPage(services, navigator, padding)
        Route.Storage -> StoragePage(services, navigator, padding)
        is Route.Movie, is Route.Show, is Route.CatalogMovie, is Route.CatalogShow -> WatchPage(route, services, navigator, padding)
        is Route.Book -> BookPage(route, services, navigator, padding)
        is Route.CatalogBook -> CatalogBookPage(route, services, navigator, padding)
    }
}

@Composable
private fun SongsPage(
    title: String,
    tracks: List<Track>,
    services: AppServices,
    navigator: Navigator,
    padding: PaddingValues,
    empty: String? = null,
    /** The tracks that can play now; the rest show greyed. Null when all of [tracks] can. */
    playable: List<Track>? = null,
    status: @Composable () -> Unit = {},
    action: @Composable () -> Unit = {},
) {
    val context = playable ?: tracks
    val canPlay = remember(context) { context.map { it.id }.toSet() }
    SelectableItems(tracks)
    LazyColumn(contentPadding = padding) {
        item { PageBar(title, navigator, action) }
        item { status() }
        if (tracks.isEmpty() && empty != null) {
            item { Text(empty, style = AppTheme.type.body, color = AppTheme.colors.muted, modifier = Modifier.padding(Space.screen)) }
        } else {
            item { PlayButtons(context, services, Modifier.padding(vertical = Space.s)) }
            items(tracks, key = { it.id.value }) { TrackRow(it, context, services, navigator, enabled = it.id in canPlay) }
        }
    }
}

/** An album's card: a tap opens it, a right-click opens its menu, a long press selects it. */
@Composable
internal fun AlbumCard(album: Album, subtitle: String?, services: AppServices, navigator: Navigator, modifier: Modifier = Modifier) {
    val menu = rememberMenuState()
    val selection = LocalSelection.current
    Box {
        MediaCard(
            album.title, subtitle, CardStyle.Square,
            onClick = { navigator.open(Route.Album(album.id)) },
            modifier = modifier,
            artwork = artworkOrNull(album.artworkUrl),
            onMenu = menu::show,
            onSelect = { selection.pick(album, it) },
            selected = selection.mark(album.id),
        )
        ItemMenu(album, menu, services, navigator)
    }
}

@Composable
private fun AlbumPage(route: Route.Album, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val album = remember(route) { services.library.item(route.id) as? Album }
    val tracks by remember(route) { services.library.tracksOf(route.id) }.collectAsState(emptyList())
    val c = AppTheme.colors
    // Local albums are on the device already; catalog ones can be kept offline.
    val key = OfflineKey.album(route.id).takeIf { CatalogIds.isCatalog(route.id) }
    SelectableItems(tracks)
    LazyColumn(contentPadding = padding) {
        item {
            PageBar("", navigator) {
                key?.let { KeepOfflineButton(it, services) }
                if (album != null) ItemMenuButton(album, services, navigator, onDeleted = navigator::back)
            }
        }
        item {
            CoverHeader(album?.artworkUrl) {
                Text(album?.title ?: "", style = pageTitle, color = c.text, modifier = Modifier.padding(top = Space.l))
                val artist = album?.artistId
                Text(
                    album?.label() ?: "",
                    style = AppTheme.type.label,
                    color = c.muted,
                    modifier = Modifier.clickable(enabled = artist != null) {
                        if (artist != null) navigator.open(Route.Artist(artist, album.artistName ?: ""))
                    }.padding(vertical = Space.xs),
                )
            }
        }
        if (key != null) {
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) { OfflineStatus(key, tracks, services) }
            }
        }
        item { PlayButtons(tracks, services, Modifier.padding(vertical = Space.m)) }
        itemsIndexed(tracks, key = { _, t -> t.id.value }) { i, track ->
            TrackRow(track, tracks, services, navigator, number = track.trackNumber ?: (i + 1))
        }
    }
}

@Composable
private fun ArtistPage(route: Route.Artist, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val albums by remember(route) { services.library.albumsBy(route.id) }.collectAsState(emptyList())
    val tracks by remember(route) { services.library.tracksBy(route.id) }.collectAsState(emptyList())
    SelectableItems(tracks)
    LazyColumn(contentPadding = padding) {
        item {
            PageBar(route.name, navigator) {
                ItemMenuButton(Artist(route.id, route.name), services, navigator, onDeleted = navigator::back)
            }
        }
        item { PlayButtons(tracks, services, Modifier.padding(vertical = Space.s)) }
        if (albums.isNotEmpty()) {
            item {
                Shelf("Albums") {
                    items(albums, key = { it.id.value }) { album ->
                        AlbumCard(album, album.year?.toString(), services, navigator)
                    }
                }
            }
        }
        sectionTitle("Songs")
        items(tracks, key = { it.id.value }) { TrackRow(it, tracks, services, navigator) }
    }
}

private fun LazyListScope.sectionTitle(title: String) = item {
    Text(
        title,
        style = AppTheme.type.section,
        color = AppTheme.colors.text,
        modifier = Modifier.padding(horizontal = Space.screen, vertical = Space.m),
    )
}

@Composable
private fun AlbumsPage(services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val albums by remember { services.library.albums() }.collectAsState(emptyList())
    SelectableItems(albums)
    LazyVerticalGrid(
        GridCells.Adaptive(150.dp),
        contentPadding = PaddingValues(
            start = Space.screen, end = Space.screen,
            top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + Space.l,
        ),
        horizontalArrangement = Arrangement.spacedBy(Space.m),
        verticalArrangement = Arrangement.spacedBy(Space.l),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) { PageBar("Albums", navigator) }
        items(albums, key = { it.id.value }) { album ->
            AlbumCard(album, album.artistName, services, navigator, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun ListRow(title: String, subtitle: String?, onClick: () -> Unit, leading: @Composable () -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = Space.screen, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        Column(Modifier.weight(1f).padding(start = Space.m)) {
            Text(title, style = AppTheme.type.title, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, style = AppTheme.type.caption, color = c.muted)
        }
    }
}

@Composable
private fun ArtistsPage(services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val artists by remember { services.library.artists() }.collectAsState(emptyList())
    LazyColumn(contentPadding = padding) {
        item { PageBar("Artists", navigator) }
        items(artists, key = { it.id.value }) { artist ->
            ListRow(artist.title, null, { navigator.open(Route.Artist(artist.id, artist.title)) }) {
                Artwork(artist.artworkUrl, Modifier.size(52.dp), CircleShape)
            }
        }
    }
}

@Composable
private fun GenresPage(services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val genres by remember { services.library.genres() }.collectAsState(emptyList())
    LazyColumn(contentPadding = padding) {
        item { PageBar("Genres", navigator) }
        items(genres, key = { it.name.lowercase() }) { genre ->
            ListRow(genre.name, "${genre.tracks} songs", { navigator.open(Route.Genre(genre.name)) }) {}
        }
    }
}

@Composable
private fun PlaylistsPage(services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val playlists by remember { services.library.playlists() }.collectAsState(emptyList())
    var creating by remember { mutableStateOf(false) }
    val c = AppTheme.colors
    LazyColumn(contentPadding = padding) {
        item {
            PageBar("Playlists", navigator) {
                IconButton(onClick = { creating = true }) { Icon(Icons.Filled.Add, contentDescription = "New playlist", tint = c.text) }
            }
        }
        item {
            ListRow("Liked songs", null, { navigator.open(Route.Liked) }) {
                Icon(Icons.Filled.Favorite, contentDescription = null, tint = c.accentInk, modifier = Modifier.size(52.dp).padding(Space.m))
            }
        }
        items(playlists, key = { it.id }) { playlist ->
            ListRow(playlist.name, playlistDetail(playlist), { navigator.open(Route.Playlist(playlist.id, playlist.name)) }) {
                Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = null, tint = c.muted, modifier = Modifier.size(52.dp).padding(Space.m))
            }
        }
        item { Spacer(Modifier.height(Space.xl)) }
    }
    if (creating) NewPlaylistDialog(services, onDone = { creating = false })
}

@Composable
private fun NewPlaylistDialog(services: AppServices, onDone: () -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("New playlist") },
        text = { OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.textEntry()) },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = {
                services.actions.createPlaylist(name)
                onDone()
            }) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}

@Composable
private fun PlaylistPage(route: Route.Playlist, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val tracks by remember(route) { services.library.playlistTracks(route.id) }.collectAsState(emptyList())
    val playable by remember(route) { services.library.playlistTracks(route.id, playableOnly = true) }.collectAsState(null)
    val key = OfflineKey.playlist(route.id)
    SongsPage(
        route.name, tracks, services, navigator, padding, empty = "Add songs from their ⋮ menu.", playable = playable,
        status = { OfflineStatus(key, tracks, services, Modifier.padding(horizontal = Space.screen)) },
    ) {
        if (tracks.isNotEmpty()) KeepOfflineButton(key, services)
        IconButton(onClick = {
            services.actions.deletePlaylist(route.id)
            navigator.back()
        }) { Icon(Icons.Filled.Delete, contentDescription = "Delete playlist", tint = AppTheme.colors.muted) }
    }
}

/** "12 songs", or "12 songs · 3 can't play now" when some are greyed out inside. */
internal fun playlistDetail(playlist: PlaylistSummary): String {
    val songs = if (playlist.items == 1L) "1 song" else "${playlist.items} songs"
    val missing = playlist.items - playlist.playable
    return if (missing > 0) "$songs · $missing can't play now" else songs
}
