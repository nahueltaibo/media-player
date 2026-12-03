package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.model.profile
import ca.taibo.mediaplayer.playback.ListenProgress
import ca.taibo.mediaplayer.playback.ListenSettings
import ca.taibo.mediaplayer.playback.Player
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * Starts episodes a little before where they stopped, or from the start once played, at their
 * podcast's speed. With [downloadFirst], as on desktop, where the player can't stream web
 * addresses, an episode downloads before it plays. Only the latest request plays: a tap on
 * another episode, or on the same one again, supersedes one still downloading.
 */
class EpisodePlayer(
    private val library: MediaLibrary,
    private val player: Player,
    private val downloads: EpisodeDownloads?,
    private val downloadFirst: Boolean,
) {
    @Volatile
    private var latest = 0L

    /** Plays [episode]; false when a newer request took over or its download failed. */
    suspend fun play(episode: PodcastEpisode): Boolean {
        val mine = synchronizedNext()
        val (start, speed) = withContext(Dispatchers.Default) {
            ListenProgress.startAt(library.progress(episode.id), episode.profile) to ListenSettings(library).speedFor(episode)
        }
        if (downloadFirst && downloads != null && !downloads.isDownloaded(episode.id)) {
            downloads.download(episode, pinned = false).join()
            if (!downloads.isDownloaded(episode.id)) return false
        }
        if (latest != mine) return false
        player.play(episode, start, speed)
        return true
    }

    @kotlin.jvm.Synchronized
    private fun synchronizedNext(): Long = ++latest
}
