package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.PodcastEpisode

/**
 * Spoken-word settings: each podcast's speed, which all its episodes start at, and one skip
 * silence switch for everything spoken.
 */
class ListenSettings(private val library: MediaLibrary) {
    /** The speed [podcast]'s episodes play at; 1 until the user picks another. */
    fun speed(podcast: MediaId): Float = library.setting(SPEED_PREFIX + podcast.value)?.toFloatOrNull()?.takeIf { it > 0f } ?: 1f

    fun setSpeed(podcast: MediaId, speed: Float) = library.saveSetting(SPEED_PREFIX + podcast.value, speed.takeIf { it != 1f }?.toString())

    /** The speed [item] starts at: its podcast's, or 1 for anything else. */
    fun speedFor(item: Playable): Float = (item as? PodcastEpisode)?.let { speed(it.podcastId) } ?: 1f

    var skipSilence: Boolean
        get() = library.setting(SKIP_SILENCE) == "1"
        set(on) = library.saveSetting(SKIP_SILENCE, if (on) "1" else null)

    companion object {
        const val SPEED_PREFIX = "listen.speed:"
        const val SKIP_SILENCE = "listen.skip_silence"
    }
}

/** Podcasts and books: items played one at a time, with speed and skip controls. */
val Playable.isSpoken: Boolean get() = kind == MediaKind.Podcast || kind == MediaKind.Audiobook
