package ca.taibo.mediaplayer.ui.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FitScreen
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.cast.VideoCastState
import ca.taibo.mediaplayer.engine.SubtitleHit
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.PlaybackProfile
import ca.taibo.mediaplayer.model.profile
import ca.taibo.mediaplayer.playback.AutoplayNext
import ca.taibo.mediaplayer.playback.PrefetchTrigger
import ca.taibo.mediaplayer.playback.UpNext
import ca.taibo.mediaplayer.playback.UpNextCountdown
import ca.taibo.mediaplayer.playback.VideoPlayback
import ca.taibo.mediaplayer.playback.code
import ca.taibo.mediaplayer.engine.SubtitleTiming
import ca.taibo.mediaplayer.video.OnlineSubtitles
import ca.taibo.mediaplayer.video.SubtitleSyncStatus
import ca.taibo.mediaplayer.video.SubtitleSyncer
import ca.taibo.mediaplayer.video.TimingFix
import ca.taibo.mediaplayer.video.syncable
import ca.taibo.mediaplayer.video.timingMessage
import ca.taibo.mediaplayer.video.NextEpisodes
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.focusRing
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The full-screen player for [Navigator.video]. Tap shows the controls, double-tap on either half
 * skips back or ahead.
 *
 * With a TV remote, OK or up and down show the controls with Play focused, left and right skip,
 * and Back hides the controls or closes the menu before it leaves the video. The remote's media
 * keys work whether the controls show or not.
 */
