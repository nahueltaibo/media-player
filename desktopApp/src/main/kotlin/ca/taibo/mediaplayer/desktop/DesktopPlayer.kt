package ca.taibo.mediaplayer.desktop

import ca.taibo.mediaplayer.engine.ffi.AudioException
import ca.taibo.mediaplayer.engine.ffi.AudioOutput
import ca.taibo.mediaplayer.engine.ffi.Streamer
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.playback.BookTimeline
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.UNSUPPORTED_FORMAT_MESSAGE
import ca.taibo.mediaplayer.playback.isSpoken
import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.QueueEntry
import ca.taibo.mediaplayer.playback.QueueSnapshot
import ca.taibo.mediaplayer.playback.RepeatMode
import ca.taibo.mediaplayer.playback.skipInBook
import ca.taibo.mediaplayer.playback.withPartDuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Where a track's audio comes from on the desktop. */
sealed interface AudioSource {
    data class File(val path: String) : AudioSource

    /** One file of an added torrent, played while it downloads. */
    data class Stream(val infoHash: String, val file: Int) : AudioSource
}

/**
 * The desktop's [Player]: the queue lives here, and the engine's [AudioOutput] plays one file
 * or stream at a time. Calls into the engine block, so every change runs on one background lane.
 * [resolve] may block while a torrent is added.
 */
