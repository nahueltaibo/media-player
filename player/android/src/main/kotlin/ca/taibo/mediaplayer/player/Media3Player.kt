package ca.taibo.mediaplayer.player

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player as Media3
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.playback.BookTimeline
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.QueueSnapshot
import ca.taibo.mediaplayer.playback.QueueEntry
import ca.taibo.mediaplayer.playback.RepeatMode
import ca.taibo.mediaplayer.playback.skipInBook
import ca.taibo.mediaplayer.streaming.PlaySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The app's [Player], driving [PlaybackService] through a Media3 controller. */
class Media3Player(context: Context, private val queueItems: QueueItems) : Player {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _state = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = _state.asStateFlow()
    override val available = true

    private var controller: MediaController? = null
    private val pending = mutableListOf<(MediaController) -> Unit>()
    private var ticker: Job? = null
    private var error: String? = null

    // An item asked to play that had no source: shown as the queue, with its error, until something else plays.
    // The message lives here: clearing the controller's items clears [error] on the transition.
    private var unplayable: Pair<QueueEntry, String>? = null

    init {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        scope.launch {
            val c = MediaController.Builder(context, token)
                .setListener(object : MediaController.Listener {
                    override fun onExtrasChanged(controller: MediaController, extras: Bundle) = refresh()
                })
                .buildAsync().await()
            controller = c
            c.addListener(object : Media3.Listener {
                override fun onEvents(player: Media3, events: Media3.Events) = refresh()

                override fun onPlayerError(e: PlaybackException) {
                    error = e.errorCodeName
                    refresh()
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    error = null
                }
            })
            pending.forEach { it(c) }
            pending.clear()
            refresh()
        }
    }

