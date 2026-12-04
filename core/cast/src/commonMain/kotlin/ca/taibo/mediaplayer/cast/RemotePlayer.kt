package ca.taibo.mediaplayer.cast

import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.QueueEntry
import ca.taibo.mediaplayer.playback.QueueSnapshot
import ca.taibo.mediaplayer.playback.RepeatMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A [Player] whose queue lives in the app while a device plays one track at a time. Devices
 * get each track's URL only when it starts, so a torrent is added only when its track plays.
 * Every change runs on one lane in [scope], whose dispatcher may block. [onGone] runs once
 * when the device stops answering or ends the session.
 */
class RemotePlayer(
    private val renderer: Renderer,
    private val publisher: MediaPublisher,
    private val scope: CoroutineScope,
    private val onGone: (String) -> Unit,
) : Player {
    private val lane = Mutex()
    private val _state = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = _state.asStateFlow()
    override val available = true

    private val _volume = MutableStateFlow<Float?>(null)
    val volume: StateFlow<Float?> = _volume.asStateFlow()

    private var nextKey = 1L
    private var unshuffled: List<QueueEntry> = emptyList()
    private var failures = 0
    private var gone = false
    private var lastState: RemoteState? = null
    private val poller: Job

    init {
        poller = scope.launch {
            while (isActive) {
                delay(POLL_MS)
                lane.withLock { poll() }
            }
        }
    }

    private fun change(block: suspend () -> Unit) {
        scope.launch {
            lane.withLock {
                if (!gone) runCatching { block() }.onFailure { failed(it) }
            }
        }
    }

    private fun entries(tracks: List<Track>) = tracks.map { QueueEntry(nextKey++, it) }

    override fun playAll(tracks: List<Track>, start: Int, shuffle: Boolean) = change {
        if (tracks.isEmpty()) return@change
        val queue = entries(tracks)
        unshuffled = queue
        val first = if (shuffle && start == 0) queue.indices.random() else start.coerceIn(queue.indices)
        val ordered = if (shuffle) listOf(queue[first]) + (queue - queue[first]).shuffled() else queue
        _state.value = _state.value.copy(queue = ordered, index = if (shuffle) 0 else first, shuffle = shuffle, error = null)
        load(0, play = true)
    }

    override fun restore(tracks: List<Track>, index: Int, positionMs: Long, shuffle: Boolean, repeat: RepeatMode) {
        if (_state.value.queue.isEmpty()) take(QueueSnapshot(tracks, index, positionMs, shuffle, repeat, playing = false), play = false)
    }

    override fun take(snapshot: QueueSnapshot, play: Boolean) = change {
        if (snapshot.tracks.isEmpty()) return@change
        val queue = entries(snapshot.tracks)
        unshuffled = queue
        _state.value = PlayerState(queue, snapshot.index.coerceIn(queue.indices), shuffle = snapshot.shuffle, repeat = snapshot.repeat)
        load(snapshot.positionMs, play)
    }

    override fun playPause() = change {
        val s = _state.value
        if (s.current == null) return@change
        if (s.playing || s.buffering) {
            renderer.pause()
            _state.value = s.copy(playing = false, buffering = false)
        } else {
            val ended = lastState == RemoteState.Ended || lastState == RemoteState.Idle
            if (ended) load(if (lastState == RemoteState.Idle) s.positionMs else 0, play = true) else renderer.play()
            _state.value = _state.value.copy(playing = true)
        }
    }

    override fun next() = change { advance(userAsked = true) }

    override fun previous() = change {
        val s = _state.value
        if (s.positionMs > RESTART_MS || s.index <= 0) {
            seek(0)
        } else {
            _state.value = s.copy(index = s.index - 1)
            load(0, play = true)
        }
    }

    override fun seekTo(positionMs: Long) = change { seek(positionMs) }

    override fun skipTo(entry: QueueEntry) = change {
        val i = _state.value.queue.indexOfFirst { it.key == entry.key }
        if (i < 0) return@change
        _state.value = _state.value.copy(index = i)
        load(0, play = true)
    }

    override fun setShuffle(on: Boolean) = change {
        val s = _state.value
        val current = s.current
        if (on == s.shuffle) return@change
        val queue = when {
            current == null -> s.queue
            on -> {
                unshuffled = s.queue
                s.queue.take(s.index + 1) + s.queue.drop(s.index + 1).shuffled()
            }
            else -> unshuffled.filter { it in s.queue } + s.queue.filter { it !in unshuffled }
        }
        _state.value = s.copy(queue = queue, index = queue.indexOf(current), shuffle = on)
    }

    override fun setRepeat(mode: RepeatMode) = change { _state.value = _state.value.copy(repeat = mode) }

    override fun playNext(tracks: List<Track>) = insert(tracks, next = true)

    override fun addToQueue(tracks: List<Track>) = insert(tracks, next = false)

    private fun insert(tracks: List<Track>, next: Boolean) = change {
        val s = _state.value
        if (s.current == null) {
            _state.value = s.copy(queue = entries(tracks), index = 0)
            unshuffled = _state.value.queue
            load(0, play = true)
            return@change
        }
        val queue = s.queue.toMutableList().apply { addAll(if (next) s.index + 1 else size, entries(tracks)) }
        _state.value = s.copy(queue = queue)
    }

    override fun move(entry: QueueEntry, to: Int) = change {
        val s = _state.value
        if (s.shuffle) return@change
        val from = s.queue.indexOfFirst { it.key == entry.key }
        if (from < 0) return@change
        val queue = s.queue.toMutableList().apply { add(to.coerceIn(0, size - 1), removeAt(from)) }
        _state.value = s.copy(queue = queue, index = queue.indexOf(s.current))
        unshuffled = queue
    }

    override fun remove(entry: QueueEntry) = change {
        val s = _state.value
        if (entry == s.current) return@change
        val queue = s.queue.filterNot { it.key == entry.key }
        _state.value = s.copy(queue = queue, index = queue.indexOf(s.current))
    }

    override fun reload() = change { load(_state.value.positionMs, play = true) }

    override fun stop() = change {
        renderer.pause()
        _state.value = PlayerState(shuffle = _state.value.shuffle, repeat = _state.value.repeat)
    }

    // Casting plays spoken items here, never on a device: Casting keeps them local.
    override fun play(item: Playable, startMs: Long, speed: Float) = Unit

    // Devices can't play spoken items; casting plays books on the phone instead.
    override fun playParts(parts: List<BookPart>, startMs: Long, speed: Float) = Unit

    override fun seekToEntry(entry: QueueEntry, positionMs: Long) = Unit

    // A device never holds book parts.
    override fun updatePartDuration(id: MediaId, durationMs: Long) = Unit

    override fun pauseAtEndOfItem(on: Boolean) = Unit

    override fun skip(deltaMs: Long) = change {
        val s = _state.value
        val target = (s.positionMs + deltaMs).coerceAtLeast(0)
        seek(s.durationMs?.let { target.coerceAtMost(it) } ?: target)
    }

    override fun setSpeed(speed: Float) = Unit

    override fun setSkipSilence(on: Boolean) = Unit

    override val speedSupported = false

    override val skipSilenceSupported = false

    fun setVolume(volume: Float) = change {
        renderer.setVolume(volume.coerceIn(0f, 1f))
        _volume.value = volume.coerceIn(0f, 1f)
    }

    /** Stops polling and, when [endSession], stops the device too. The queue stays readable. */
    suspend fun close(endSession: Boolean) {
        poller.cancel()
        lane.withLock {
            gone = true
            if (endSession) runCatching { renderer.stop() }
        }
    }

    // Runs inside the lane.

    private suspend fun load(startMs: Long, play: Boolean) {
        val entry = _state.value.current ?: return
        lastState = null
        val media = entry.track?.let { publisher.publish(it) }
        if (media == null) {
            _state.value = _state.value.copy(error = "this track has no source to cast", playing = false, buffering = false)
            return
        }
        _state.value = _state.value.copy(positionMs = startMs, durationMs = media.durationMs, error = null, playing = false, buffering = play)
        renderer.load(media, startMs, play)
    }

    private suspend fun seek(positionMs: Long) {
        renderer.seek(positionMs.coerceAtLeast(0))
        _state.value = _state.value.copy(positionMs = positionMs.coerceAtLeast(0))
    }

    private suspend fun advance(userAsked: Boolean) {
        val s = _state.value
        when {
            s.repeat == RepeatMode.One && !userAsked -> load(0, play = true)
            s.index < s.queue.lastIndex -> {
                _state.value = s.copy(index = s.index + 1)
                load(0, play = true)
            }
            s.repeat == RepeatMode.All && s.queue.isNotEmpty() -> {
                _state.value = s.copy(index = 0)
                load(0, play = true)
            }
            userAsked -> Unit
            else -> _state.value = s.copy(playing = false, buffering = false, positionMs = 0)
        }
    }

    private suspend fun poll() {
        if (gone) return
        val status = try {
            renderer.status()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(e)
            return
        }
        failures = 0
        status.volume?.let { _volume.value = it }
        if (_state.value.current == null) return
        val previous = lastState
        lastState = status.state
        val s = _state.value
        _state.value = s.copy(
            playing = status.state == RemoteState.Playing,
            buffering = status.state == RemoteState.Buffering,
            positionMs = if (status.state == RemoteState.Idle || status.state == RemoteState.Ended) s.positionMs else status.positionMs,
            durationMs = status.durationMs ?: s.durationMs ?: s.current?.item?.durationMs,
            error = status.error ?: s.error,
        )
        if (status.state == RemoteState.Ended && previous != RemoteState.Ended) advance(userAsked = false)
    }

    private fun failed(e: Throwable) {
        if (e is CancellationException) throw e
        if (e is RendererGone || ++failures >= MAX_FAILURES) {
            if (gone) return
            gone = true
            poller.cancel()
            onGone(e.message ?: "the device stopped answering")
        } else {
            _state.value = _state.value.copy(error = e.message)
        }
    }

    private companion object {
        const val POLL_MS = 1_000L
        const val RESTART_MS = 3_000L
        const val MAX_FAILURES = 5
    }
}