class DesktopPlayer(
    private val output: AudioOutput,
    private val streamer: Streamer? = null,
    private val resolve: (Playable) -> AudioSource?,
) : Player {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lane = Mutex()
    private val _state = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = _state.asStateFlow()
    override val available = true

    private var nextKey = 1L
    // A file counts as ended only if it was playing at the last poll, not when paused at its end.
    private var wasPlaying = false
    // Item order from before shuffling, so turning shuffle off restores it.
    private var unshuffled: List<QueueEntry> = emptyList()
    // The sleep timer's "end of chapter": the next part loads paused instead of playing.
    private var pauseAtEnd = false
    // The speed books play at; music always plays at 1.
    private var bookSpeed = 1f

    init {
        scope.launch {
            while (isActive) {
                delay(250)
                lane.withLock { poll() }
            }
        }
    }

    private fun change(block: suspend () -> Unit) {
        scope.launch { lane.withLock { block() } }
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

    override fun restore(tracks: List<Track>, index: Int, positionMs: Long, shuffle: Boolean, repeat: RepeatMode) = change {
        if (_state.value.queue.isNotEmpty() || tracks.isEmpty()) return@change
        val queue = entries(tracks)
        unshuffled = queue
        _state.value = PlayerState(queue, index.coerceIn(queue.indices), shuffle = shuffle, repeat = repeat)
        load(positionMs, play = false)
    }

    override fun playPause() = change {
        val s = _state.value
        if (s.current == null) return@change
        if (s.playing) output.pause() else {
            // Ended: start the track or book again rather than sit at its end.
            if (output.status().finished || s.ended) load(0, play = true) else output.play()
        }
        poll()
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
            // Entries added while shuffling go after the ones restored to their old order.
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
        val added = entries(tracks)
        val queue = s.queue.toMutableList().apply { addAll(if (next) s.index + 1 else size, added) }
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

    override fun take(snapshot: QueueSnapshot, play: Boolean) = change {
        if (snapshot.tracks.isEmpty()) return@change
        val queue = entries(snapshot.tracks)
        unshuffled = queue
        _state.value = PlayerState(queue, snapshot.index.coerceIn(queue.indices), shuffle = snapshot.shuffle, repeat = snapshot.repeat)
        load(snapshot.positionMs, play)
    }

    override fun stop() = change {
        output.pause()
        wasPlaying = false
        unshuffled = emptyList()
        _state.value = PlayerState(shuffle = _state.value.shuffle, repeat = _state.value.repeat)
    }

    override fun play(item: Playable, startMs: Long, speed: Float) = change {
        val queue = listOf(QueueEntry(nextKey++, item))
        unshuffled = queue
        bookSpeed = speed
        _state.value = PlayerState(queue, 0)
        load(startMs, play = true)
    }

    override fun playParts(parts: List<BookPart>, startMs: Long, speed: Float) = change {
        if (parts.isEmpty()) return@change
        val queue = parts.map { QueueEntry(nextKey++, it) }
        unshuffled = queue
        val at = BookTimeline(parts.map { it.durationMs ?: 0 }, emptyList()).locate(startMs)
        bookSpeed = speed
        _state.value = PlayerState(queue, at.part)
        load(at.offsetMs, play = true)
    }

    override fun seekToEntry(entry: QueueEntry, positionMs: Long) = change {
        val i = _state.value.queue.indexOfFirst { it.key == entry.key }
        if (i < 0) return@change
        moveTo(i, positionMs)
    }

    override fun updatePartDuration(id: MediaId, durationMs: Long) = change {
        unshuffled = withPartDuration(unshuffled, id, durationMs)
        _state.value = _state.value.let { it.copy(queue = withPartDuration(it.queue, id, durationMs)) }
    }

    override fun pauseAtEndOfItem(on: Boolean) = change { pauseAtEnd = on }

    override fun skip(deltaMs: Long) = change {
        // The output's own position: the state's may be a poll behind.
        val status = output.status()
        val parts = _state.value.bookParts
        if (parts != null) {
            val to = skipInBook(parts, _state.value.index, status.positionMs.toLong(), deltaMs)
            moveTo(to.part, to.offsetMs)
            return@change
        }
        val target = (status.positionMs.toLong() + deltaMs).coerceAtLeast(0)
        val duration = status.durationMs?.toLong() ?: _state.value.durationMs
        seek(duration?.let { target.coerceAtMost(it) } ?: target)
    }

    override fun setSpeed(speed: Float) = change {
        bookSpeed = speed
        if (_state.value.current?.item?.isSpoken == true) applySpeed(speed)
    }

    override fun setSkipSilence(on: Boolean) = Unit

    override val speedSupported = true

    override val skipSilenceSupported = false

    // Runs inside the lane.

    /** Goes to [positionMs] in queue entry [index], playing only if it was. */
    private fun moveTo(index: Int, positionMs: Long) {
        if (index == _state.value.index) {
            seek(positionMs)
            return
        }
        val playing = output.status().playing
        _state.value = _state.value.copy(index = index)
        load(positionMs, play = playing)
    }

    private fun load(startMs: Long, play: Boolean) {
        val entry = _state.value.current ?: return
        // Pausing at an item's end is for the item playing when it was asked.
        pauseAtEnd = false
        try {
            when (val source = resolve(entry.item)) {
                is AudioSource.File -> output.load(source.path, startMs.toULong())
                is AudioSource.Stream -> {
                    val engine = streamer ?: throw IllegalStateException("streaming is off")
                    output.loadStream(engine, source.infoHash, source.file.toUInt(), startMs.toULong())
                }
                null -> throw IllegalStateException("the file is no longer in your folders")
            }
            applySpeed(if (entry.item.isSpoken) bookSpeed else 1f)
            if (play) output.play()
            _state.value = _state.value.copy(error = null, ended = false)
        } catch (e: AudioException.UnsupportedFormat) {
            // Opus and other formats rodio has no decoder for.
            _state.value = _state.value.copy(error = if (entry.track == null) UNSUPPORTED_FORMAT_MESSAGE else e.message, playing = false)
        } catch (e: AudioException) {
            _state.value = _state.value.copy(error = e.message, playing = false)
        } catch (e: IllegalStateException) {
            _state.value = _state.value.copy(error = e.message, playing = false)
        }
        poll()
    }

    /** The engine keeps voices at their pitch at any speed. */
    private fun applySpeed(speed: Float) {
        output.setSpeed(speed)
        _state.value = _state.value.copy(speed = speed)
    }

    private fun seek(positionMs: Long) {
        runCatching { output.seek(positionMs.coerceAtLeast(0).toULong()) }
        _state.value = _state.value.copy(ended = false)
        poll()
    }

    private fun advance(userAsked: Boolean) {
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
            else -> output.pause()
        }
    }

    private fun poll() {
        if (_state.value.current == null) return
        val status = output.status()
        _state.value = _state.value.copy(
            playing = status.playing,
            positionMs = status.positionMs.toLong(),
            durationMs = status.durationMs?.toLong() ?: _state.value.current?.item?.durationMs,
            buffering = status.buffering,
            error = status.error ?: _state.value.error,
        )
        if (status.finished && wasPlaying) {
            val s = _state.value
            when {
                // A book goes on to its next part; with pauseAtEnd it waits there, paused at 0.
                s.bookParts != null && s.index < s.queue.lastIndex -> {
                    val play = !pauseAtEnd
                    pauseAtEnd = false
                    _state.value = s.copy(index = s.index + 1)
                    wasPlaying = false
                    load(0, play)
                    return
                }
                // A book, or its last part, stops at its end: there is no queue after it.
                s.spoken -> {
                    pauseAtEnd = false
                    _state.value = s.copy(ended = true, playing = false)
                }
                else -> advance(userAsked = false)
            }
        }
        wasPlaying = status.playing
    }

    private companion object {
        const val RESTART_MS = 3_000L
    }
}
