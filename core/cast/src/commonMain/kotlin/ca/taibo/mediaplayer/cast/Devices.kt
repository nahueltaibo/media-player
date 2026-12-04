package ca.taibo.mediaplayer.cast

import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.flow.StateFlow

enum class DeviceKind { GoogleCast, Dlna }

/** A device on the local network that can play media. [id] is unique within its [kind]. */
data class CastDevice(val id: String, val name: String, val kind: DeviceKind, val model: String? = null)

/**
 * One track or video as a device fetches it: [url] points at the app's LAN server. A video has
 * [video] set, the [subtitles] served beside it and the receiver track ids to show first in
 * [activeTrackIds].
 */
data class RemoteMedia(
    val url: String,
    val mimeType: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val artworkUrl: String?,
    val durationMs: Long?,
    val video: VideoMeta? = null,
    val subtitles: List<RemoteSubtitle> = emptyList(),
    val activeTrackIds: List<Long> = emptyList(),
)

/** What a device shows about a movie or episode. An episode has [seriesTitle] and its numbers. */
data class VideoMeta(
    val title: String,
    val durationMs: Long?,
    val artworkUrl: String? = null,
    val year: Int? = null,
    val seriesTitle: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
)

/**
 * A subtitle file to serve beside a video. [id] is the phone's id for it: a sidecar's path or a
 * torrent subtitle's `torrent:<path>`. [location] is a file path, a content URI or, when
 * [loopback], the engine's loopback URL, which holds a secret token and must not reach a device.
 */
data class SubtitleSource(
    val id: String,
    val location: String,
    val language: String?,
    val label: String,
    val vtt: Boolean,
    val loopback: Boolean = false,
) {
    override fun toString() = "SubtitleSource($id, $language, $label)"
}

/**
 * A subtitle a device fetches as WebVTT from [url]; [srtUrl] serves the same text as SubRip for
 * DLNA TVs that read only that. [trackId] is the receiver's id for it; [id] the phone's.
 */
data class RemoteSubtitle(
    val trackId: Long,
    val id: String,
    val url: String,
    val srtUrl: String?,
    val language: String?,
    val label: String,
)

enum class TrackKind { Audio, Text }

/** An audio or text track a device lists for the loaded media. */
data class ReceiverTrack(val id: Long, val kind: TrackKind, val language: String?, val name: String?)

enum class RemoteState { Idle, Buffering, Playing, Paused, Ended, Error }

/** What a device reports. [volume] runs from 0 to 1, null when the device won't say. */
data class RendererStatus(
    val state: RemoteState,
    val positionMs: Long,
    val durationMs: Long?,
    val volume: Float? = null,
    val error: String? = null,
)

/** The device ended the session on its own, as when another app took it over. */
class RendererGone(message: String) : Exception(message)

/** Controls one connected device. Calls may block on the network; [status] throws [RendererGone]. */
interface Renderer {
    val device: CastDevice

    /** The device's IP address, so the LAN server binds to the interface that reaches it. */
    val host: String

    suspend fun load(media: RemoteMedia, startMs: Long, play: Boolean)

    suspend fun play()

    suspend fun pause()

    suspend fun seek(positionMs: Long)

    suspend fun setVolume(volume: Float)

    suspend fun status(): RendererStatus

    /** The tracks the device lists for the loaded media; empty when it lists none. */
    suspend fun tracks(): List<ReceiverTrack> = emptyList()

    /** Shows the tracks [activeIds] and hides the rest. False when the device can't switch tracks. */
    suspend fun selectTracks(activeIds: List<Long>): Boolean = false

    /**
     * Gives the loaded video [media]'s longer subtitle list, from [positionMs]. False when the
     * device takes subtitles only with a new load, as DLNA renderers do.
     */
    suspend fun updateSubtitles(media: RemoteMedia, positionMs: Long, play: Boolean): Boolean = false

    /** Stops playback and ends the session. */
    suspend fun stop()

    /** Lets go of the session without stopping it, as when the next video takes the device. */
    suspend fun detach() = Unit
}

/** Finds devices of one kind and connects to them. */
interface DeviceFinder {
    val kind: DeviceKind
    val devices: StateFlow<List<CastDevice>>

    /** Searches until [stopSearch]. A connected device stays usable either way. */
    fun startSearch()

    fun stopSearch()

    /** Asks the network again right away, while searching, for devices that missed earlier asks. */
    fun rescan() = Unit

    /** Throws with a message to show when the device can't be reached. */
    suspend fun connect(device: CastDevice): Renderer
}

/** Makes tracks and videos reachable from a device, only while a cast session lasts. */
interface MediaPublisher {
    /** Starts serving on the interface that reaches [deviceHost], under a new secret token. */
    fun open(deviceHost: String)

    /** The track's URL for the device, or null when it has no playable source. May block. */
    fun publish(track: Track): RemoteMedia?

    /**
     * The video [id]'s URL for the device, with [subtitles] served as WebVTT beside it, or null
     * when it has no playable source or this publisher serves no video. May block.
     */
    fun publishVideo(id: MediaId, meta: VideoMeta, subtitles: List<SubtitleSource>): RemoteMedia? = null

    /** Stops serving; every URL handed out stops working. */
    fun close()
}