@Composable
fun VideoScreen(services: AppServices, navigator: Navigator) {
    val video = services.video?.playback ?: return
    val item = navigator.video ?: return
    val state by video.state.collectAsState()
    var controls by remember { mutableStateOf(true) }
    var lastTouch by remember { mutableStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    // The controls show because of a key, so focus goes to them and Back hides them.
    var byKey by remember { mutableStateOf(false) }
    val screenFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    val menuFocus = remember { FocusRequester() }
    val episodes = services.video?.nextEpisodes ?: remember(services) { NextEpisodes(services.library, today = { services.now() / DAY_MS }) }
    var next by remember(item) { mutableStateOf<Episode?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(item) {
        if (item is Episode) next = withContext(Dispatchers.IO) { episodes.after(item) }
    }
    // Past 80 % the next episode finds its source and fetches its start, so it starts at once.
    val prefetch = remember(item) { PrefetchTrigger() }
    LaunchedEffect(item, next) {
        val upcoming = next ?: return@LaunchedEffect
        video.state.first { it.item?.id == item.id && prefetch.passed(item, it.positionMs, it.durationMs ?: item.durationMs) }
        // A failure here may pass; Play now or the countdown's end tries again.
        withContext(Dispatchers.IO) { episodes.prefetch(upcoming) }
    }
    var starting by remember(item) { mutableStateOf(false) }
    var nextMissing by remember(item) { mutableStateOf(false) }
    val countdown = remember(item) { UpNextCountdown() }
    // [due] is the countdown generation that ran out; a Cancel or seek back while the source is found voids it.
    fun playNext(episode: Episode, due: Int? = null) {
        fun void() = due != null && (countdown.cancelled || countdown.generation != due)
        if (starting || void()) return
        starting = true
        scope.launch {
            val plays = try {
                withContext(Dispatchers.IO) { episodes.prepare(episode) }
            } finally {
                starting = false
            }
            if (void()) return@launch
            if (plays) navigator.playVideo(episode, 0) else nextMissing = true
        }
    }
    // The card follows the player's clock: polled, as the player reports its position only so often.
    val autoplay = remember(services) { AutoplayNext(services.library) }
    var autoplayOn by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(autoplay) { autoplayOn = withContext(Dispatchers.IO) { autoplay.get() } }
    var upNext by remember(item) { mutableStateOf<UpNext>(UpNext.Hidden) }
    LaunchedEffect(countdown, next, autoplayOn, nextMissing) {
        val on = autoplayOn ?: return@LaunchedEffect
        while (true) {
            upNext = countdown.update(item, next != null && !nextMissing, on, video.state.value, services.now())
            delay(COUNTDOWN_TICK_MS)
        }
    }
    LaunchedEffect(upNext) {
        if (upNext == UpNext.Due) next?.let { playNext(it, due = countdown.generation) }
    }

    LaunchedEffect(item, navigator.videoStartMs) { video.play(item, navigator.videoStartMs) }
    val fullscreen = services.videoUi?.fullscreen
    val sync = services.video?.sync
    DisposableEffect(Unit) {
        onDispose {
            fullscreen?.exit()
            sync?.stop()
            video.close()
            // The screen's own scope is gone by now.
            services.background.launch(Dispatchers.IO) { episodes.release() }
        }
    }
    // The device picker lives here, not in the controls, so it stays open when they fade.
    var picker by remember { mutableStateOf(false) }
    // Controls fade a few seconds after the last touch, once the video plays.
    LaunchedEffect(controls, menu, picker, lastTouch, byKey) {
        if (controls && !menu && !picker) {
            // A remote moves one step at a time, so its controls stay up longer.
            delay(if (byKey) KEY_HIDE_AFTER_MS else HIDE_AFTER_MS)
            video.state.first { it.playing }
            controls = false
            byKey = false
        }
    }
    // Focus follows what shows: Play, the menu, or the screen itself, which then takes the remote's keys.
    LaunchedEffect(controls, menu, byKey) {
        withFrameNanos { }
        runCatching {
            when {
                menu && byKey -> menuFocus.requestFocus()
                controls && byKey -> playFocus.requestFocus()
                !menu -> screenFocus.requestFocus()
            }
        }
    }
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = menu || (controls && byKey),
        onBackCompleted = {
            if (menu) {
                menu = false
            } else {
                controls = false
                byKey = false
            }
        },
    )
    fun skip(forward: Boolean) {
        video.seekTo(video.state.value.positionMs + if (forward) item.profile.skipForwardMs else -item.profile.skipBackMs)
    }
    fun onKey(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        val playing = video.state.value.playing
        when (event.key) {
            Key.MediaPlayPause -> video.playPause()
            Key.MediaPlay -> if (!playing) video.playPause()
            Key.MediaPause -> if (playing) video.playPause()
            Key.MediaFastForward -> skip(forward = true)
            Key.MediaRewind -> skip(forward = false)
            else -> {
                // With the controls up, keys move between them.
                if (controls || menu) return false
                when (event.key) {
                    Key.DirectionLeft -> skip(forward = false)
                    Key.DirectionRight -> skip(forward = true)
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.DirectionUp, Key.DirectionDown -> Unit
                    else -> return false
                }
                controls = true
                byKey = true
            }
        }
        lastTouch++
        return true
    }

    // Taps land on the controls first; only those they leave unconsumed toggle or skip.
    Box(
        Modifier.fillMaxSize().background(Color.Black).pointerInput(item) {
            detectTapGestures(
                onTap = {
                    if (menu) menu = false else controls = !controls
                    byKey = false
                    lastTouch++
                },
                onDoubleTap = { at ->
                    // A desktop's double-click toggles full screen, as in its other players.
                    if (fullscreen != null) {
                        fullscreen.toggle()
                    } else {
                        val skip = if (at.x > size.width / 2) item.profile.skipForwardMs else -item.profile.skipBackMs
                        video.seekTo(video.state.value.positionMs + skip)
                    }
                    lastTouch++
                },
            )
        }.pointerInput(Unit) {
            // A mouse moving over the video shows the controls; a finger only by tapping. Compose
            // also sends a move when what's under a still pointer changes, as when the controls fade,
            // so only a move to another spot counts.
            awaitPointerEventScope {
                var last: Offset? = null
                while (true) {
                    val event = awaitPointerEvent()
                    val mouse = event.changes.firstOrNull { it.type == PointerType.Mouse } ?: continue
                    val moved = last?.let { (mouse.position - it).getDistance() > MOUSE_SLOP_PX } ?: false
                    last = mouse.position
                    if (event.type == PointerEventType.Move && moved) {
                        controls = true
                        lastTouch++
                    }
                }
            }
        }.focusRequester(screenFocus).onPreviewKeyEvent {
            // Any key keeps the controls up, as a touch does.
            if (it.type == KeyEventType.KeyDown) lastTouch++
            false
        }.onKeyEvent(::onKey).focusable().then(
            // The mouse pointer goes with the controls, as in other players.
            services.videoUi?.hiddenPointer?.takeIf { !controls && !menu }?.let { Modifier.pointerHoverIcon(it) } ?: Modifier,
        ),
    ) {
        services.videoUi?.surface?.invoke(video)
        val castState = services.casting.videoCast.collectAsState().value
        val castingTo = state.castingTo
        val connecting = (castState as? VideoCastState.Connecting)?.device?.name
        if (castingTo != null || connecting != null) {
            // The picture is on the TV; here only where it plays.
            Column(
                Modifier.align(Alignment.Center).padding(Space.l),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.m),
            ) {
                Icon(Icons.Filled.CastConnected, contentDescription = null, tint = Color.White, modifier = Modifier.size(56.dp))
                Text(
                    if (castingTo != null) "Playing on $castingTo" else "Connecting to $connecting…",
                    color = Color.White, style = AppTheme.type.section, textAlign = TextAlign.Center,
                )
                if (castingTo != null && state.buffering) CircularProgressIndicator(Modifier.size(24.dp), color = Color.White, strokeWidth = 2.dp)
            }
        } else if (state.buffering) {
            CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
        }
        val castVideo = services.videoUi?.castTo
        val castButton: (@Composable () -> Unit)? = castVideo?.let {
            {
                CastIcon(services.casting, forVideo = true, tint = Color.White) {
                    picker = true
                    lastTouch++
                }
            }
        }
        AnimatedVisibility(controls && !menu, enter = fadeIn(), exit = fadeOut()) {
            Controls(item, video, navigator, castButton, fullscreen, services.videoUi?.zoom, playFocus, onTouch = { lastTouch++ }, onMenu = {
                menu = true
                lastTouch++
            })
        }
        val upcoming = next
        when (val shown = upNext) {
            is UpNext.Counting, UpNext.Due -> if (upcoming != null) {
                NextEpisodeCard(
                    upcoming, secondsLeft = (shown as? UpNext.Counting)?.secondsLeft ?: 0, starting = starting,
                    onPlay = { playNext(upcoming) },
                    onCancel = {
                        countdown.cancel()
                        upNext = UpNext.Button
                    },
                    modifier = Modifier.align(Alignment.BottomEnd).safeDrawingPadding().padding(bottom = 72.dp, end = Space.l),
                )
            }
            UpNext.Button -> if (upcoming != null) {
                Button(
                    onClick = { playNext(upcoming) },
                    modifier = Modifier.align(Alignment.BottomEnd).safeDrawingPadding().padding(bottom = 72.dp, end = Space.l).focusRing(),
                ) {
                    Icon(Icons.Filled.SkipNext, contentDescription = null)
                    Text("Next episode")
                }
            }
            UpNext.Hidden -> Unit
        }
        if (nextMissing) {
            Text(
                "The next episode can't be found.", color = Color.White, style = AppTheme.type.body,
                modifier = Modifier.align(Alignment.BottomEnd).safeDrawingPadding().padding(bottom = 72.dp, end = Space.l)
                    .background(Color.Black.copy(alpha = 0.7f)).padding(Space.m),
            )
        }
        if (picker && castVideo != null) CastSheet(services.casting, castVideo, onDismiss = { picker = false })
        // A sync runs beside the video; only a small badge says how it goes. The open menu says it itself.
        if (sync != null && state.castingTo == null && !menu) {
            SyncBadge(
                item, sync,
                Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(top = if (controls) 64.dp else Space.l, end = Space.l),
            )
        }
        if (menu) {
            TrackMenu(
                item, video, services.video?.subtitles, sync, menuFocus, onClose = { menu = false },
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
        state.error?.let {
            Column(
                Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = 0.7f)).padding(Space.l),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Space.m),
            ) {
                Text(it, color = Color.White, style = AppTheme.type.body, textAlign = TextAlign.Center)
                if (state.canRetry) {
                    Button(modifier = Modifier.focusRing(), onClick = { video.play(item, state.positionMs) }) { Text("Retry") }
                }
            }
        }
        // Passing messages, such as why a cast came back to the phone.
        (state.notice ?: WAITING_FOR_SPACE.takeIf { waitingForSpace(services) && state.buffering })?.let {
            Text(
                it, color = Color.White, style = AppTheme.type.body, textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(top = 64.dp, start = Space.l, end = Space.l)
                    .clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.8f)).padding(Space.m),
            )
        }
    }
}

