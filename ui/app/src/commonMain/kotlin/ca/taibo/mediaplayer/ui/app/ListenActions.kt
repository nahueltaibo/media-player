package ca.taibo.mediaplayer.ui.app

import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.MediaId

/** Plays [book] from where it stopped, or from the start once finished, at its own speed. */
internal suspend fun playBook(services: AppServices, book: MediaId) {
    services.books.play(book)
}

/** Plays [book] from the start of chapter [index], moving there when the book is already playing. */
internal suspend fun playChapter(services: AppServices, book: Book, index: Int) {
    services.books.playChapter(book, index)
}
