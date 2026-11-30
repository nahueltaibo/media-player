package ca.taibo.mediaplayer.cast

import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.flow.StateFlow

enum class DeviceKind { GoogleCast, Dlna }

/** A device on the local network that can play media. [id] is unique within its [kind]. */
data class CastDevice(val id: String, val name: String, val kind: DeviceKind, val model: String? = null)

/** One track as a device fetches it: [url] points at the app's LAN server. */
data class RemoteMedia(
    val url: String,
    val mimeType: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val artworkUrl: String?,
    val durationMs: Long?,
)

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

    /** Stops playback and ends the session. */
    suspend fun stop()
}

/** Finds devices of one kind and connects to them. */
interface DeviceFinder {
    val kind: DeviceKind
    val devices: StateFlow<List<CastDevice>>

    /** Searches until [stopSearch]. A connected device stays usable either way. */
    fun startSearch()

    fun stopSearch()

    /** Throws with a message to show when the device can't be reached. */
    suspend fun connect(device: CastDevice): Renderer
}

/** Makes tracks reachable from a device, only while a cast session lasts. */
interface MediaPublisher {
    /** Starts serving on the interface that reaches [deviceHost], under a new secret token. */
    fun open(deviceHost: String)

    /** The track's URL for the device, or null when it has no playable source. May block. */
    fun publish(track: Track): RemoteMedia?

    /** Stops serving; every URL handed out stops working. */
    fun close()
}