/** The next episode's still, title and countdown, with Play now and Cancel. */
@Composable
private fun NextEpisodeCard(
    episode: Episode,
    secondsLeft: Int,
    starting: Boolean,
    onPlay: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier,
) {
    Column(
        modifier.width(340.dp).clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.85f))
            .pointerInput(Unit) { detectTapGestures { } }.padding(Space.m),
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(128.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp))) {
                Artwork(episode.backdropUrl ?: episode.artworkUrl, Modifier.fillMaxSize(), placeholder = Icons.Filled.Tv)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    if (starting) "Starting…" else "Next episode in $secondsLeft",
                    color = Color.White.copy(alpha = 0.7f), style = AppTheme.type.caption,
                )
                Text(
                    "${episode.code()} · ${episode.title}", color = Color.White, style = AppTheme.type.body,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        LinearProgressIndicator(
            progress = { 1f - secondsLeft.toFloat() / PlaybackProfile.COUNTDOWN_SECONDS },
            modifier = Modifier.fillMaxWidth(),
            color = AppTheme.colors.accent,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.CenterVertically) {
            Button(modifier = Modifier.focusRing(), onClick = onPlay, enabled = !starting) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null)
                Text("Play now")
            }
            TextButton(onClick = onCancel) { Text("Cancel", color = Color.White) }
        }
    }
}

