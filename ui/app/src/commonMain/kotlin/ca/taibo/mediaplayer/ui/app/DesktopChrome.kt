package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.profile
import ca.taibo.mediaplayer.playback.BookControls
import ca.taibo.mediaplayer.playback.RepeatMode
import ca.taibo.mediaplayer.playback.speedKey
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space

/**
 * The desktop sidebar, as Spotify and Prime Video have: the three sections, shortcuts into the
 * music library, and Settings at the foot, where Windows apps keep it.
 */
@Composable
internal fun Sidebar(navigator: Navigator, onSettings: () -> Unit, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Column(
        modifier.width(SIDEBAR_WIDTH).fillMaxHeight().clip(RoundedCornerShape(12.dp)).background(c.surface)
            .padding(horizontal = Space.s, vertical = Space.l),
    ) {
        Row(Modifier.padding(start = Space.m, end = Space.m, bottom = Space.l), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(28.dp).clip(RoundedCornerShape(8.dp)).background(c.accent), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = c.onAccent, modifier = Modifier.size(20.dp))
            }
            Text("Media Player", style = AppTheme.type.title, color = c.text, modifier = Modifier.padding(start = Space.m))
        }
        Tab.entries.forEach { tab ->
            SidebarItem(tab.icon, tab.label, selected = navigator.tab == tab && navigator.route == null) { navigator.select(tab) }
        }
        Text(
            "Your music",
            style = AppTheme.type.label,
            color = c.muted,
            modifier = Modifier.padding(start = Space.m, top = Space.xl, bottom = Space.s),
        )
        listOf(
            Triple(Icons.Filled.Favorite, "Liked songs", Route.Liked),
            Triple(Icons.AutoMirrored.Filled.QueueMusic, "Playlists", Route.Playlists),
            Triple(Icons.Filled.Album, "Albums", Route.Albums),
            Triple(Icons.Filled.Person, "Artists", Route.Artists),
        ).forEach { (icon, label, route) ->
            SidebarItem(icon, label, selected = navigator.tab == Tab.Music && navigator.route == route) {
                navigator.jump(Tab.Music, route)
            }
        }
        Spacer(Modifier.weight(1f))
        SidebarItem(Icons.Outlined.Settings, "Settings", selected = false, onClick = onSettings)
    }
}

@Composable
private fun SidebarItem(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(8.dp))
            .background(if (selected) c.surface2 else c.surface)
            .clickable(onClick = onClick).padding(horizontal = Space.m),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = if (selected) c.accentInk else c.muted, modifier = Modifier.size(22.dp))
        Text(
            label,
            style = AppTheme.type.title,
            color = if (selected) c.text else c.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = Space.m),
        )
    }
}

/**
 * The desktop player bar: what plays on the left, the controls and seek bar in the middle, and
 * Like, the queue, casting and the full player on the right. Books get skips, chapters and speed.
 */
