package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.PlaybackProfile
import ca.taibo.mediaplayer.model.profile
import ca.taibo.mediaplayer.playback.BookControls
import ca.taibo.mediaplayer.playback.ListenSettings
import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.QueueEntry
import ca.taibo.mediaplayer.playback.RepeatMode
import ca.taibo.mediaplayer.playback.speedKey
import ca.taibo.mediaplayer.playback.timeLeft
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

/** The full-screen player behind the mini player. */
@Composable
fun NowPlaying(services: AppServices, navigator: Navigator) {
    val state by services.player.state.collectAsState()
    val entry = state.current
    val part = entry?.item as? BookPart
    // A book shows by chapter: its title, a seek bar over it, and moves between chapters.
    val book = playingBook(services, state)
    val chapter = book?.let { chapterAt(it, state.bookPositionMs ?: 0) }?.takeIf { it >= 0 }
    // Books: skips and speed instead of shuffle, repeat, Like, the queue and casting.
    val spoken = state.spoken
    val c = AppTheme.colors
    Column(
        Modifier.fillMaxSize().background(c.bg).windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = Space.xl),
    ) {
        Row(Modifier.fillMaxWidth().padding(top = Space.s), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = navigator::back) { Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Close player", tint = c.text) }
            Text(
                entry?.track?.albumTitle ?: part?.bookTitle ?: "",
                style = AppTheme.type.label,
                color = c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = Space.s),
            )
            if (!spoken) {
                CastButton(services.casting)
                IconButton(onClick = { navigator.queueOpen = true }) {
                    Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = "Queue", tint = c.text)
                }
            }
        }
        val details: @Composable ColumnScope.() -> Unit = {
            if (entry != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        val title = chapter?.let { book.chapters[it].title } ?: entry.item.title
                        Text(title, style = AppTheme.type.section, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            entry.track?.artistName
                                ?: part?.let { listOfNotNull(it.bookTitle, it.author).joinToString(" · ") } ?: "",
                            style = AppTheme.type.body,
                            color = c.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!spoken) LikeButton(services, entry)
                }
            }
            castTarget(services.casting)?.let { Text(it, style = AppTheme.type.caption, color = c.accentInk) }
            if (waitingForWifi(services)) {
                Text("$WAITING_FOR_WIFI: Wi-Fi only is on in Settings", style = AppTheme.type.caption, color = c.accentInk)
            } else if (waitingForSpace(services) && state.buffering) {
                Text(WAITING_FOR_SPACE, style = AppTheme.type.caption, color = c.accentInk)
            } else {
                state.error?.let {
                    Text(if (spoken) playbackError(it) else "Couldn't play this file ($it)", style = AppTheme.type.caption, color = c.accentInk)
                }
            }
            if (book != null && chapter != null) {
                ChapterSeekBar(state, book, chapter, onSeek = { BookControls(services.player, book.chapters).seek(it) })
            } else {
                SeekBar(state, onSeek = services.player::seekTo)
            }
            if (spoken) {
                SpokenControls(state, services, book, chapter)
            } else {
                Controls(state, services)
                services.sleepTimer.let { timer ->
                    Row(Modifier.fillMaxWidth().padding(top = Space.s), horizontalArrangement = Arrangement.Center) {
                        SleepTimerChip(timer, state, null, null)
                    }
                }
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val artUrl = entry?.item?.artworkUrl
            if (maxWidth > maxHeight && maxWidth >= 600.dp) {
                // Landscape tablets and desktop windows: the cover beside the controls, as Spotify's
                // and Audible's big-screen players have it, instead of a cover taller than the window.
                Row(
                    Modifier.fillMaxSize().padding(vertical = Space.xl),
                    horizontalArrangement = Arrangement.spacedBy(48.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.CenterEnd) {
                        Artwork(artUrl, Modifier.widthIn(max = 560.dp).aspectRatio(1f), RoundedCornerShape(12.dp))
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth(), content = details)
                    }
                }
            } else {
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Spacer(Modifier.weight(1f))
                    Artwork(artUrl, Modifier.widthIn(max = 520.dp).fillMaxWidth().aspectRatio(1f), RoundedCornerShape(12.dp))
                    Spacer(Modifier.weight(1f))
                    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth(), content = details)
                    Spacer(Modifier.padding(bottom = Space.xl))
                }
            }
        }
    }
}

