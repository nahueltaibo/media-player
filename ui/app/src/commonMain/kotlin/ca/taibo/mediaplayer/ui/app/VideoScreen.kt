package ca.taibo.mediaplayer.ui.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.profile
import ca.taibo.mediaplayer.playback.VideoPlayback
import ca.taibo.mediaplayer.playback.VideoProgress
import ca.taibo.mediaplayer.playback.code
import ca.taibo.mediaplayer.playback.episodeAfter
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * The full-screen player for [Navigator.video]. Tap shows the controls, double-tap on either half
 * skips back or ahead. Opened without a start position, it offers to resume a saved one.
 */
@Composable
fun VideoScreen(services: AppServices, navigator: Navigator) {
    val video = services.video ?: return
    val item = navigator.video ?: return
    val state by video.state.collectAsState()
    var asking by remember(item) { mutableStateOf<Long?>(null) }
    var controls by remember { mutableStateOf(true) }
    var lastTouch by remember { mutableStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    var next by remember(item) { mutableStateOf<Episode?>(null) }
    LaunchedEffect(item) {
        if (item is Episode) {
            next = withContext(Dispatchers.Default) { episodeAfter(services.library.episodesOf(item.showId).first(), item) }
        }
    }

    LaunchedEffect(item, navigator.videoStartMs) {
        val start = navigator.videoStartMs
        if (start != null) {
            video.play(item, start)
        } else {
            val resume = withContext(Dispatchers.Default) { VideoProgress.resumePoint(services.library.progress(item.id)) }
            if (resume == null) video.play(item, 0) else asking = resume
        }
    }
    DisposableEffect(Unit) { onDispose { video.close() } }
    // Controls fade after a few seconds of playing untouched.
    LaunchedEffect(controls, state.playing, lastTouch) {
        if (controls && state.playing) {
            delay(HIDE_AFTER_MS)
            controls = false
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        services.videoSurface?.invoke(video)
        Box(
            Modifier.fillMaxSize().pointerInput(item) {
                detectTapGestures(
                    onTap = { controls = !controls },
                    onDoubleTap = { at ->
                        val skip = if (at.x > size.width / 2) item.profile.skipForwardMs else -item.profile.skipBackMs
                        video.seekTo(video.state.value.positionMs + skip)
                        lastTouch++
                    },
                )
            },
        )
        if (state.buffering) CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
        AnimatedVisibility(controls && asking == null && !menu, enter = fadeIn(), exit = fadeOut()) {
            Controls(item, video, navigator, onTouch = { lastTouch++ }, onMenu = { menu = true })
        }
        val upNext = next
        val duration = state.durationMs ?: item.durationMs
        val nearEnd = state.ended || (duration != null && state.positionMs > 0 && duration - state.positionMs <= NEXT_EPISODE_MS)
        if (upNext != null && nearEnd && asking == null) {
            Button(
                onClick = { navigator.playVideo(upNext, 0) },
                modifier = Modifier.align(Alignment.BottomEnd).safeDrawingPadding().padding(bottom = 72.dp, end = Space.l),
            ) {
                Icon(Icons.Filled.SkipNext, contentDescription = null)
                Text("Next episode")
            }
        }
        if (menu) TrackMenu(item, video, onClose = { menu = false }, modifier = Modifier.align(Alignment.CenterEnd))
        state.error?.let {
            Text(
                it, color = Color.White, style = AppTheme.type.body,
                modifier = Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = 0.7f)).padding(Space.l),
            )
        }
        asking?.let { resume ->
            ResumePrompt(
                resume,
                onResume = {
                    asking = null
                    video.play(item, resume)
                },
                onStartOver = {
                    asking = null
                    video.play(item, 0)
                },
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}

@Composable
private fun ResumePrompt(resumeMs: Long, onResume: () -> Unit, onStartOver: () -> Unit, modifier: Modifier) {
    Column(
        modifier.background(Color.Black.copy(alpha = 0.8f)).padding(Space.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Button(onClick = onResume) { Text("Resume from ${formatTime(resumeMs)}") }
        OutlinedButton(onClick = onStartOver) { Text("Start over", color = Color.White) }
    }
}

@Composable
private fun Controls(item: Playable, video: VideoPlayback, navigator: Navigator, onTouch: () -> Unit, onMenu: () -> Unit) {
    val state by video.state.collectAsState()
    var dragging by remember { mutableStateOf<Float?>(null) }
    val duration = state.durationMs ?: item.durationMs
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(Space.s), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = navigator::back) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
            }
            Text(
                videoTitle(item), color = Color.White, style = AppTheme.type.section, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onMenu) {
                Icon(Icons.Filled.Subtitles, contentDescription = "Audio, subtitles and speed", tint = Color.White)
            }
        }
        Row(
            Modifier.align(Alignment.Center),
            horizontalArrangement = Arrangement.spacedBy(Space.xxl),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { video.seekTo(state.positionMs - item.profile.skipBackMs); onTouch() }) {
                Icon(Icons.Filled.Replay10, contentDescription = "Back 10 seconds", tint = Color.White, modifier = Modifier.size(36.dp))
            }
            IconButton(onClick = { video.playPause(); onTouch() }, modifier = Modifier.size(64.dp)) {
                Icon(
                    if (state.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (state.playing) "Pause" else "Play", tint = Color.White, modifier = Modifier.size(56.dp),
                )
            }
            IconButton(onClick = { video.seekTo(state.positionMs + item.profile.skipForwardMs); onTouch() }) {
                Icon(Icons.Filled.Forward10, contentDescription = "Ahead 10 seconds", tint = Color.White, modifier = Modifier.size(36.dp))
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = Space.l, vertical = Space.s)) {
            val fraction = dragging ?: duration?.takeIf { it > 0 }?.let { state.positionMs.toFloat() / it } ?: 0f
            Slider(
                value = fraction.coerceIn(0f, 1f),
                onValueChange = {
                    dragging = it
                    onTouch()
                },
                onValueChangeFinished = {
                    val d = duration
                    val f = dragging
                    if (d != null && f != null) video.seekTo((d * f).toLong())
                    dragging = null
                },
                colors = SliderDefaults.colors(thumbColor = AppTheme.colors.accent, activeTrackColor = AppTheme.colors.accent),
            )
            Row {
                val shown = dragging?.let { f -> duration?.let { (it * f).toLong() } } ?: state.positionMs
                Text(formatTime(shown), color = Color.White, style = AppTheme.type.caption)
                Box(Modifier.weight(1f))
                Text(formatTime(duration), color = Color.White, style = AppTheme.type.caption)
            }
        }
    }
}