@Composable
private fun Controls(
    item: Playable,
    video: VideoPlayback,
    navigator: Navigator,
    castButton: (@Composable () -> Unit)?,
    fullscreen: FullscreenControl?,
    zoom: ZoomControl?,
    playFocus: FocusRequester,
    onTouch: () -> Unit,
    onMenu: () -> Unit,
) {
    val state by video.state.collectAsState()
    val focusManager = LocalFocusManager.current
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
            castButton?.invoke()
            zoom?.let { z ->
                val fill by z.fill.collectAsState()
                IconButton(onClick = { z.toggle(); onTouch() }) {
                    Icon(
                        if (fill) Icons.Filled.FitScreen else Icons.Filled.ZoomOutMap,
                        contentDescription = if (fill) "Fit to screen" else "Fill screen", tint = Color.White,
                    )
                }
            }
            fullscreen?.let { f ->
                val on by f.on.collectAsState()
                IconButton(onClick = { f.toggle(); onTouch() }) {
                    Icon(
                        if (on) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                        contentDescription = if (on) "Exit full screen" else "Full screen", tint = Color.White,
                    )
                }
            }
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
            IconButton(onClick = { video.playPause(); onTouch() }, modifier = Modifier.size(64.dp).focusRequester(playFocus)) {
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
                // The slider takes up and down to step its value; up leaves it for the buttons, as a remote needs.
                modifier = Modifier.onPreviewKeyEvent {
                    if (it.key != Key.DirectionUp) return@onPreviewKeyEvent false
                    if (it.type == KeyEventType.KeyDown) focusManager.moveFocus(FocusDirection.Up)
                    true
                },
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

/** Audio tracks, subtitles (embedded, sidecar files and downloaded) and speeds, in a panel over the picture. */
@Composable
private fun TrackMenu(
    item: Playable,
    video: VideoPlayback,
    online: OnlineSubtitles?,
    sync: SubtitleSyncer?,
    focus: FocusRequester,
    onClose: () -> Unit,
    modifier: Modifier,
) {
    val state by video.state.collectAsState()
    Column(
        modifier.fillMaxHeight().width(300.dp).background(Color.Black.copy(alpha = 0.85f))
            .pointerInput(Unit) { detectTapGestures { } }.safeDrawingPadding()
            .verticalScroll(rememberScrollState()).padding(Space.l),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Audio and subtitles", color = Color.White, style = AppTheme.type.section, modifier = Modifier.weight(1f))
            IconButton(onClick = onClose, modifier = Modifier.focusRequester(focus)) {
                Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White)
            }
        }
        MenuSection("Audio")
        if (state.audioTracks.isEmpty()) MenuOption("Default", selected = true) {}
        state.audioTracks.forEach { t -> MenuOption(t.label, t.selected, t.note) { video.selectAudio(t.id) } }
        MenuSection("Subtitles")
        MenuOption("Off", state.subtitleTracks.none { it.selected }) { video.selectSubtitle(null) }
        state.subtitleTracks.forEach { t -> MenuOption(t.label, t.selected, t.note) { video.selectSubtitle(t.id) } }
        val shownFile = state.subtitleTracks.firstOrNull { it.selected }?.path?.takeIf(::syncable)
        val delay = video.subtitleDelaySupported && state.subtitleTracks.any { it.selected }
        val syncs = sync != null && shownFile != null
        if (state.castingTo == null && (delay || syncs)) {
            MenuSection("Subtitle timing")
            if (sync != null && shownFile != null) {
                SyncOption(item, sync, shownFile) {
                    sync.sync(item.id, shownFile, state.durationMs ?: item.durationMs)
                    // It runs in the background; the menu gets out of the way of the video.
                    onClose()
                }
            }
            if (delay) SubtitleTiming(state.subtitleDelayMs, video::setSubtitleDelay)
        }
        online?.let { SearchOnline(item, it, video, sync) }
        MenuSection("Speed")
        val castingTo = state.castingTo
        if (castingTo != null) {
            // Cast devices play at normal speed only.
            MenuOption(speedLabel(1f), selected = true, note = "$castingTo plays at normal speed", enabled = false) {}
        } else {
            item.profile.speedChoices.forEach { s -> MenuOption(speedLabel(s), state.speed == s) { video.setSpeed(s) } }
        }
    }
}

