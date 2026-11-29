package ca.taibo.mediaplayer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ca.taibo.mediaplayer.app.AppController
import ca.taibo.mediaplayer.app.ArtworkRef
import ca.taibo.mediaplayer.app.Page
import ca.taibo.mediaplayer.library.LOCAL_PLUGIN_ID
import ca.taibo.mediaplayer.library.PlayContext
import ca.taibo.mediaplayer.library.RecentItem
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.model.normalizeName
import ca.taibo.mediaplayer.search.MergedSong
import ca.taibo.mediaplayer.search.TopResult
import ca.taibo.mediaplayer.storage.StorageMode

private fun List<Song>.merged() = map { MergedSong(listOf(it)) }

private val SearchContext = PlayContext("Search")
private val MostPlayedContext = PlayContext("Most played")
private val RecentContext = PlayContext("Recently played")

private enum class HomeFilter(val label: String) { All("All"), Phone("On this phone"), Playlists("Playlists") }

/** Something on Home or in the Library that opens or plays when tapped. */
private class Entry(val key: String, val title: String, val subtitle: String, val art: @Composable (size: androidx.compose.ui.unit.Dp) -> Unit, val open: () -> Unit)

@Composable
private fun LikedArt(size: androidx.compose.ui.unit.Dp) = IconTile(Icons.Rounded.Favorite, AppTheme.colors.accent, AppTheme.colors.onAccent, size)

@Composable
private fun DownloadedArt(size: androidx.compose.ui.unit.Dp) =
    IconTile(Icons.Rounded.Download, androidx.compose.ui.graphics.Color(0xFF1F4A44), PhoneBadge, size)

@Composable
private fun FolderArt(size: androidx.compose.ui.unit.Dp) = IconTile(Icons.Rounded.Folder, AppTheme.colors.line, AppTheme.colors.text, size)

/** The art for something a play started from, by its key. */
@Composable
private fun ContextArt(context: PlayContext, size: androidx.compose.ui.unit.Dp) {
    val kind = context.key?.substringBefore(':')
    when (kind) {
        "liked" -> LikedArt(size)
        "downloaded" -> DownloadedArt(size)
        "folder" -> FolderArt(size)
        "artist" -> Artwork(size, Icons.Filled.Person, round = true, art = ArtworkRef.artist(context.title))
        "album" -> Artwork(size, Icons.Filled.Album, art = ArtworkRef.album(context.title, context.key.orEmpty().substringAfter('\u0000', "").ifEmpty { null }))
        else -> Artwork(size, Icons.AutoMirrored.Filled.QueueMusic)
    }
}

private fun greeting(hour: Int) = when (hour) {
    in 5..11 -> "Good morning"
    in 12..17 -> "Good afternoon"
    else -> "Good evening"
}

