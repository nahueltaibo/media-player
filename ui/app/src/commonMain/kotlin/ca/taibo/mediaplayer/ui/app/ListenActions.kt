package ca.taibo.mediaplayer.ui.app

import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.model.profile
import ca.taibo.mediaplayer.playback.ListenProgress
import ca.taibo.mediaplayer.playback.ListenSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Plays [episode] a little before where it stopped, or from the start once played, at its
 * podcast's speed. Where the player can't stream web addresses, as on desktop, it downloads the
 * episode first; the row says "Downloading…" meanwhile, and why if that fails.
 */
internal suspend fun playEpisode(services: AppServices, episode: PodcastEpisode) {
    val (start, speed) = withContext(Dispatchers.Default) {
        ListenProgress.startAt(services.library.progress(episode.id), episode.profile) to ListenSettings(services.library).speedFor(episode)
    }
    val downloads = services.downloads
    if (services.downloadBeforePlay && downloads != null && !downloads.isDownloaded(episode.id)) {
        downloads.download(episode, pinned = false).join()
        if (!downloads.isDownloaded(episode.id)) return
    }
    services.player.play(episode, start, speed)
}
