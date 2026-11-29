package ca.taibo.mediaplayer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ca.taibo.mediaplayer.app.AppController
import ca.taibo.mediaplayer.app.ArtworkRef
import ca.taibo.mediaplayer.app.PlaybackState
import ca.taibo.mediaplayer.app.RepeatMode
import ca.taibo.mediaplayer.app.SongSources
import ca.taibo.mediaplayer.app.SourceKind
import ca.taibo.mediaplayer.app.kindBadge
import ca.taibo.mediaplayer.library.LOCAL_PLUGIN_ID
import ca.taibo.mediaplayer.library.key
import ca.taibo.mediaplayer.model.Source
import ca.taibo.mediaplayer.model.StreamCandidate
import ca.taibo.mediaplayer.plugin.TransportStatus
import ca.taibo.mediaplayer.search.MergedSong
import kotlinx.coroutines.delay
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** The badge for what's playing now: the opened source, or a guess from the song until it opens. */
private fun nowBadge(state: PlaybackState, sources: SongSources?): SourceKind? =
    sources?.options?.getOrNull(sources.active)?.source?.kindBadge
        ?: state.current?.takeIf { it.pluginId == LOCAL_PLUGIN_ID }?.let { SourceKind.Phone }

@Composable
fun MiniPlayer(state: PlaybackState, controller: AppController, onOpen: () -> Unit) {
    val song = state.current ?: return
    val all by controller.sources.collectAsState()
    val c = AppTheme.colors
    Box(
        Modifier.padding(start = 8.dp, end = 8.dp, bottom = 4.dp).fillMaxWidth().height(60.dp).clip(RoundedCornerShape(10.dp))
            .background(c.surface2).clickable(role = Role.Button, onClick = onOpen)
            .semantics { contentDescription = "Open ${song.title}, now playing" },
    ) {
        Row(Modifier.fillMaxSize().padding(start = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.clip(RoundedCornerShape(6.dp))) { Artwork(44.dp, art = ArtworkRef.of(song)) }
            Column(Modifier.weight(1f).padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(song.title, style = AppTheme.type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                when {
                    state.error != null -> Text(state.error.orEmpty(), style = AppTheme.type.caption, color = MaterialTheme.colorScheme.error, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    state.isBuffering && all[song.key] == null -> Text("Finding a source…", style = AppTheme.type.caption, color = c.muted, maxLines = 1)
                    else -> BadgedLine(listOfNotNull(nowBadge(state, all[song.key])), song.artist.orEmpty())
                }
            }
            RoundIconButton(if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (state.isPlaying) "Pause" else "Play", controller.playback::togglePlay)
        }
        val progress = if (state.durationMs > 0) (state.positionMs.toFloat() / state.durationMs).coerceIn(0f, 1f) else 0f
        Box(Modifier.align(Alignment.BottomStart).padding(horizontal = 8.dp).fillMaxWidth().height(2.dp).background(c.miniTrack)) {
            Box(Modifier.fillMaxWidth(progress).height(2.dp).background(c.text))
        }
    }
}

private fun format(candidate: StreamCandidate): String? {
    val name = when (val s = candidate.source) {
        is Source.Url -> s.url
        is Source.Transported -> s.params["fileName"]?.jsonPrimitive?.contentOrNull
        is Source.File -> s.uri
    }
    val ext = name?.substringBefore('?')?.substringAfterLast('.', "")?.takeIf { it.length in 2..4 }?.uppercase()
    return candidate.quality ?: ext
}

private fun optionLabel(candidate: StreamCandidate, pluginName: (String) -> String?): String = when (val s = candidate.source) {
    is Source.File -> "On this phone"
    is Source.Url -> listOfNotNull(pluginName(candidate.pluginId) ?: "Web", format(candidate)).joinToString(" · ")
    is Source.Transported -> listOfNotNull(s.kind.replaceFirstChar { it.uppercase() }, format(candidate)?.takeUnless { it.equals(s.kind, ignoreCase = true) })
        .joinToString(" · ")
}

private fun optionDetail(candidate: StreamCandidate, status: TransportStatus?, sizeBytes: Long?, mobileData: Boolean, fileLabel: (String) -> String): String =
    when (val s = candidate.source) {
        is Source.File -> fileLabel(s.uri)
        is Source.Url -> "Streams over HTTP. Nothing is kept on the phone."
        is Source.Transported -> buildList {
            status?.peers?.let { add("$it ${if (it == 1) "peer" else "peers"}") }
            val size = sizeBytes ?: candidate.sizeBytes
            val got = status?.downloadedBytes
            if (size != null && size > 0 && got != null) add("${(got * 100 / size).coerceIn(0, 100)}% buffered")
            add(if (mobileData) "may use mobile data" else "Wi-Fi only")
            if (status?.sharing == true) add("seeding while it downloads")
        }.joinToString(" · ")
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NowPlayingScreen(state: PlaybackState, controller: AppController, platform: PlatformUi, onClose: () -> Unit) {
    val song = state.current ?: return
    val c = AppTheme.colors
    val all by controller.sources.collectAsState()
    val liked by controller.likedKeys.collectAsState()
    val settings by controller.settings.state.collectAsState()
    val entries by controller.registry.entries.collectAsState()
    val sources = all[song.key]
    val active = sources?.options?.getOrNull(sources.active)
    var status by remember(song.key) { mutableStateOf<TransportStatus?>(null) }
    var menu by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }

    LaunchedEffect(song.key, sources?.sessionId) {
        status = null
        if (sources?.sessionId == null) return@LaunchedEffect
        while (true) {
            status = controller.transportStatus(song.key)
            delay(1_000)
        }
    }

    val bufferedFraction = maxOf(
        if (state.durationMs > 0) state.bufferedMs.toFloat() / state.durationMs else 0f,
        // The player only reads a little ahead; a torrent may already hold much more of the file.
        status?.let { st ->
            val size = sources?.sizeBytes ?: return@let null
            val end = (st.readPosition ?: return@let null) + (st.readyBytes ?: 0)
            end.toFloat() / size
        } ?: 0f,
    )

    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides c.text) {
    Column(
        Modifier.fillMaxSize().background(c.npBg).windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RoundIconButton(Icons.Rounded.KeyboardArrowDown, "Close player", onClose, iconSize = 24.dp)
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val from = state.context?.title
                Text(if (from != null) "PLAYING FROM" else "PLAYING", style = AppTheme.type.overline.copy(fontSize = 11.sp, fontWeight = FontWeight.Normal), color = c.npMuted)
                Text(from ?: "${state.index + 1} of ${state.queue.size}", style = AppTheme.type.small.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Box {
                RoundIconButton(Icons.Rounded.MoreVert, "More options", { menu = true })
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Add to playlist") }, onClick = { menu = false; picking = true })
                    if (song.pluginId != LOCAL_PLUGIN_ID) {
                        DropdownMenuItem(text = { Text("Download") }, onClick = { menu = false; controller.download(MergedSong(listOf(song))) })
                    }
                    song.artistId?.let { id ->
                        DropdownMenuItem(text = { Text("Go to artist") }, onClick = { menu = false; onClose(); controller.openArtist(song.pluginId, id, song.artist ?: id) })
                    }
                    song.albumId?.let { id ->
                        DropdownMenuItem(text = { Text("Go to album") }, onClick = { menu = false; onClose(); controller.openAlbum(song.pluginId, id, song.album ?: id) })
                    }
                }
            }
        }

        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val side = maxWidth
            Box(Modifier.clip(RoundedCornerShape(12.dp))) { Artwork(side, art = ArtworkRef.of(song)) }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(song.title, style = AppTheme.type.playerTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(listOfNotNull(song.artist, song.album).joinToString(" · "), style = AppTheme.type.body.copy(fontSize = 16.sp, fontWeight = FontWeight.Normal), color = c.npSoft)
                state.error?.let { Text(it, style = AppTheme.type.small, color = MaterialTheme.colorScheme.error) }
            }
            val isLiked = song.key in liked
            RoundIconButton(
                if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                if (isLiked) "Remove from liked songs" else "Add to liked songs",
                { controller.setLiked(song, !isLiked) },
                tint = if (isLiked) c.accentInk else c.text,
                size = 48.dp,
                iconSize = 28.dp,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            SeekBar(state.positionMs, state.durationMs, bufferedFraction, controller.playback::seekTo)
            Row(Modifier.fillMaxWidth()) {
                Text(formatTime(state.positionMs), style = AppTheme.type.caption, color = c.npMuted, modifier = Modifier.weight(1f))
                Text(formatTime(state.durationMs), style = AppTheme.type.caption, color = c.npMuted)
            }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Box(Modifier.semantics { stateDescription = if (state.shuffle) "On" else "Off" }) {
                RoundIconButton(Icons.Rounded.Shuffle, "Shuffle", { controller.playback.setShuffle(!state.shuffle) },
                    tint = if (state.shuffle) c.accentInk else c.npMuted, size = 48.dp, iconSize = 24.dp)
            }
            RoundIconButton(Icons.Rounded.SkipPrevious, "Previous", controller.playback::previous, size = 56.dp, iconSize = 32.dp)
            Box(
                Modifier.size(76.dp).clip(CircleShape).background(c.accent).clickable(role = Role.Button, onClick = controller.playback::togglePlay)
                    .semantics { contentDescription = if (state.isPlaying) "Pause" else "Play" },
                contentAlignment = Alignment.Center,
            ) { Icon(if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null, Modifier.size(36.dp), c.onAccent) }
            RoundIconButton(Icons.Rounded.SkipNext, "Next", controller.playback::next, size = 56.dp, iconSize = 32.dp)
            val nextRepeat = RepeatMode.entries[(state.repeat.ordinal + 1) % RepeatMode.entries.size]
            Box(Modifier.semantics { stateDescription = "Repeat ${state.repeat.name.lowercase()}" }) {
                RoundIconButton(
                    if (state.repeat == RepeatMode.One) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                    "Repeat",
                    { controller.playback.setRepeat(nextRepeat) },
                    tint = if (state.repeat == RepeatMode.Off) c.npMuted else c.accentInk,
                    size = 48.dp,
                    iconSize = 24.dp,
                )
            }
        }

        Panel(color = c.npCard, padding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
            Row(Modifier.fillMaxWidth()) {
                Overline("Source", c.npMuted, Modifier.weight(1f))
                if (sources != null) Text("${sources.options.size} found", style = AppTheme.type.caption, color = c.npMuted)
            }
            if (sources == null) {
                Text(if (state.error != null) "No source could play this song." else "Finding sources…", style = AppTheme.type.small, color = c.npSoft)
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    sources.options.forEachIndexed { i, option ->
                        val on = i == sources.active
                        Box(
                            Modifier.height(36.dp).clip(CircleShape)
                                .then(if (on) Modifier.background(c.accent) else Modifier.border(1.dp, c.npLine, CircleShape))
                                .selectable(on, role = Role.RadioButton) { if (!on) controller.playback.switchSource(i) }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                optionLabel(option) { id -> entries.firstOrNull { it.manifest.id == id }?.manifest?.name },
                                style = AppTheme.type.small.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium),
                                color = if (on) c.onAccent else c.text,
                                maxLines = 1,
                            )
                        }
                    }
                }
                active?.let {
                    Text(optionDetail(it, status, sources.sizeBytes, settings.allowMobileData, platform.folderLabel), style = AppTheme.type.small, color = c.npSoft)
                }
            }
        }
    }
    }
    if (picking) PlaylistPicker(controller, song) { picking = false }
}

fun formatTime(ms: Long): String {
    val total = ms / 1000
    return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
}
