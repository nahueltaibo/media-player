package ca.taibo.mediaplayer.cast

import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Where the open video plays. Apart from [CastSession], which is the music's. */
sealed interface VideoCastState {
    data object Local : VideoCastState

    data class Connecting(val device: CastDevice) : VideoCastState

    data class Casting(val device: CastDevice) : VideoCastState

    /** Back on this device after [device] failed, couldn't play the video or dropped; [message] says why. */
    data class Lost(val device: CastDevice, val message: String) : VideoCastState
}

/** What the device reports about the video, for the phone to mirror. */
data class RemoteVideoState(
    val positionMs: Long,
    val durationMs: Long?,
    val playing: Boolean,
    val buffering: Boolean,
    val ended: Boolean,
)

/** Hears about one video cast. Calls arrive on the casting scope's threads. */
interface VideoCastListener {
    /** The device took the video; [media] lists the subtitles served with it. */
    fun onStarted(controller: RemoteVideoController, media: RemoteMedia)

    fun onState(state: RemoteVideoState)

    /** The device listed its tracks for the video, once it loaded it. */
    fun onTracks(tracks: List<ReceiverTrack>) = Unit

    /** The served subtitles changed, as when late ones were added. */
    fun onMedia(media: RemoteMedia) = Unit

    /**
     * The video is back on this phone at [positionMs]. [message] says why when the device failed
     * or dropped; it is null when the user ended the cast.
     */
    fun onReturned(positionMs: Long, playing: Boolean, message: String?)
}

/**
 * A request to play video [id] on a device from [startMs]. [subtitle] is the phone's id of the
 * subtitle shown now, if it is one of [subtitles].
 */
class VideoCast(
    val id: MediaId,
    val meta: VideoMeta,
    val subtitles: List<SubtitleSource>,
    val startMs: Long,
    val play: Boolean,
    val subtitle: String?,
    val listener: VideoCastListener,
)

/**
 * Drives one video on a [Renderer]: forwards the phone's controls, polls the device and tells
 * [VideoCast.listener] what it plays. A device that reports an error or stops, after it started
 * buffering or playing, or that hasn't played within [LOAD_TIMEOUT_MS] of the load, can't play
 * the video: [onGone] runs with a message to show. An error counts at once, and a device
 * still buffering isn't timed out. Every call runs on one lane in [scope].
 */