/** Moves the shown subtitle earlier or later, for one that runs ahead of or behind the voices. */
@Composable
private fun SubtitleTiming(delayMs: Long, set: (Long) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { set(delayMs - SUBTITLE_STEP_MS) }) { Text("− Earlier", color = Color.White, style = AppTheme.type.body) }
        Text(
            subtitleDelayLabel(delayMs), color = Color.White, style = AppTheme.type.caption, textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = { set(delayMs + SUBTITLE_STEP_MS) }) { Text("Later +", color = Color.White, style = AppTheme.type.body) }
    }
    if (delayMs != 0L) MenuOption("Reset timing", selected = false) { set(0) }
}

/** "Sync to voices" for the shown subtitle file, or what syncing it found. */
@Composable
private fun SyncOption(item: Playable, sync: SubtitleSyncer, path: String, onSync: () -> Unit) {
    val status by sync.status.collectAsState()
    val running = status?.takeIf { it.id == item.id && it.path == path && !it.done }
    val earlier = remember(path, status?.done) { sync.synced(path) }
    when {
        running != null -> MenuOption(
            "Syncing to voices…", selected = false, note = "${(running.progress * 100).toInt()} % · the video keeps playing", enabled = false,
        ) {}
        earlier != null -> MenuOption(
            if (fits(earlier)) "Synced to voices" else "Timing doesn't match", selected = false, note = syncSummary(earlier), enabled = false,
        ) {}
        else -> MenuOption("Sync to voices", selected = false, note = "Matches this subtitle to the dialogue") { onSync() }
    }
}

private fun fits(fix: TimingFix): Boolean = fix.timing == SubtitleTiming.InSync || fix.fixed

/** What a sync found, in a line. */
private fun syncSummary(fix: TimingFix?): String = timingMessage(fix)
    ?: if (fix?.timing == SubtitleTiming.Fixable) "Its timing is off, but the fixed file couldn't be saved." else "Its timing couldn't be checked."

/**
 * A small badge in the corner while a subtitle syncs: a ring around a subtitles icon that fills as
 * it goes, then a check that fades, or a warning that says why when tapped.
 */
