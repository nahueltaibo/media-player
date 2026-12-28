package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.Playable
import kotlinx.coroutines.flow.StateFlow

/**
 * An audio or subtitle track the user can pick. [language] is a code such as `en`, if known.
 * [note] says why picking it does nothing now, as for a subtitle a cast device can't show. A [forced]
 * subtitle shows only foreign lines. [path] is the file a subtitle is read from, beside the video or
 * downloaded; null for one in the video or a torrent's.
 */
data class MediaTrackOption(
    val id: String,
    val label: String,
    val language: String?,
    val selected: Boolean,
    val note: String? = null,
    val forced: Boolean = false,
    val path: String? = null,
)

/**
 * A subtitle file's title in the track menu: "Online" for a download, else its file name without
 * the extension, so two files beside a video tell apart.
 */
fun subtitleTitle(path: String, online: Boolean): String =
    if (online) "Online" else path.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.').ifEmpty { "File" }

/**
 * A subtitle file from the video's torrent, served at a loopback [url] that holds a secret token.
 * [id] names it apart from the URL; [language] is a code such as `en`; [label] shows in the track
 * menu. The [preferred] one, in the user's first subtitle language, shows unless they pick another.
 */
data class StreamSubtitle(
    val url: String,
    val id: String,
    val language: String?,
    val label: String,
    val forced: Boolean,
    val vtt: Boolean,
    val preferred: Boolean = false,
) {
    override fun toString() = "StreamSubtitle($id, $language, $label)"
}

/**
 * What the video player is doing. [item] is a movie or an episode, or null when closed. While
 * it plays on a cast device, [castingTo] names the device and the rest mirrors what it reports.
 * [notice] is a passing message, such as why a cast ended.
 */
data class VideoState(
    val item: Playable? = null,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long? = null,
    val buffering: Boolean = false,
    val ended: Boolean = false,
    val error: String? = null,
    val speed: Float = 1f,
    val audioTracks: List<MediaTrackOption> = emptyList(),
    val subtitleTracks: List<MediaTrackOption> = emptyList(),
    val castingTo: String? = null,
    val notice: String? = null,
    /** How much later than their timing subtitles show; negative shows them earlier. */
    val subtitleDelayMs: Long = 0,
    /** With an [error] that playing again from [positionMs] may get past, as when the user's server stopped answering. */
    val canRetry: Boolean = false,
)

/** What the player says when the user's own server stops sending a video. */
const val SERVER_STOPPED = "Your server stopped sending this video. Check that it's on and reachable, then retry."

/**
 * Whether a video that ended at [positionMs] was cut off, as when its server goes away: some
 * players report that as the end. The last frames often come a little before the length says.
 */
fun cutShort(positionMs: Long, durationMs: Long?): Boolean = durationMs != null && positionMs < durationMs - CUT_SHORT_MS

private const val CUT_SHORT_MS = 30_000L

/**
 * Plays one movie or episode full screen. It is separate from the music [Player], whose queue
 * and Android Auto support are for tracks only. It may hand the video to a cast device, and then
 * its controls reach the device.
 */
interface VideoPlayback {
    val state: StateFlow<VideoState>

    /** Opens [item] and plays it from [startMs]. Music that was playing pauses. */
    fun play(item: Playable, startMs: Long = 0)

    fun playPause()

    fun pause()

    fun seekTo(positionMs: Long)

    fun setSpeed(speed: Float)

    fun selectAudio(id: String)

    /** Shows the subtitle track [id], or none when null. */
    fun selectSubtitle(id: String?)

    /**
     * Reloads the video's subtitle files, where it is, and shows the one at [path], such as one
     * just downloaded. False when nothing plays or the file isn't one of the video's subtitles.
     */
    suspend fun showSubtitle(path: String): Boolean

    /** Whether [setSubtitleDelay] works on this player. */
    val subtitleDelaySupported: Boolean get() = false

    /**
     * Shows subtitles [delayMs] later than their timing, or earlier when negative, to fit one made
     * for another cut. Each video starts at zero.
     */
    fun setSubtitleDelay(delayMs: Long) {}

    /** Stops and closes the video; its position is saved on the way out. */
    fun close()
}