@Composable
internal fun LikeButton(services: AppServices, entry: QueueEntry) {
    val liked by remember(entry.item.id) { services.library.isLiked(entry.item.id) }.collectAsState(false)
    IconButton(onClick = { services.actions.setLiked(entry.item.id, !liked) }) {
        Icon(
            if (liked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
            contentDescription = if (liked) "Remove from Liked" else "Like",
            tint = if (liked) AppTheme.colors.accentInk else AppTheme.colors.text,
        )
    }
}

@Composable
private fun SeekBar(state: PlayerState, onSeek: (Long) -> Unit) {
    val c = AppTheme.colors
    val duration = state.durationMs ?: 0L
    // While dragging, the thumb follows the finger instead of the player.
    var dragging by remember { mutableStateOf<Float?>(null) }
    val fraction = dragging ?: if (duration > 0) state.positionMs.toFloat() / duration else 0f
    Column(Modifier.padding(top = Space.l)) {
        Slider(
            value = fraction.coerceIn(0f, 1f),
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let { onSeek((it * duration).toLong()) }
                dragging = null
            },
            enabled = duration > 0,
            colors = SliderDefaults.colors(thumbColor = c.text, activeTrackColor = c.text, inactiveTrackColor = c.line),
        )
        Row(Modifier.fillMaxWidth()) {
            Text(formatTime((fraction * duration).toLong()), style = AppTheme.type.caption, color = c.muted)
            Spacer(Modifier.weight(1f))
            Text(formatTime(state.durationMs), style = AppTheme.type.caption, color = c.muted)
        }
    }
}

/**
 * The seek bar over the book's [chapter], with the time into it and left in it, and the time left
 * in the whole book. [onSeek] takes a position across the book.
 */