@Composable
private fun SyncBadge(item: Playable, sync: SubtitleSyncer, modifier: Modifier) {
    val status = sync.status.collectAsState().value?.takeIf { it.id == item.id }
    // The last one stays drawn while it fades out.
    var last by remember { mutableStateOf<SubtitleSyncStatus?>(null) }
    if (status != null) last = status
    var explain by remember(status?.path, status?.done) { mutableStateOf(false) }
    LaunchedEffect(status?.path, status?.done, explain) {
        if (status?.done != true) return@LaunchedEffect
        delay(if (status.fits) SYNC_CHECK_MS else if (explain) SYNC_EXPLAIN_MS else SYNC_WARNING_MS)
        sync.dismiss()
    }
    AnimatedVisibility(status != null, modifier, enter = fadeIn(), exit = fadeOut()) {
        val shown = status ?: last ?: return@AnimatedVisibility
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            if (explain) {
                Text(
                    syncSummary(shown.fix), color = Color.White, style = AppTheme.type.caption,
                    modifier = Modifier.width(240.dp).clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.8f))
                        .clickable { sync.dismiss() }.padding(Space.m),
                )
            }
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.6f))
                    .then(if (shown.done && !shown.fits) Modifier.clickable { explain = !explain } else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    !shown.done -> {
                        CircularProgressIndicator(
                            progress = { shown.progress }, modifier = Modifier.size(36.dp), color = Color.White,
                            strokeWidth = 2.dp, trackColor = Color.White.copy(alpha = 0.25f),
                        )
                        Icon(Icons.Filled.Subtitles, contentDescription = "Syncing subtitles", tint = Color.White, modifier = Modifier.size(18.dp))
                    }
                    shown.fits -> Icon(Icons.Filled.Check, contentDescription = syncSummary(shown.fix), tint = AppTheme.colors.accent)
                    else -> Icon(Icons.Filled.Warning, contentDescription = syncSummary(shown.fix), tint = Color(0xFFFFC107))
                }
            }
        }
    }
}

/** How long the check shows after a sync that worked. */
private const val SYNC_CHECK_MS = 2_500L

/** How long a warning waits to be tapped, and its explanation to be read. */
private const val SYNC_WARNING_MS = 20_000L
private const val SYNC_EXPLAIN_MS = 12_000L

/** Each press moves subtitles this much; a tenth of a second is too fine to notice, half a second too coarse. */
private const val SUBTITLE_STEP_MS = 250L

/** "On time", or how far subtitles are moved, as "0.75 s later". */
internal fun subtitleDelayLabel(delayMs: Long): String {
    if (delayMs == 0L) return "On time"
    val seconds = kotlin.math.abs(delayMs) / 1000.0
    val text = ((seconds * 100).toLong() / 100.0).toString().trimEnd('0').trimEnd('.')
    return "$text s " + if (delayMs > 0) "later" else "earlier"
}

private sealed interface Online {
    data object Idle : Online

    data object Searching : Online

    data class Found(val hits: List<SubtitleHit>, val downloading: SubtitleHit? = null) : Online
}

/**
 * "Search online…": subtitles from OpenSubtitles, by this file's hash first. The one picked is
 * downloaded and shown. Problems, a spent quota among them, show as a line here, not a dialog.
 */