class RemoteVideoController internal constructor(
    private val renderer: Renderer,
    media: RemoteMedia,
    internal val cast: VideoCast,
    private val publisher: MediaPublisher,
    private val scope: CoroutineScope,
    /** Runs once when the device fails; [endSession] when it should be stopped too. */
    private val onGone: (message: String, endSession: Boolean) -> Unit,
) {
    val device: CastDevice get() = renderer.device

    /** What the device was last given: the video and its subtitles. */
    @Volatile var media: RemoteMedia = media
        private set

    private val lane = Mutex()
    private var poller: Job? = null
    private var gone = false
    private var failures = 0

    // Since the last load: whether the device buffered or played, and whether it loaded at all.
    private var started = false
    private var loaded = false
    private var sinceLoadMs = 0L
    private var listedTracks = false
    private var last: RemoteState? = null

    @Volatile private var positionMs = cast.startMs
    @Volatile private var durationMs: Long? = media.durationMs
    @Volatile private var playing = cast.play
    private var activeText: Long? = media.subtitles.firstOrNull { it.id == cast.subtitle }?.trackId
    private var activeAudio: Long? = null

    // Runs under Casting's lock; throws when the device refuses the load.
    internal suspend fun start() {
        load(cast.startMs, cast.play)
        poller = scope.launch {
            while (isActive) {
                delay(POLL_MS)
                lane.withLock { poll() }
            }
        }
    }

    fun playPause() = change {
        if (playing || last == RemoteState.Buffering) {
            renderer.pause()
            playing = false
        } else if (last == RemoteState.Ended) {
            load(0, play = true)
        } else {
            renderer.play()
            playing = true
        }
        report(buffering = false, ended = false)
    }

    fun pause() = change {
        if (!playing && last != RemoteState.Buffering) return@change
        renderer.pause()
        playing = false
        report(buffering = false, ended = false)
    }

    fun seekTo(positionMs: Long) = change {
        val to = positionMs.coerceAtLeast(0)
        if (last == RemoteState.Ended) load(to, play = true) else renderer.seek(to)
        this.positionMs = to
        report(buffering = false, ended = false)
    }

    /**
     * Shows subtitle track [text] (or none) and plays audio track [audio] (or the default). A device
     * that can't switch tracks as it plays gets the video again where it is, with [text] on.
     */
    fun selectTracks(text: Long?, audio: Long?) = change {
        if (text == activeText && audio == activeAudio) return@change
        val reload = text != activeText
        activeText = text
        activeAudio = audio
        if (!renderer.selectTracks(listOfNotNull(text, audio)) && reload) load(positionMs, playing)
    }

    /**
     * Serves [subtitles], a longer list than at the start, and gives them to the device if it takes
     * them as it plays. [show] is the phone's id of one to show; else the shown one stays.
     */
    fun updateSubtitles(subtitles: List<SubtitleSource>, show: String? = null) = change {
        val next = publisher.publishVideo(cast.id, cast.meta, subtitles) ?: return@change
        val shown = show ?: media.subtitles.firstOrNull { it.trackId == activeText }?.id
        val nextText = next.subtitles.firstOrNull { it.id == shown }?.trackId
        val withActive = next.copy(activeTrackIds = listOfNotNull(nextText, activeAudio))
        if (renderer.updateSubtitles(withActive, positionMs, playing)) {
            // The device may have loaded it again, passing through idle.
            loadStarted()
            activeText = nextText
            media = withActive
            cast.listener.onMedia(withActive)
        }
    }

    /**
     * Stops polling and, when [endSession], stops the device too. Returns where the video was and
     * whether it played, read from the device one last time when it still answers.
     */
    internal suspend fun close(endSession: Boolean): Pair<Long, Boolean> {
        poller?.cancel()
        lane.withLock {
            if (!gone && endSession) {
                runCatching { renderer.status() }.getOrNull()?.let { s ->
                    if (s.state == RemoteState.Playing || s.state == RemoteState.Paused) positionMs = s.positionMs
                }
            }
            gone = true
            // A device kept for the next video only lets go of this cast's listeners.
            if (endSession) runCatching { renderer.stop() } else runCatching { renderer.detach() }
        }
        return positionMs to playing
    }

    private fun change(block: suspend () -> Unit) {
        scope.launch {
            lane.withLock {
                if (!gone) runCatching { block() }.onFailure { failed(it) }
            }
        }
    }

    // Runs inside the lane, or under Casting's lock before polling starts.
    private suspend fun load(startMs: Long, play: Boolean) {
        loadStarted()
        media = media.copy(activeTrackIds = listOfNotNull(activeText, activeAudio))
        positionMs = startMs
        playing = play
        renderer.load(media, startMs, play)
    }

    private fun loadStarted() {
        started = false
        loaded = false
        sinceLoadMs = 0
        last = null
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
        sinceLoadMs += POLL_MS
        last = status.state
        when (status.state) {
            RemoteState.Buffering -> started = true
            RemoteState.Playing, RemoteState.Paused -> {
                started = true
                loaded = true
            }
            RemoteState.Error -> return fail(status.error ?: "${device.name} couldn't play this video", endSession = true)
            // Idle before the load lands is normal; after it started, the device dropped the video.
            RemoteState.Idle -> if (started) {
                return fail(if (loaded) "${device.name} stopped playing the video" else "${device.name} can't play this video", endSession = true)
            }
            RemoteState.Ended -> loaded = true
        }
        // A device still buffering, as on a torrent waiting for peers, is given more time.
        if (!loaded && status.state != RemoteState.Buffering && sinceLoadMs >= LOAD_TIMEOUT_MS) {
            return fail(status.error ?: "${device.name} can't play this video", endSession = true)
        }
        if (status.state == RemoteState.Playing || status.state == RemoteState.Paused) positionMs = status.positionMs
        if (status.state == RemoteState.Playing) playing = true
        if (status.state == RemoteState.Paused || status.state == RemoteState.Ended) playing = false
        status.durationMs?.let { durationMs = it }
        report(buffering = status.state == RemoteState.Buffering, ended = status.state == RemoteState.Ended)
        if (loaded && !listedTracks) {
            listedTracks = true
            runCatching { renderer.tracks() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let(cast.listener::onTracks)
        }
    }

    private fun report(buffering: Boolean, ended: Boolean) =
        cast.listener.onState(RemoteVideoState(positionMs, durationMs, playing && !ended, buffering, ended))

    private fun failed(e: Throwable) {
        if (e is CancellationException) throw e
        if (e is RendererGone || ++failures >= MAX_FAILURES) fail(e.message ?: "${device.name} stopped answering", endSession = false)
    }

    private fun fail(message: String, endSession: Boolean) {
        if (gone) return
        gone = true
        poller?.cancel()
        onGone(message, endSession)
    }

    companion object {
        const val POLL_MS = 1_000L

        /** How long a device may take to start playing a video before it counts as unable to. */
        const val LOAD_TIMEOUT_MS = 20_000L
        private const val MAX_FAILURES = 5
    }
}