/** Audio tracks, subtitles (embedded and sidecar files) and speeds, in a panel over the picture. */
@Composable
private fun TrackMenu(item: Playable, video: VideoPlayback, onClose: () -> Unit, modifier: Modifier) {
    val state by video.state.collectAsState()
    Column(
        modifier.fillMaxHeight().width(300.dp).background(Color.Black.copy(alpha = 0.85f)).safeDrawingPadding()
            .verticalScroll(rememberScrollState()).padding(Space.l),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Audio and subtitles", color = Color.White, style = AppTheme.type.section, modifier = Modifier.weight(1f))
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White) }
        }
        MenuSection("Audio")
        if (state.audioTracks.isEmpty()) MenuOption("Default", selected = true) {}
        state.audioTracks.forEach { t -> MenuOption(t.label, t.selected) { video.selectAudio(t.id) } }
        MenuSection("Subtitles")
        MenuOption("Off", state.subtitleTracks.none { it.selected }) { video.selectSubtitle(null) }
        state.subtitleTracks.forEach { t -> MenuOption(t.label, t.selected) { video.selectSubtitle(t.id) } }
        MenuSection("Speed")
        item.profile.speedChoices.forEach { s -> MenuOption(speedLabel(s), state.speed == s) { video.setSpeed(s) } }
    }
}

@Composable
private fun MenuSection(title: String) {
    Text(title, color = Color.White.copy(alpha = 0.7f), style = AppTheme.type.label, modifier = Modifier.padding(top = Space.l, bottom = Space.xs))
}

@Composable
private fun MenuOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(28.dp)) {
            if (selected) Icon(Icons.Filled.Check, contentDescription = "Selected", tint = AppTheme.colors.accent)
        }
        Text(label, color = Color.White, style = AppTheme.type.body)
    }
}

// "1×", "0.75×", "1.5×".
private fun speedLabel(speed: Float): String {
    val text = if (speed % 1f == 0f) speed.toInt().toString() else speed.toString()
    return "$text×"
}

private fun videoTitle(item: Playable) = when (item) {
    is Episode -> listOfNotNull(item.showTitle, item.code(), item.title).joinToString(" · ")
    else -> item.title
}

private const val HIDE_AFTER_MS = 3_500L

// Next episode shows in a local episode's last 30 s; F32 adds the countdown.
private const val NEXT_EPISODE_MS = 30_000L
