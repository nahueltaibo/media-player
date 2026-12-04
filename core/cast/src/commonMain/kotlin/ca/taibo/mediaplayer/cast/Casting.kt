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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Where playback is going. */
sealed interface CastSession {
    data object Local : CastSession

    data class Connecting(val device: CastDevice) : CastSession

    data class Connected(val device: CastDevice) : CastSession

    /** Back on this device after [device] failed or dropped; [message] says why. */
    data class Lost(val device: CastDevice, val message: String) : CastSession
}

/**
 * Moves playback between this device and devices on the network, carrying the queue and
 * position across. The app uses [player] everywhere: it forwards to whichever side plays.
 * A video casts apart from the music, through [castVideo], and one cast runs at a time.
 * [scope]'s dispatcher may block, as device and torrent calls do.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Casting(
    private val local: Player,
    private val finders: List<DeviceFinder>,
    private val publisher: MediaPublisher,
    private val scope: CoroutineScope,
) {
    private val lock = Mutex()
    private val _session = MutableStateFlow<CastSession>(CastSession.Local)
    val session: StateFlow<CastSession> = _session.asStateFlow()

    private val remote = MutableStateFlow<RemotePlayer?>(null)
    private var connecting: Job? = null

    // While a spoken item takes over from cast music, player calls go to the local player.
    private var spokenSwitch: Job? = null

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 4)

    /** Short messages for a snackbar, such as why a cast was refused. */
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    private val _videoCast = MutableStateFlow<VideoCastState>(VideoCastState.Local)

    /** Where the open video plays; the music's [session] never shows it. */
    val videoCast: StateFlow<VideoCastState> = _videoCast.asStateFlow()

    // The video cast and the request still connecting, both changed only under the lock.
    private var video: RemoteVideoController? = null
    private var videoRequest: VideoCast? = null
    private var videoJob: Job? = null

    /** Devices found so far, by name. */
    val devices: StateFlow<List<CastDevice>> =
        (if (finders.isEmpty()) flowOf(emptyList()) else combine(finders.map { it.devices }) { lists -> lists.flatMap { it }.sortedBy { it.name.lowercase() } })
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The device's volume from 0 to 1, null while playing here or when the device won't say. */
    val volume: StateFlow<Float?> = remote.flatMapLatest { it?.volume ?: flowOf(null) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    val player: Player = ForwardingPlayer()

    // Every device found since the app started, so a slow one can hold its place in the list.
    private val seen = MutableStateFlow<List<CastDevice>>(emptyList())
    private val expecting = MutableStateFlow(false)
    private var expectJob: Job? = null

    init {
        scope.launch {
            devices.collect { now -> seen.update { old -> old.filterNot { o -> now.any { it.sameAs(o) } } + now } }
        }
    }

    /** Devices found before that haven't answered yet, listed for a short while after a search starts. */
    val missing: StateFlow<List<CastDevice>> =
        combine(devices, seen, expecting) { now, seen, expecting ->
            if (!expecting) emptyList() else seen.filter { s -> now.none { it.sameAs(s) } }.sortedBy { it.name.lowercase() }
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    fun startSearch() {
        finders.forEach { it.startSearch() }
        expect()
    }

    /** Asks the network again, as when the user misses a device. */
    fun rescan() {
        finders.forEach { it.rescan() }
        expect()
    }

    fun stopSearch() {
        finders.forEach { it.stopSearch() }
        expectJob?.cancel()
        expecting.value = false
    }

    private fun expect() {
        expectJob?.cancel()
        expecting.value = true
        expectJob = scope.launch {
            delay(EXPECT_MS)
            expecting.value = false
        }
    }

    /** Moves playback to [device], from here or from another device. */
    fun connect(device: CastDevice) {
        connecting?.cancel()
        connecting = scope.launch {
            lock.withLock {
                // Books play here only; the session and the book stay as they are.
                if (spokenHere()) {
                    _notices.tryEmit(SPOKEN_NOTICE)
                    return@withLock
                }
                val finder = finders.firstOrNull { it.kind == device.kind } ?: return@withLock
                // A video is on a device: the picker says to stop it first.
                if (video != null || videoRequest != null) return@withLock
                val before = _session.value
                _session.value = CastSession.Connecting(device)
                val renderer = try {
                    finder.connect(device)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Playback never left the device it was on.
                    _session.value = if (remote.value != null) before else CastSession.Lost(device, e.message ?: "couldn't connect")
                    return@withLock
                }
                val snapshot = active().state.value.snapshot()
                leaveCurrent(endSession = true)
                try {
                    publisher.open(renderer.host)
                } catch (e: Exception) {
                    runCatching { renderer.stop() }
                    _session.value = CastSession.Lost(device, e.message ?: "couldn't serve media on this network")
                    if (!spokenHere()) snapshot?.let { local.take(it, play = false) }
                    return@withLock
                }
                local.stop()
                val next = RemotePlayer(renderer, publisher, scope) { message -> scope.launch { dropped(device, message) } }
                remote.value = next
                snapshot?.let { next.take(it, play = it.playing) }
                _session.value = CastSession.Connected(device)
            }
        }
    }

    /** Brings playback back here, playing on if it was playing there. */
    fun disconnect() {
        connecting?.cancel()
        scope.launch {
            lock.withLock {
                val snapshot = remote.value?.state?.value?.snapshot()
                leaveCurrent(endSession = true)
                _session.value = CastSession.Local
                if (!spokenHere()) snapshot?.let { local.take(it, play = it.playing) }
            }
        }
    }

    /**
     * Plays [cast]'s video on [device]: any music on a device comes back here paused, and a video
     * on another device ends there. Its listener hears when the device takes the video, what it
     * plays, and when the video is back on this phone.
     */
    fun castVideo(device: CastDevice, cast: VideoCast) {
        videoJob?.cancel()
        videoJob = scope.launch { lock.withLock { startVideo(device, cast) } }
    }

    /** Stops the video on the device and hands it back to the phone where it was. */
    fun endVideo() {
        videoJob?.cancel()
        scope.launch {
            lock.withLock {
                val current = video
                val pending = videoRequest
                video = null
                videoRequest = null
                _videoCast.value = VideoCastState.Local
                if (current != null) {
                    val (position, playing) = current.close(endSession = true)
                    publisher.close()
                    current.cast.listener.onReturned(position, playing, null)
                } else {
                    pending?.let { it.listener.onReturned(it.startMs, it.play, null) }
                }
            }
        }
    }

    // Runs under the lock.
    private suspend fun startVideo(device: CastDevice, cast: VideoCast) {
        val finder = finders.firstOrNull { it.kind == device.kind }
        if (finder == null) {
            cast.listener.onReturned(cast.startMs, cast.play, "${device.name} can't be reached")
            return
        }
        videoRequest = cast
        _videoCast.value = VideoCastState.Connecting(device)
        // One cast at a time: music on a device comes back here, paused.
        if (remote.value != null) {
            val snapshot = remote.value?.state?.value?.snapshot()
            leaveCurrent(endSession = true)
            _session.value = CastSession.Local
            // A book that took over here stays; only cast music comes back.
            if (!spokenHere()) snapshot?.let { local.take(it, play = false) }
        }
        video?.let { previous ->
            video = null
            // The same device keeps its session for the next video.
            previous.close(endSession = previous.device != device)
            publisher.close()
        }
        var renderer: Renderer? = null
        try {
            val connected = finder.connect(device)
            renderer = connected
            publisher.open(connected.host)
            val media = publisher.publishVideo(cast.id, cast.meta, cast.subtitles)
                ?: throw IllegalStateException("this video has no source to cast")
            lateinit var controller: RemoteVideoController
            controller = RemoteVideoController(connected, media, cast, publisher, scope) { message, endSession ->
                scope.launch { videoDropped(controller, message, endSession) }
            }
            controller.start()
            video = controller
            videoRequest = null
            _videoCast.value = VideoCastState.Casting(device)
            cast.listener.onStarted(controller, controller.media)
        } catch (e: CancellationException) {
            // endVideo or a newer cast took over, and says where the video is.
            withContext(NonCancellable) {
                renderer?.let { runCatching { it.stop() } }
                publisher.close()
            }
            throw e
        } catch (e: Exception) {
            renderer?.let { runCatching { it.stop() } }
            publisher.close()
            videoRequest = null
            val message = e.message ?: "couldn't play on ${device.name}"
            _videoCast.value = VideoCastState.Lost(device, message)
            cast.listener.onReturned(cast.startMs, cast.play, message)
        }
    }

    private suspend fun videoDropped(controller: RemoteVideoController, message: String, endSession: Boolean) = lock.withLock {
        if (video !== controller) return@withLock
        video = null
        val (position, playing) = controller.close(endSession)
        publisher.close()
        _videoCast.value = VideoCastState.Lost(controller.device, message)
        // A video the device couldn't play goes on here; one whose device dropped waits, paused.
        controller.cast.listener.onReturned(position, playing && endSession, message)
    }

    fun setVolume(volume: Float) {
        remote.value?.setVolume(volume)
    }

    private suspend fun dropped(device: CastDevice, message: String) = lock.withLock {
        val current = remote.value ?: return@withLock
        if ((_session.value as? CastSession.Connected)?.device != device) return@withLock
        val snapshot = current.state.value.snapshot()
        leaveCurrent(endSession = false)
        _session.value = CastSession.Lost(device, message)
        // Paused: a speaker that dropped shouldn't hand the music to the phone's speaker mid-song.
        if (!spokenHere()) snapshot?.let { local.take(it, play = false) }
    }

    // Runs under the lock.
    private suspend fun leaveCurrent(endSession: Boolean) {
        val current = remote.value ?: return
        remote.value = null
        current.close(endSession)
        publisher.close()
    }

    private fun active(): Player = if (spokenSwitch?.isActive == true) local else remote.value ?: local

    // A book plays here, paused or about to; one that ended no longer holds casting back.
    private fun spokenHere(): Boolean =
        spokenSwitch?.isActive == true || local.state.value.let { it.spoken && !it.ended }

    /**
     * Plays a spoken item, or a book's parts, here through [start]. Music on a device stops there
     * first, as [disconnect] would, and a connection still in progress is dropped, so it can't
     * take over and stop the book.
     */
    private fun playSpoken(start: (Player) -> Unit) {
        connecting?.cancel()
        start(local)
        if (remote.value == null && _session.value !is CastSession.Connecting) return
        spokenSwitch = scope.launch {
            lock.withLock {
                leaveCurrent(endSession = true)
                _session.value = CastSession.Local
            }
        }
    }

    private inner class ForwardingPlayer : Player {
        override val state: StateFlow<PlayerState> = remote.flatMapLatest { (it ?: local).state }
            .stateIn(scope, SharingStarted.Eagerly, local.state.value)

        override val available: Boolean get() = local.available || remote.value != null

        override fun playAll(tracks: List<Track>, start: Int, shuffle: Boolean) = active().playAll(tracks, start, shuffle)

        override fun restore(tracks: List<Track>, index: Int, positionMs: Long, shuffle: Boolean, repeat: RepeatMode) =
            active().restore(tracks, index, positionMs, shuffle, repeat)

        override fun playPause() = active().playPause()

        override fun next() = active().next()

        override fun previous() = active().previous()

        override fun seekTo(positionMs: Long) = active().seekTo(positionMs)

        override fun skipTo(entry: QueueEntry) = active().skipTo(entry)

        override fun setShuffle(on: Boolean) = active().setShuffle(on)

        override fun setRepeat(mode: RepeatMode) = active().setRepeat(mode)

        override fun playNext(tracks: List<Track>) = active().playNext(tracks)

        override fun addToQueue(tracks: List<Track>) = active().addToQueue(tracks)

        override fun move(entry: QueueEntry, to: Int) = active().move(entry, to)

        override fun remove(entry: QueueEntry) = active().remove(entry)

        override fun reload() = active().reload()

        override fun take(snapshot: QueueSnapshot, play: Boolean) = active().take(snapshot, play)

        override fun stop() = active().stop()

        override fun play(item: Playable, startMs: Long, speed: Float) = playSpoken { it.play(item, startMs, speed) }

        // A device can't play spoken items, so a book plays here.
        override fun playParts(parts: List<BookPart>, startMs: Long, speed: Float) =
            playSpoken { it.playParts(parts, startMs, speed) }

        override fun seekToEntry(entry: QueueEntry, positionMs: Long) = active().seekToEntry(entry, positionMs)

        // Books always play here, so the local player holds the part.
        override fun updatePartDuration(id: MediaId, durationMs: Long) = local.updatePartDuration(id, durationMs)

        override fun pauseAtEndOfItem(on: Boolean) = active().pauseAtEndOfItem(on)

        override fun skip(deltaMs: Long) = active().skip(deltaMs)

        override fun setSpeed(speed: Float) = active().setSpeed(speed)

        override fun setSkipSilence(on: Boolean) = active().setSkipSilence(on)

        override val speedSupported: Boolean get() = active().speedSupported

        override val skipSilenceSupported: Boolean get() = active().skipSilenceSupported
    }

    companion object {
        const val SPOKEN_NOTICE = "Casting audiobooks isn't supported yet"
    }
}

// How long a device found before keeps its place while a search waits for it to answer.
private const val EXPECT_MS = 15_000L

private fun CastDevice.sameAs(other: CastDevice) = kind == other.kind && id == other.id