@Composable
private fun SearchOnline(item: Playable, subtitles: OnlineSubtitles, video: VideoPlayback, sync: SubtitleSyncer?) {
    var state by remember(item) { mutableStateOf<Online>(Online.Idle) }
    var message by remember(item) { mutableStateOf(subtitles.quotaOut) }
    val scope = rememberCoroutineScope()
    fun search() = scope.launch {
        state = Online.Searching
        message = null
        state = attempt { subtitles.search(item) }.fold(
            onSuccess = {
                if (it.isEmpty()) message = "OpenSubtitles has nothing for this video in your languages."
                Online.Found(it)
            },
            onFailure = {
                message = it.message ?: "The search didn't work."
                Online.Idle
            },
        )
    }
    fun download(found: Online.Found, hit: SubtitleHit) = scope.launch {
        state = found.copy(downloading = hit)
        message = null
        val done = attempt { subtitles.download(item, hit) }.getOrElse {
            message = it.message ?: "The download didn't work."
            state = found.copy(downloading = null)
            return@launch
        }
        val language = languageName(done.language)
        val shown = video.showSubtitle(done.path)
        val added = if (shown) "$language added." else "$language saved; it shows next time the video plays."
        val left = subtitles.quotaOut ?: if (done.remaining in 1..10) "${done.remaining} downloads left today." else null
        state = found.copy(downloading = null)
        // One made for this very file is in sync already; any other is synced in the background,
        // while it shows, and swapped for the fixed file if it was off.
        val checks = sync != null && !hit.hashMatch && syncable(done.path)
        val checking = "Its timing is being checked against the voices.".takeIf { checks }
        message = listOfNotNull(added, checking, left).joinToString(" ")
        if (sync == null || !checks) return@launch
        sync.sync(item.id, done.path, video.state.value.durationMs ?: item.durationMs)
        // Once it's done, the line says what it found; another download meanwhile takes over the line.
        val finished = sync.status.first { it == null || it.path != done.path || it.done }
        if (finished?.path == done.path && finished.done) message = listOfNotNull(added, syncSummary(finished.fix), left).joinToString(" ")
    }

    when (val s = state) {
        Online.Idle -> MenuOption("Search online…", selected = false) { search() }
        Online.Searching -> Row(Modifier.padding(vertical = Space.s), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
            Text("Searching OpenSubtitles…", color = Color.White, style = AppTheme.type.body, modifier = Modifier.padding(start = Space.s))
        }
        is Online.Found -> {
            if (s.hits.isNotEmpty()) MenuSection("Online")
            // Above the list, which can run long, so what a download did is in view.
            message?.let { OnlineMessage(it) }
            s.hits.forEach { hit -> OnlineHit(hit, downloading = s.downloading == hit, enabled = s.downloading == null) { download(s, hit) } }
        }
    }
    if (state !is Online.Found) message?.let { OnlineMessage(it) }
}

@Composable
private fun OnlineMessage(text: String) {
    Text(text, color = Color.White.copy(alpha = 0.8f), style = AppTheme.type.caption, modifier = Modifier.padding(vertical = Space.xs))
}

/** Runs [block] off the main thread; a failure comes back as a result, but cancellation still cancels. */
private suspend fun <T> attempt(block: () -> T): Result<T> = try {
    Result.success(withContext(Dispatchers.IO) { block() })
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}

@Composable
private fun OnlineHit(hit: SubtitleHit, downloading: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(28.dp)) {
            if (downloading) CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
        }
        Column {
            val notes = listOfNotNull(
                "in sync".takeIf { hit.hashMatch },
                "same release".takeIf { hit.sameRelease && !hit.hashMatch },
                "for the hard of hearing".takeIf { hit.hearingImpaired },
                "machine translated".takeIf { hit.machineTranslated },
            )
            Text((listOf(languageName(hit.language)) + notes).joinToString(" · "), color = Color.White, style = AppTheme.type.body)
            Text(
                "${hit.release} · ${hit.downloadCount} downloads", color = Color.White.copy(alpha = 0.7f),
                style = AppTheme.type.caption, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MenuSection(title: String) {
    Text(title, color = Color.White.copy(alpha = 0.7f), style = AppTheme.type.label, modifier = Modifier.padding(top = Space.l, bottom = Space.xs))
}

/** One choice in the track menu; [note] says why it does nothing now, as while casting. */
@Composable
private fun MenuOption(label: String, selected: Boolean, note: String? = null, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(28.dp)) {
            if (selected) Icon(Icons.Filled.Check, contentDescription = "Selected", tint = AppTheme.colors.accent)
        }
        Column {
            Text(label, color = if (note == null) Color.White else Color.White.copy(alpha = 0.6f), style = AppTheme.type.body)
            note?.let { Text(it, color = Color.White.copy(alpha = 0.6f), style = AppTheme.type.caption) }
        }
    }
}

private fun videoTitle(item: Playable) = when (item) {
    is Episode -> listOfNotNull(item.showTitle, item.code(), item.title).joinToString(" · ")
    else -> item.title
}

private const val HIDE_AFTER_MS = 3_500L
private const val KEY_HIDE_AFTER_MS = 8_000L

private const val MOUSE_SLOP_PX = 2f

private const val COUNTDOWN_TICK_MS = 250L

private const val DAY_MS = 86_400_000L