@Composable
fun HomeScreen(controller: AppController, platform: PlatformUi, onSettings: () -> Unit) {
    val recent by remember { controller.library.recentItems(30) }.collectAsState(emptyList())
    val top by remember { controller.library.mostPlayed(12) }.collectAsState(emptyList())
    val playlists by controller.library.playlists.collectAsState(emptyList())
    val liked by controller.likedKeys.collectAsState()
    val scanning by controller.scanning.collectAsState()
    var filter by rememberSaveable { mutableStateOf(HomeFilter.All) }

    fun isLocal(item: RecentItem) = when (item) {
        is RecentItem.Played -> item.song.pluginId == LOCAL_PLUGIN_ID
        is RecentItem.From -> item.context.key == PlayContext.Downloaded.key || item.context.key?.startsWith("folder:") == true ||
            item.lastSong?.pluginId == LOCAL_PLUGIN_ID
    }

    val tiles: List<Entry> = when (filter) {
        HomeFilter.Playlists -> buildList {
            if (liked.isNotEmpty()) add(Entry("liked", "Liked songs", "", { LikedArt(it) }) { controller.openContext(PlayContext.Liked) })
            playlists.forEach { p ->
                val ctx = PlayContext.playlist(p.id, p.name)
                add(Entry(ctx.key!!, p.name, "", { ContextArt(ctx, it) }) { controller.openContext(ctx) })
            }
        }
        else -> recent.filter { filter == HomeFilter.All || isLocal(it) }.take(6).map { item ->
            when (item) {
                is RecentItem.Played -> Entry("s" + item.song.pluginId + item.song.id, item.song.title, "", { Artwork(it, art = ArtworkRef.of(item.song)) }) {
                    controller.playSongs(listOf(item.song), 0, RecentContext)
                }
                is RecentItem.From -> Entry(item.context.key!!, item.context.title, "", { ContextArt(item.context, it) }) {
                    controller.openContext(item.context)
                }
            }
        }
    }
    val mostPlayed = top.map { it.song }.filter { filter != HomeFilter.Phone || it.pluginId == LOCAL_PLUGIN_ID }

    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Header(greeting(platform.hourOfDay())) {
                RoundIconButton(Icons.Rounded.Download, "Downloads", { controller.openContext(PlayContext.Downloaded) })
                RoundIconButton(Icons.Rounded.Settings, "Settings", onSettings)
            }
        }
        item {
            ChipRow(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                HomeFilter.entries.forEach { f -> Chip(f.label, filter == f, { filter = f }) }
            }
        }
        if (scanning) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp), color = AppTheme.colors.accent) }
        if (tiles.isNotEmpty()) {
            items(tiles.chunked(2), key = { row -> row.joinToString { it.key } }) { row ->
                Row(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { RecentTile(it, Modifier.weight(1f)) }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        if (filter != HomeFilter.Playlists && mostPlayed.isNotEmpty()) {
            item { SectionTitle("Most played") }
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    itemsIndexed(mostPlayed, key = { _, s -> s.pluginId + s.id }) { i, song ->
                        Column(Modifier.width(140.dp).clip(RoundedCornerShape(8.dp)).clickable { controller.playSongs(mostPlayed, i, MostPlayedContext) }) {
                            Box(Modifier.clip(RoundedCornerShape(8.dp))) { Artwork(140.dp, art = ArtworkRef.of(song)) }
                            Text(song.title, style = AppTheme.type.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
                            Text(
                                listOfNotNull(song.artist, sourceName(controller, song)).joinToString(" · "),
                                style = AppTheme.type.caption,
                                color = AppTheme.colors.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                }
            }
        }
        if (tiles.isEmpty() && mostPlayed.isEmpty() && !scanning) {
            item {
                Empty(
                    when (filter) {
                        HomeFilter.Playlists -> "No playlists yet. Make one from a song's menu."
                        HomeFilter.Phone -> "Nothing from this phone played yet."
                        HomeFilter.All -> "Add a music folder in Settings, or install a source in Sources."
                    },
                )
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

private fun sourceName(controller: AppController, song: Song): String? =
    if (song.pluginId == LOCAL_PLUGIN_ID) "Local" else controller.registry.entries.value.firstOrNull { it.manifest.id == song.pluginId }?.manifest?.name

@Composable
private fun RecentTile(entry: Entry, modifier: Modifier) {
    Row(
        modifier.height(56.dp).clip(RoundedCornerShape(8.dp)).background(AppTheme.colors.surface).clickable(role = Role.Button, onClick = entry.open)
            .padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(56.dp).clip(RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp))) { entry.art(56.dp) }
        Text(entry.title, style = AppTheme.type.small.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

private enum class ResultFilter { All, Songs, Albums, Artists }

@Composable
fun SearchScreen(controller: AppController) {
    val state by controller.search.collectAsState()
    var filter by rememberSaveable { mutableStateOf(ResultFilter.All) }
    val c = AppTheme.colors
    LazyColumn(Modifier.fillMaxSize()) {
        item { Header("Search") }
        item {
            Row(
                Modifier.padding(horizontal = 20.dp, vertical = 16.dp).fillMaxWidth().height(48.dp).clip(RoundedCornerShape(10.dp))
                    .background(c.field).border(1.dp, c.line, RoundedCornerShape(10.dp)).padding(start = 14.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Rounded.Search, null, Modifier.size(20.dp), c.onField)
                Box(Modifier.weight(1f)) {
                    if (state.text.isEmpty()) Text("Songs, artists, albums", style = AppTheme.type.body.copy(fontSize = 16.sp), color = c.fieldHint)
                    BasicTextField(
                        value = state.text,
                        onValueChange = { controller.search(it) },
                        singleLine = true,
                        textStyle = AppTheme.type.body.copy(fontSize = 16.sp, color = c.onField),
                        cursorBrush = SolidColor(c.onField),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (state.text.isNotEmpty()) RoundIconButton(Icons.Rounded.Close, "Clear search", { controller.search("") }, tint = c.onField, size = 40.dp, iconSize = 18.dp)
            }
        }
        item {
            ChipRow(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp)) {
                ResultFilter.entries.forEach { f -> Chip(f.name, filter == f, { filter = f }, small = true) }
            }
        }
        if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp), color = c.accent) }
        val outcome = state.outcome ?: return@LazyColumn
        outcome.failures.forEach { (plugin, error) ->
            item {
                Text("$plugin: $error", color = androidx.compose.material3.MaterialTheme.colorScheme.error, style = AppTheme.type.caption,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp))
            }
        }
        if (outcome.songs.isEmpty() && outcome.artists.isEmpty() && outcome.albums.isEmpty()) {
            item { Empty("Nothing matched \"${state.text}\"") }
            return@LazyColumn
        }
        val topArtist = (outcome.top as? TopResult.ArtistResult)?.artist ?: outcome.artists.firstOrNull()
        if (topArtist != null && filter in setOf(ResultFilter.All, ResultFilter.Artists)) {
            item {
                val theirs = outcome.songs.filter { s -> s.variants.any { normalizeName(it.artist.orEmpty()) == normalizeName(topArtist.name) } }
                val sources = theirs.flatMap { s -> s.variants.map { it.pluginId } }.distinct().size
                val line = if (theirs.isEmpty()) "Artist" else "Artist · ${theirs.size} ${if (theirs.size == 1) "song" else "songs"} across $sources ${if (sources == 1) "source" else "sources"}"
                MediaRow(topArtist.name, { controller.openArtist(topArtist.pluginId, topArtist.id, topArtist.name) }, height = 72.dp,
                    art = { Artwork(64.dp, Icons.Filled.Person, round = true, art = ArtworkRef.of(topArtist)) }, subtitle = { MutedLine(line) })
            }
        }
        if (outcome.songs.isNotEmpty() && filter in setOf(ResultFilter.All, ResultFilter.Songs)) {
            item { Text("Songs", style = AppTheme.type.heading, modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 6.dp)) }
            val shown = if (filter == ResultFilter.All) outcome.songs.take(20) else outcome.songs
            itemsIndexed(shown, key = { _, s -> "s" + s.key }) { i, song ->
                SongRow(song, controller) { controller.play(shown, i, SearchContext) }
            }
        }
        if (outcome.albums.isNotEmpty() && filter in setOf(ResultFilter.All, ResultFilter.Albums)) {
            item { Text("Albums", style = AppTheme.type.heading, modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 6.dp)) }
            items(if (filter == ResultFilter.All) outcome.albums.take(10) else outcome.albums, key = { "l" + it.pluginId + it.id }) { a ->
                AlbumRow(a.title, a.artist, ArtworkRef.of(a)) { controller.openAlbum(a.pluginId, a.id, a.title) }
            }
        }
        val otherArtists = outcome.artists.filter { it != topArtist }
        if (otherArtists.isNotEmpty() && filter in setOf(ResultFilter.All, ResultFilter.Artists)) {
            item { Text("Artists", style = AppTheme.type.heading, modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 6.dp)) }
            items(if (filter == ResultFilter.All) otherArtists.take(10) else otherArtists, key = { "a" + it.pluginId + it.id }) { a ->
                ArtistRow(a.name, ArtworkRef.of(a)) { controller.openArtist(a.pluginId, a.id, a.name) }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun PlayAllButton(onClick: () -> Unit) =
    RoundIconButton(Icons.Rounded.PlayArrow, "Play all", onClick, tint = AppTheme.colors.accentInk, iconSize = 28.dp)

@Composable
fun ArtistScreen(page: Page.ArtistPg, controller: AppController) {
    val content = page.page
    val context = PlayContext.artist(page.pluginId, page.id, page.name)
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Header(page.name, onBack = controller::back) {
                content?.topSongs?.takeIf { it.isNotEmpty() }?.let { songs -> PlayAllButton { controller.playSongs(songs, 0, context) } }
            }
        }
        if (content == null) {
            item { Loading() }
            return@LazyColumn
        }
        val songs = content.topSongs.merged()
        if (songs.isNotEmpty()) {
            item { SectionTitle("Popular") }
            itemsIndexed(songs, key = { _, s -> s.key }) { i, s -> SongRow(s, controller) { controller.play(songs, i, context) } }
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
    val context = PlayContext.album(page.pluginId, page.id, page.title)
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Header(page.title, onBack = controller::back) {
                content?.songs?.takeIf { it.isNotEmpty() }?.let { songs -> PlayAllButton { controller.playSongs(songs, 0, context) } }
            }
        }
        if (content == null) {
            item { Loading() }
            return@LazyColumn
        }
        item {
            Box(Modifier.padding(horizontal = 20.dp)) { MutedLine(listOfNotNull(content.album.artist, content.album.year?.toString(), "${content.songs.size} songs").joinToString(" · ")) }
        }
        val songs = content.songs.merged()
        itemsIndexed(songs, key = { _, s -> s.key }) { i, s -> SongRow(s, controller) { controller.play(songs, i, context) } }
    }
}

private enum class LibraryFilter { Playlists, Albums, Artists, Folders, Downloaded }
private enum class LibrarySort(val label: String) { Recent("Recently played"), Name("A to Z") }

private fun gb(bytes: Long): String {
    val tenths = (bytes + 50_000_000) / 100_000_000
    return "${tenths / 10}.${tenths % 10}"
}

@Composable
fun LibraryScreen(controller: AppController, platform: PlatformUi, onSearch: () -> Unit, onSettings: () -> Unit) {
    val songs by controller.library.songs.collectAsState(emptyList())
    val playlists by controller.library.playlists.collectAsState(emptyList())
    val folders by controller.library.folders.collectAsState(emptyList())
    val liked by controller.likedKeys.collectAsState()
    val downloads by controller.library.downloadedSongs.collectAsState(emptyList())
    val usedBytes by controller.library.downloadedBytes.collectAsState(0L)
    val recent by remember { controller.library.recentItems(200) }.collectAsState(emptyList())
    val settings by controller.settings.state.collectAsState()
    val scanning by controller.scanning.collectAsState()
    var filter by rememberSaveable { mutableStateOf<LibraryFilter?>(null) }
    var sort by rememberSaveable { mutableStateOf(LibrarySort.Recent) }
    var grid by rememberSaveable { mutableStateOf(false) }
    var newPlaylist by remember { mutableStateOf(false) }

    // Lower is more recent. Songs played on their own count for their artist and album.
    val rank = buildMap {
        recent.forEachIndexed { i, item ->
            val keys = when (item) {
                is RecentItem.From -> listOfNotNull(item.context.key)
                is RecentItem.Played -> listOfNotNull(
                    item.song.artistId?.let { PlayContext.artist(item.song.pluginId, it, "").key },
                    item.song.albumId?.let { PlayContext.album(item.song.pluginId, it, "").key },
                )
            }
            keys.forEach { if (it !in this) put(it, i) }
        }
    }
    fun show(f: LibraryFilter) = filter == null || filter == f
    val entries = buildList {
        if (show(LibraryFilter.Playlists)) {
            add(Entry(PlayContext.Liked.key!!, "Liked songs", "Playlist · ${songCount(liked.size)}", { LikedArt(it) }) { controller.openContext(PlayContext.Liked) })
            playlists.forEach { p ->
                val ctx = PlayContext.playlist(p.id, p.name)
                add(Entry(ctx.key!!, p.name, "Playlist · ${songCount(p.songs.toInt())}", { ContextArt(ctx, it) }) { controller.openContext(ctx) })
            }
        }
        if (show(LibraryFilter.Downloaded)) {
            add(Entry(PlayContext.Downloaded.key!!, "Downloaded", "${songCount(downloads.size)} · ${gb(usedBytes)} GB", { DownloadedArt(it) }) {
                controller.openContext(PlayContext.Downloaded)
            })
        }
        if (show(LibraryFilter.Folders)) {
            folders.forEach { f ->
                val label = platform.folderLabel(f)
                val ctx = PlayContext.folder(f, label.substringAfterLast('/'))
                add(Entry(ctx.key!!, ctx.title, "Folder · $label · ${songCount(songs.count { it.id.startsWith(f) })}", { FolderArt(it) }) { controller.openContext(ctx) })
            }
        }
        if (show(LibraryFilter.Artists)) {
            songs.mapNotNull { it.artist }.distinct().forEach { a ->
                val ctx = PlayContext.artist(LOCAL_PLUGIN_ID, a, a)
                add(Entry(ctx.key!!, a, "Artist", { ContextArt(ctx, it) }) { controller.openContext(ctx) })
            }
        }
        if (show(LibraryFilter.Albums)) {
            songs.filter { it.albumId != null }.distinctBy { it.albumId }.forEach { s ->
                val ctx = PlayContext.album(LOCAL_PLUGIN_ID, s.albumId!!, s.album!!)
                add(Entry(ctx.key!!, s.album!!, listOfNotNull("Album", s.artist).joinToString(" · "), { ContextArt(ctx, it) }) { controller.openContext(ctx) })
            }
        }
    }.let { all ->
        // Liked songs and Downloaded stay on top; the rest follow the chosen order.
        val pinned = all.filter { it.key == PlayContext.Liked.key || it.key == PlayContext.Downloaded.key }
        val rest = (all - pinned.toSet()).sortedWith(
            when (sort) {
                LibrarySort.Recent -> compareBy<Entry>({ rank[it.key] ?: Int.MAX_VALUE }, { it.title.lowercase() })
                LibrarySort.Name -> compareBy { it.title.lowercase() }
            },
        )
        pinned + rest
    }

    val cap = (settings.storage as? StorageMode.FitCap)?.capBytes
    val full = GridItemSpan(2)
    LazyVerticalGrid(GridCells.Fixed(2), Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item(span = { full }) {
            Header("Library") {
                RoundIconButton(Icons.Rounded.Search, "Search your library", onSearch)
                RoundIconButton(Icons.Rounded.Add, "New playlist", { newPlaylist = true }, iconSize = 24.dp)
            }
        }
        item(span = { full }) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LibraryFilter.entries.forEach { f -> Chip(f.name, filter == f, { filter = if (filter == f) null else f }, small = true) }
            }
        }
        if (scanning) item(span = { full }) { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp), color = AppTheme.colors.accent) }
        item(span = { full }) {
            Box(Modifier.padding(horizontal = 20.dp)) {
                Panel(Modifier.clickable(role = Role.Button, onClick = onSettings), padding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
                    Row(Modifier.fillMaxWidth()) {
                        Text("App downloads", style = AppTheme.type.small.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), modifier = Modifier.weight(1f))
                        Text(if (cap != null) "${gb(usedBytes)} of ${gb(cap)} GB" else "${gb(usedBytes)} GB · no limit", style = AppTheme.type.small, color = AppTheme.colors.muted)
                    }
                    if (cap != null) {
                        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(AppTheme.colors.line)) {
                            Box(Modifier.fillMaxWidth((usedBytes.toFloat() / cap).coerceIn(0f, 1f)).height(6.dp).background(AppTheme.colors.accent))
                        }
                    }
                    Text(
                        if (cap != null) "Least-played downloads go first. Your own music is never deleted." else "Everything you download is kept. Set a limit in Settings.",
                        style = AppTheme.type.caption,
                        color = AppTheme.colors.muted,
                    )
                }
            }
        }
        item(span = { full }) {
            Row(Modifier.padding(start = 20.dp, end = 12.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.height(44.dp).clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { sort = LibrarySort.entries[(sort.ordinal + 1) % LibrarySort.entries.size] },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.SwapVert, null, Modifier.size(18.dp), AppTheme.colors.text)
                    Text(sort.label, style = AppTheme.type.label)
                }
                Spacer(Modifier.weight(1f))
                RoundIconButton(
                    if (grid) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView,
                    if (grid) "Show as list" else "Show as grid",
                    { grid = !grid },
                    tint = AppTheme.colors.muted,
                    iconSize = 20.dp,
                )
            }
        }
        if (filter == LibraryFilter.Downloaded) {
            val merged = downloads.merged()
            items(merged.size, span = { full }, key = { "d" + merged[it].key }) { i ->
                SongRow(merged[i], controller) { controller.play(merged, i, PlayContext.Downloaded) }
            }
        }
        if (grid) {
            items(entries.filter { filter != LibraryFilter.Downloaded || it.key == PlayContext.Downloaded.key }, key = { "g" + it.key }) { e ->
                Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 8.dp).clip(RoundedCornerShape(8.dp)).clickable(onClick = e.open)) {
                    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val side = maxWidth
                        Box(Modifier.clip(RoundedCornerShape(8.dp))) { e.art(side) }
                    }
                    Text(e.title, style = AppTheme.type.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
                    Text(e.subtitle, style = AppTheme.type.caption, color = AppTheme.colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        } else if (filter != LibraryFilter.Downloaded) {
            items(entries, span = { full }, key = { "l" + it.key }) { e ->
                MediaRow(e.title, e.open, art = { e.art(56.dp) }, subtitle = { MutedLine(e.subtitle) })
            }
        }
        if (songs.isEmpty() && playlists.isEmpty() && !scanning && filter == null) {
            item(span = { full }) { Empty("No music yet. Add a folder in Settings.") }
        }
    }
    if (newPlaylist) TextPrompt("New playlist", "Name", "Create", { controller.createPlaylist(it) }) { newPlaylist = false }
}

