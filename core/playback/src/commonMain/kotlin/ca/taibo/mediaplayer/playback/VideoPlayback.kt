package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.Playable
import kotlinx.coroutines.flow.StateFlow

/** An audio or subtitle track the user can pick. [language] is a code such as `en`, if known. */
data class MediaTrackOption(val id: String, val label: String, val language: String?, val selected: Boolean)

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

/** What the video player is doing. [item] is a movie or an episode, or null when closed. */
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
)

/**
 * Plays one movie or episode full screen. It is separate from the music [Player], whose queue,
 * casting and Android Auto support are for tracks only.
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

    /** Stops and closes the video; its position is saved on the way out. */
    fun close()
}