    // A MediaController throws when used off the main thread, and casting calls in from IO.
    private fun withController(block: (MediaController) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            scope.launch { withController(block) }
            return
        }
        controller?.let(block) ?: pending.add(block)
    }

    override fun playAll(tracks: List<Track>, start: Int, shuffle: Boolean) {
        if (tracks.isEmpty()) return
        scope.launch {
            val items = items(tracks)
            if (items.isEmpty()) return@launch
            val wanted = tracks.getOrNull(start)?.id
            // Tracks without a source are left out, so the asked one may sit earlier in items.
            val at = items.indexOfFirst { queueItems.entry(it.mediaId)?.item?.id == wanted }.coerceAtLeast(0)
            withController { c ->
                c.shuffleModeEnabled = shuffle
                val first = if (shuffle && start == 0) items.indices.random() else at
                c.setMediaItems(items, first, 0)
                c.prepare()
                c.play()
            }
        }
    }

    override fun restore(tracks: List<Track>, index: Int, positionMs: Long, shuffle: Boolean, repeat: RepeatMode) {
        scope.launch {
            val items = items(tracks)
            withController { c ->
                // A running service still has its queue; only a fresh one needs the saved copy.
                if (c.mediaItemCount > 0 || items.isEmpty()) return@withController
                c.setMediaItems(items, index.coerceIn(items.indices), positionMs)
                c.shuffleModeEnabled = shuffle
                setRepeat(repeat)
                c.prepare()
            }
        }
    }

    override fun playPause() = withController { c ->
        if (c.playbackState == Media3.STATE_IDLE) c.prepare()
        // An item that played to its end starts again, as an ended episode stops there.
        if (c.playbackState == Media3.STATE_ENDED) c.seekTo(c.currentMediaItemIndex, 0)
        if (c.isPlaying) c.pause() else c.play()
    }

    override fun next() = withController { it.seekToNext() }

    override fun previous() = withController { it.seekToPrevious() }

    override fun seekTo(positionMs: Long) = withController { it.seekTo(positionMs) }

    override fun skipTo(entry: QueueEntry) = withController { c ->
        windowOf(c, entry)?.let { c.seekTo(it, 0) }
        c.play()
    }

    override fun setShuffle(on: Boolean) = withController { it.shuffleModeEnabled = on }

    override fun setRepeat(mode: RepeatMode) = withController {
        it.repeatMode = when (mode) {
            RepeatMode.Off -> Media3.REPEAT_MODE_OFF
            RepeatMode.All -> Media3.REPEAT_MODE_ALL
            RepeatMode.One -> Media3.REPEAT_MODE_ONE
        }
    }

    override fun playNext(tracks: List<Track>) = insert(tracks, next = true)

    override fun addToQueue(tracks: List<Track>) = insert(tracks, next = false)

    private fun insert(tracks: List<Track>, next: Boolean) {
        scope.launch {
            val items = items(tracks)
            withController { c ->
                if (c.mediaItemCount == 0) {
                    c.setMediaItems(items)
                    c.prepare()
                    c.play()
                } else {
                    val at = if (next) c.currentMediaItemIndex + 1 else c.mediaItemCount
                    c.addMediaItems(at, items)
                }
            }
        }
    }

    override fun move(entry: QueueEntry, to: Int) = withController { c ->
        if (c.shuffleModeEnabled) return@withController
        val from = windowOf(c, entry) ?: return@withController
        c.moveMediaItem(from, to.coerceIn(0, c.mediaItemCount - 1))
    }

    override fun remove(entry: QueueEntry) = withController { c ->
        windowOf(c, entry)?.let(c::removeMediaItem)
        queueItems.forget(entry.key.toString())
    }

    override fun reload() {
        scope.launch {
            val c = controller ?: return@launch
            val old = c.currentMediaItem ?: return@launch
            val entry = queueItems.entry(old.mediaId) ?: return@launch
            val uri = withContext(Dispatchers.IO) { queueItems.uri(entry.item) } ?: return@launch
            val index = c.currentMediaItemIndex
            val position = c.currentPosition
            error = null
            c.replaceMediaItem(index, old.buildUpon().setUri(uri).build())
            c.seekTo(index, position)
            c.prepare()
            c.play()
        }
    }

    override fun take(snapshot: QueueSnapshot, play: Boolean) {
        scope.launch {
            val items = items(snapshot.tracks)
            if (items.isEmpty()) return@launch
            val at = items.indexOfFirst { queueItems.entry(it.mediaId)?.track == snapshot.tracks.getOrNull(snapshot.index) }
            withController { c ->
                // Media3 would draw a new shuffle order, so the snapshot's order is kept unshuffled.
                c.shuffleModeEnabled = false
                c.setMediaItems(items, at.coerceAtLeast(0), snapshot.positionMs)
                setRepeat(snapshot.repeat)
                c.prepare()
                if (play) c.play() else c.pause()
            }
        }
    }

    override fun stop() = withController { c ->
        unplayable = null
        c.stop()
        c.clearMediaItems()
        queueItems.clear()
        refresh()
    }

    override fun play(item: Playable, startMs: Long, speed: Float) {
        scope.launch {
            // The service applies the speed, speech attributes and skip buttons as the item starts.
            val items = withContext(Dispatchers.IO) { queueItems.items(listOf(item), speed = speed) }
            if (items.isEmpty()) {
                unplayable = QueueEntry(-1, item) to "This episode can't play now"
                withController { c ->
                    // What played before stops: the episode was asked for instead.
                    c.stop()
                    c.clearMediaItems()
                    refresh()
                }
                showUnplayable()
                return@launch
            }
            withController { c ->
                c.shuffleModeEnabled = false
                c.repeatMode = Media3.REPEAT_MODE_OFF
                c.setMediaItems(items, 0, startMs.coerceAtLeast(0))
                c.prepare()
                c.play()
            }
        }
    }

    override fun playParts(parts: List<BookPart>, startMs: Long, speed: Float) {
        if (parts.isEmpty()) return
        scope.launch {
            // Lazy, so a part streamed from a torrent resolves only as it opens.
            val items = withContext(Dispatchers.IO) { queueItems.items(parts, lazy = true, speed = speed) }
            // A missing part would shift every later chapter, so the book doesn't start at all.
            if (items.size != parts.size) {
                items.forEach { queueItems.forget(it.mediaId) }
                unplayable = QueueEntry(-1, parts.first()) to "This book can't play now"
                withController { c ->
                    c.stop()
                    c.clearMediaItems()
                    refresh()
                }
                showUnplayable()
                return@launch
            }
            val at = BookTimeline(parts.map { it.durationMs ?: 0 }, emptyList()).locate(startMs)
            withController { c ->
                c.shuffleModeEnabled = false
                c.repeatMode = Media3.REPEAT_MODE_OFF
                c.setMediaItems(items, at.part, at.offsetMs)
                c.prepare()
                c.play()
            }
        }
    }

    // One seek to a window and position keeps play or pause, where skipTo then seekTo would race.
    override fun seekToEntry(entry: QueueEntry, positionMs: Long) = withController { c ->
        windowOf(c, entry)?.let { c.seekTo(it, positionMs.coerceAtLeast(0)) }
    }

    // ExoPlayer has it, but a MediaController doesn't, so the service sets it on a command.
    override fun pauseAtEndOfItem(on: Boolean) = withController { c ->
        c.sendCustomCommand(SessionCommand(COMMAND_PAUSE_AT_END, Bundle.EMPTY), Bundle().apply { putBoolean(EXTRA_PAUSE_AT_END, on) })
    }

    // From the controller's own position: the state's ticks may be half a second behind.
    override fun skip(deltaMs: Long) = withController { c ->
        val parts = (0 until c.mediaItemCount).map { queueItems.entry(c.getMediaItemAt(it).mediaId)?.item as? BookPart }
        if (parts.isNotEmpty() && parts.all { it != null }) {
            val to = skipInBook(parts.filterNotNull(), c.currentMediaItemIndex, c.currentPosition, deltaMs)
            c.seekTo(to.part, to.offsetMs)
            return@withController
        }
        val target = (c.currentPosition + deltaMs).coerceAtLeast(0)
        val duration = c.duration.takeIf { it != C.TIME_UNSET }
        c.seekTo(duration?.let { target.coerceAtMost(it) } ?: target)
    }

    override fun setSpeed(speed: Float) = withController { c ->
        c.currentMediaItem?.let { queueItems.setSpeed(it.mediaId, speed) }
        c.setPlaybackSpeed(speed)
    }

    override fun setSkipSilence(on: Boolean) = withController { c ->
        c.sendCustomCommand(SessionCommand(COMMAND_SKIP_SILENCE, Bundle.EMPTY), Bundle().apply { putBoolean(EXTRA_SKIP_SILENCE, on) })
    }

    override val speedSupported = true

    override val skipSilenceSupported = true

    private suspend fun items(tracks: List<Track>): List<MediaItem> =
        withContext(Dispatchers.IO) { queueItems.items(tracks) }

    private fun windowOf(c: MediaController, entry: QueueEntry): Int? =
        (0 until c.mediaItemCount).firstOrNull { c.getMediaItemAt(it).mediaId == entry.key.toString() }

    // Rebuilds the state in playing order, which differs from the item order while shuffling.
    private fun refresh() {
        val c = controller ?: return
        val timeline = c.currentTimeline
        val order = mutableListOf<Int>()
        if (!timeline.isEmpty) {
            var i = timeline.getFirstWindowIndex(c.shuffleModeEnabled)
            while (i != C.INDEX_UNSET && order.size < timeline.windowCount) {
                order += i
                i = timeline.getNextWindowIndex(i, Media3.REPEAT_MODE_OFF, c.shuffleModeEnabled)
            }
        }
        if (c.mediaItemCount > 0) {
            unplayable = null
        } else if (unplayable != null) {
            showUnplayable()
            return
        }
        val queue = order.mapNotNull { queueItems.entry(c.getMediaItemAt(it).mediaId) }
        val current = c.currentMediaItem?.mediaId
        _state.value = PlayerState(
            queue = queue,
            index = queue.indexOfFirst { it.key.toString() == current },
            playing = c.isPlaying,
            positionMs = c.currentPosition.coerceAtLeast(0),
            durationMs = c.duration.takeIf { it != C.TIME_UNSET },
            shuffle = c.shuffleModeEnabled,
            repeat = when (c.repeatMode) {
                Media3.REPEAT_MODE_ALL -> RepeatMode.All
                Media3.REPEAT_MODE_ONE -> RepeatMode.One
                else -> RepeatMode.Off
            },
            // The service knows why an episode failed; Media3 passes only an error code across.
            error = if (c.sessionExtras.getBoolean(EXTRA_INSECURE)) PlaySource.INSECURE_MESSAGE else error,
            buffering = c.playbackState == Media3.STATE_BUFFERING && c.playWhenReady,
            speed = c.playbackParameters.speed,
            skipSilence = c.sessionExtras.getBoolean(EXTRA_SKIP_SILENCE),
            ended = c.playbackState == Media3.STATE_ENDED,
        )
        if (c.isPlaying) startTicker() else ticker?.cancel()
    }

    private fun showUnplayable() {
        val (entry, message) = unplayable ?: return
        _state.value = PlayerState(listOf(entry), 0, error = message)
        ticker?.cancel()
    }

    // Media3 reports position only on request, so poll it while playing.
    private fun startTicker() {
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            while (isActive) {
                delay(500)
                controller?.let { _state.value = _state.value.copy(positionMs = it.currentPosition.coerceAtLeast(0)) }
            }
        }
    }
}