/** Liked songs, Downloaded or a music folder. */
@Composable
fun SongsScreen(page: Page.SongsPg, controller: AppController) {
    val context = page.context
    val kind = context.key?.substringBefore(':')
    val all by controller.library.songs.collectAsState(emptyList())
    val likedSongs by controller.library.likedSongs.collectAsState(emptyList())
    val downloaded by controller.library.downloadedSongs.collectAsState(emptyList())
    val songs = when (kind) {
        "liked" -> likedSongs
        "downloaded" -> downloaded
        else -> context.key?.substringAfter(':')?.let { folder -> all.filter { it.id.startsWith(folder) } }.orEmpty()
    }.merged()
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Header(context.title, onBack = controller::back) {
                if (songs.isNotEmpty()) PlayAllButton { controller.play(songs, 0, context) }
            }
        }
        if (songs.isEmpty()) {
            item {
                Empty(
                    when (kind) {
                        "liked" -> "Tap the heart on Now playing to keep a song here."
                        "downloaded" -> "Songs you download, and torrents you play to the end, show up here."
                        else -> "No songs in this folder yet. Rescan it in Settings."
                    },
                )
            }
        }
        itemsIndexed(songs, key = { _, s -> s.key }) { i, s ->
            SongRow(s, controller) { controller.play(songs, i, context) }
        }
    }
}