@Composable
private fun ChapterSeekBar(state: PlayerState, book: Book, chapter: Int, onSeek: (Long) -> Unit) {
    val c = AppTheme.colors
    val start = book.chapters[chapter].startMs
    val length = chapterLength(book, chapter) ?: 0L
    val position = ((state.bookPositionMs ?: start) - start).coerceIn(0, length)
    var dragging by remember { mutableStateOf<Float?>(null) }
    val fraction = dragging ?: if (length > 0) position.toFloat() / length else 0f
    Column(Modifier.padding(top = Space.l)) {
        Slider(
            value = fraction.coerceIn(0f, 1f),
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let { onSeek(start + (it * length).toLong()) }
                dragging = null
            },
            enabled = length > 0,
            colors = SliderDefaults.colors(thumbColor = c.text, activeTrackColor = c.text, inactiveTrackColor = c.line),
        )
        Row(Modifier.fillMaxWidth()) {
            val at = (fraction * length).toLong()
            Text(formatTime(at), style = AppTheme.type.caption, color = c.muted)
            Spacer(Modifier.weight(1f))
            Text("-" + formatTime(length - at), style = AppTheme.type.caption, color = c.muted)
        }
        val left = state.bookPositionMs?.let { timeLeft(it, state.bookDurationMs ?: book.durationMs) }
        left?.let {
            Text(
                "$it in book", style = AppTheme.type.caption, color = c.muted,
                modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun Controls(state: PlayerState, services: AppServices) {
    val c = AppTheme.colors
    val player = services.player
    Row(Modifier.fillMaxWidth().padding(top = Space.m), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { player.setShuffle(!state.shuffle) }) {
            Icon(Icons.Filled.Shuffle, contentDescription = "Shuffle", tint = if (state.shuffle) c.accentInk else c.muted)
        }
        IconButton(onClick = player::previous) { Icon(Icons.Filled.SkipPrevious, contentDescription = "Previous", tint = c.text, modifier = Modifier.size(36.dp)) }
        Box(
            Modifier.size(68.dp).clip(CircleShape).background(c.text).clickable(onClick = player::playPause),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (state.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = if (state.playing) "Pause" else "Play",
                tint = c.bg,
                modifier = Modifier.size(36.dp),
            )
        }
        IconButton(onClick = player::next) { Icon(Icons.Filled.SkipNext, contentDescription = "Next", tint = c.text, modifier = Modifier.size(36.dp)) }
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

/**
 * Skip back 15 s and forward 30 s around play, then the speed, skip silence where this player has
 * them, and the sleep timer. A [book] adds previous and next chapter and its Chapters sheet.
 */
@Composable
private fun SpokenControls(state: PlayerState, services: AppServices, book: Book?, chapter: Int?) {
    val c = AppTheme.colors
    val player = services.player
    val profile = state.current?.item?.profile ?: PlaybackProfile.Audiobook
    val scope = rememberCoroutineScope()
    val controls = book?.let { BookControls(player, it.chapters) }
    var chaptersOpen by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(top = Space.m), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        if (controls != null) {
            IconButton(onClick = controls::previousChapter) {
                Icon(Icons.Filled.SkipPrevious, contentDescription = "Previous chapter", tint = c.text, modifier = Modifier.size(32.dp))
            }
        }
        IconButton(onClick = { player.skip(-profile.skipBackMs) }, modifier = Modifier.size(56.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Replay, contentDescription = "Back ${profile.skipBackMs / 1000} seconds", tint = c.text, modifier = Modifier.size(40.dp))
                Text("${profile.skipBackMs / 1000}", style = AppTheme.type.caption, color = c.text, modifier = Modifier.padding(top = 4.dp))
            }
        }
        Box(
            Modifier.size(68.dp).clip(CircleShape).background(c.text).clickable(onClick = player::playPause),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (state.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = if (state.playing) "Pause" else "Play",
                tint = c.bg,
                modifier = Modifier.size(36.dp),
            )
        }
        IconButton(onClick = { player.skip(profile.skipForwardMs) }, modifier = Modifier.size(56.dp)) {
            Icon(Icons.Filled.Forward30, contentDescription = "Forward ${profile.skipForwardMs / 1000} seconds", tint = c.text, modifier = Modifier.size(40.dp))
        }
        if (controls != null) {
            IconButton(onClick = controls::nextChapter) {
                Icon(Icons.Filled.SkipNext, contentDescription = "Next chapter", tint = c.text, modifier = Modifier.size(32.dp))
            }
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(top = Space.m),
        horizontalArrangement = Arrangement.spacedBy(Space.s, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (book != null) {
            AssistChip(
                onClick = { chaptersOpen = true },
                label = { Text("Chapters") },
                leadingIcon = { Icon(Icons.AutoMirrored.Filled.List, contentDescription = null) },
            )
        }
        val key = state.current?.item?.let(::speedKey)
        if (player.speedSupported && key != null) SpeedChip(services, key)
        if (player.skipSilenceSupported) {
            FilterChip(
                selected = state.skipSilence,
                onClick = {
                    val on = !state.skipSilence
                    scope.launch(Dispatchers.Default) { ListenSettings(services.library).skipSilence = on }
                    player.setSkipSilence(on)
                },
                label = { Text("Skip silence") },
            )
        }
    }
    services.sleepTimer.let { timer ->
        val left = if (book != null && chapter != null) {
            (chapterLength(book, chapter) ?: 0L) - ((state.bookPositionMs ?: 0L) - book.chapters[chapter].startMs)
        } else {
            null
        }
        Row(Modifier.fillMaxWidth().padding(top = Space.s), horizontalArrangement = Arrangement.Center) {
            SleepTimerChip(timer, state, book, left?.coerceAtLeast(0))
        }
    }
    if (chaptersOpen && book != null && controls != null) {
        ChaptersSheet(book, chapter ?: -1, onPick = {
            chaptersOpen = false
            controls.playChapter(it)
        }, onDismiss = { chaptersOpen = false })
    }
}

/** What's playing and what's next. Drag the handles to reorder, except while shuffling. */
@Composable
fun QueueScreen(services: AppServices, navigator: Navigator) {
    val state by services.player.state.collectAsState()
    val c = AppTheme.colors
    var upNext by remember { mutableStateOf(state.upNext) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(state) { if (!dragging) upNext = state.upNext }
    val listState = rememberLazyListState()
    val reorder = rememberReorderableLazyListState(listState) { from, to ->
        val fromIndex = upNext.indexOfFirst { it.key == from.key }
        val toIndex = upNext.indexOfFirst { it.key == to.key }
        if (fromIndex >= 0 && toIndex >= 0) {
            upNext = upNext.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
        }
    }
    Column(Modifier.fillMaxSize().background(c.bg).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().padding(top = Space.s), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = navigator::back) { Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Close queue", tint = c.text) }
            Text("Queue", style = AppTheme.type.section, color = c.text)
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
            state.current?.let { current ->
                item(key = "now") {
                    Column(Modifier.padding(horizontal = Space.screen, vertical = Space.s)) {
                        Text("Now playing", style = AppTheme.type.label, color = c.muted)
                        QueueRow(current, highlighted = true, onClick = {}, trailing = {})
                    }
                }
            }
            item(key = "next-title") {
                Text(
                    if (state.shuffle) "Next up (shuffled, reordering is off)" else "Next up",
                    style = AppTheme.type.label,
                    color = c.muted,
                    modifier = Modifier.padding(horizontal = Space.screen, vertical = Space.s),
                )
            }
            items(upNext, key = { it.key }) { entry ->
                ReorderableItem(reorder, key = entry.key) { _ ->
                    Row(Modifier.padding(start = Space.screen), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            QueueRow(entry, highlighted = false, onClick = { services.player.skipTo(entry) }) {
                                IconButton(onClick = { services.player.remove(entry) }) {
                                    Icon(Icons.Filled.Close, contentDescription = "Remove ${entry.item.title}", tint = c.muted)
                                }
                            }
                        }
                        if (!state.shuffle) {
                            IconButton(
                                modifier = Modifier.draggableHandle(
                                    onDragStarted = { dragging = true },
                                    onDragStopped = {
                                        dragging = false
                                        val position = upNext.indexOfFirst { it.key == entry.key }
                                        if (position >= 0) services.player.move(entry, state.index + 1 + position)
                                    },
                                ),
                                onClick = {},
                            ) { Icon(Icons.Filled.DragHandle, contentDescription = "Reorder", tint = c.muted) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueRow(entry: QueueEntry, highlighted: Boolean, onClick: () -> Unit, trailing: @Composable () -> Unit) {
    val c = AppTheme.colors
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = Space.s), verticalAlignment = Alignment.CenterVertically) {
        Artwork(entry.item.artworkUrl, Modifier.size(44.dp), RoundedCornerShape(4.dp))
        Column(Modifier.weight(1f).padding(horizontal = Space.m)) {
            Text(entry.item.title, style = AppTheme.type.title, color = if (highlighted) c.accentInk else c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(entry.track?.artistName ?: "", style = AppTheme.type.caption, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}
