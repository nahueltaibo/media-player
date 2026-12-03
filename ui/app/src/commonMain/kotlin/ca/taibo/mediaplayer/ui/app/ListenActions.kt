package ca.taibo.mediaplayer.ui.app

import ca.taibo.mediaplayer.model.PodcastEpisode

/**
 * Plays [episode] from where it stopped, at its podcast's speed. Where the player can't stream
 * web addresses, as on desktop, it downloads the episode first; the row says "Downloading…"
 * meanwhile, and why if that fails. A newer tap supersedes one still downloading.
 */
internal suspend fun playEpisode(services: AppServices, episode: PodcastEpisode) {
    services.episodes.play(episode)
}