@Composable
internal fun PlayerBar(services: AppServices, navigator: Navigator) {
    val c = AppTheme.colors
    val state by services.player.state.collectAsState()
    val entry = state.current ?: return
    val player = services.player
    val part = entry.item as? BookPart
    val book = playingBook(services, state)
    val chapter = book?.let { chapterAt(it, state.bookPositionMs ?: 0) }?.takeIf { it >= 0 }
    val spoken = state.spoken
    Row(
        Modifier.fillMaxWidth().height(PLAYER_BAR_HEIGHT).padding(horizontal = Space.l),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // What plays: a click opens the full player.
        Row(
            Modifier.weight(0.3f).clip(RoundedCornerShape(8.dp)).clickable { navigator.nowPlayingOpen = true }.padding(Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Artwork(entry.item.artworkUrl, Modifier.size(56.dp), RoundedCornerShape(6.dp))
            Column(Modifier.weight(1f).padding(start = Space.m)) {
                val title = chapter?.let { book?.chapters?.getOrNull(it)?.title } ?: part?.bookTitle ?: entry.item.title
                Text(title, style = AppTheme.type.title, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val subtitle = when {
                    waitingForWifi(services) -> WAITING_FOR_WIFI
                    else -> entry.track?.artistName ?: part?.let { listOfNotNull(it.bookTitle?.takeIf { chapter != null }, it.author).joinToString(" · ") }
                }
                if (!subtitle.isNullOrEmpty()) {
                    Text(subtitle, style = AppTheme.type.caption, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        // The controls over the seek bar.
        Column(Modifier.weight(0.4f), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Space.s, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (spoken) {
                    val profile = entry.item.profile
                    IconButton(onClick = { player.skip(-profile.skipBackMs) }) {
                        Icon(Icons.Filled.Replay, contentDescription = "Back ${profile.skipBackMs / 1000} seconds", tint = c.text)
                    }
                    PlayPause(state.playing, player::playPause)
                    IconButton(onClick = { player.skip(profile.skipForwardMs) }) {
                        Icon(Icons.Filled.Forward30, contentDescription = "Forward ${profile.skipForwardMs / 1000} seconds", tint = c.text)
                    }
                } else {
                    IconButton(onClick = { player.setShuffle(!state.shuffle) }) {
                        Icon(Icons.Filled.Shuffle, contentDescription = "Shuffle", tint = if (state.shuffle) c.accentInk else c.muted)
                    }
                    IconButton(onClick = player::previous) { Icon(Icons.Filled.SkipPrevious, contentDescription = "Previous", tint = c.text) }
                    PlayPause(state.playing, player::playPause)
                    IconButton(onClick = player::next) { Icon(Icons.Filled.SkipNext, contentDescription = "Next", tint = c.text) }
                    IconButton(onClick = {
                        player.setRepeat(when (state.repeat) { RepeatMode.Off -> RepeatMode.All; RepeatMode.All -> RepeatMode.One; RepeatMode.One -> RepeatMode.Off })
                    }) {
                        Icon(
                            if (state.repeat == RepeatMode.One) Icons.Filled.RepeatOne else Icons.Filled.Repeat,
                            contentDescription = "Repeat: ${state.repeat.name}",
                            tint = if (state.repeat == RepeatMode.Off) c.muted else c.accentInk,
                        )
                    }
                }
            }
            if (book != null && chapter != null) {
                val start = book.chapters[chapter].startMs
                val length = chapterLength(book, chapter) ?: 0L
                val at = ((state.bookPositionMs ?: start) - start).coerceIn(0, length)
                InlineSeek(at, length) { BookControls(player, book.chapters).seek(start + it) }
            } else {
                InlineSeek(state.positionMs, state.durationMs ?: 0L, player::seekTo)
            }
        }
        // Like, the queue, casting and the full player; books get their speed instead.
        Row(Modifier.weight(0.3f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            val bookKey = speedKey(entry.item)
            if (spoken && player.speedSupported && bookKey != null) SpeedChip(services, bookKey, compact = true)
            if (!spoken) {
                LikeButton(services, entry)
                IconButton(onClick = { navigator.queueOpen = !navigator.queueOpen }) {
                    Icon(
                        Icons.AutoMirrored.Filled.QueueMusic, contentDescription = "Queue",
                        tint = if (navigator.queueOpen) c.accentInk else c.text,
                    )
                }
                CastButton(services.casting)
            }
            IconButton(onClick = { navigator.nowPlayingOpen = true }) {
                Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "Open player", tint = c.text)
            }
        }
    }
}

@Composable
private fun PlayPause(playing: Boolean, onClick: () -> Unit) {
    val c = AppTheme.colors
    Box(
        Modifier.size(40.dp).clip(CircleShape).background(c.text).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
            contentDescription = if (playing) "Pause" else "Play",
            tint = c.bg,
            modifier = Modifier.size(24.dp),
        )
    }
}

/** Time played, a thin seek bar and the length on one line, as desktop players lay it out. */
@Composable
private fun InlineSeek(positionMs: Long, durationMs: Long, onSeek: (Long) -> Unit) {
    val c = AppTheme.colors
    var dragging by remember { mutableStateOf<Float?>(null) }
    val fraction = dragging ?: if (durationMs > 0) positionMs.toFloat() / durationMs else 0f
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(formatTime((fraction * durationMs).toLong()), style = AppTheme.type.caption, color = c.muted)
        Slider(
            value = fraction.coerceIn(0f, 1f),
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let { onSeek((it * durationMs).toLong()) }
                dragging = null
            },
            enabled = durationMs > 0,
            colors = SliderDefaults.colors(thumbColor = c.text, activeTrackColor = c.text, inactiveTrackColor = c.line),
            modifier = Modifier.weight(1f).padding(horizontal = Space.s),
        )
        Text(formatTime(durationMs), style = AppTheme.type.caption, color = c.muted)
    }
}

internal val SIDEBAR_WIDTH = 240.dp
private val PLAYER_BAR_HEIGHT = 100.dp
