package ca.taibo.mediaplayer.ui.app

import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.PodcastEpisode

/**
 * Plays [episode] from where it stopped, at its podcast's speed. Where the player can't stream
 * web addresses, as on desktop, it downloads the episode first; the row says "Downloading…"
 * meanwhile, and why if that fails. A newer tap supersedes one still downloading.
 */
internal suspend fun playEpisode(services: AppServices, episode: PodcastEpisode) {
    services.episodes.play(episode)
}

/** Plays [book] from where it stopped, or from the start once finished, at its own speed. */
internal suspend fun playBook(services: AppServices, book: MediaId) {
    services.books.play(book)
}

/** Plays [book] from the start of chapter [index], moving there when the book is already playing. */
internal suspend fun playChapter(services: AppServices, book: Book, index: Int) {
    services.books.playChapter(book, index)
}