@Composable
fun PlaylistScreen(page: Page.PlaylistPg, controller: AppController) {
    val songs by remember(page.id) { controller.library.playlistSongs(page.id) }.collectAsState(emptyList())
    var renaming by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val merged = songs.merged()
    val context = PlayContext.playlist(page.id, page.name)
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Header(page.name, onBack = controller::back) {
                if (merged.isNotEmpty()) PlayAllButton { controller.play(merged, 0, context) }
                TextButton(onClick = { renaming = true }) { Text("Rename", color = AppTheme.colors.text) }
                RoundIconButton(Icons.Rounded.Delete, "Delete playlist", { confirmDelete = true })
            }
        }
        if (songs.isEmpty()) item { Empty("Add songs from their menu.") }
        itemsIndexed(merged, key = { i, s -> "$i${s.key}" }) { i, s ->
            SongRow(s, controller, extraMenu = { close ->
                if (i > 0) DropdownMenuItem(text = { Text("Move up") }, onClick = { close(); controller.movePlaylistItem(page.id, i, i - 1) })
                if (i < merged.lastIndex) DropdownMenuItem(text = { Text("Move down") }, onClick = { close(); controller.movePlaylistItem(page.id, i, i + 1) })
                DropdownMenuItem(text = { Text("Remove from playlist") }, onClick = { close(); controller.removeFromPlaylist(page.id, i) })
            }) { controller.play(merged, i, context) }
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

fun songCount(n: Int) = if (n == 1) "1 song" else "$n songs"
