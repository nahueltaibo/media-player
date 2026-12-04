package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.PlaybackProfile
import ca.taibo.mediaplayer.playback.BookControls
import ca.taibo.mediaplayer.playback.ListenProgress
import ca.taibo.mediaplayer.playback.ListenSettings
import ca.taibo.mediaplayer.playback.Player
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Starts books: all their parts queued, a little before where they stopped, or from the start
 * once finished, at the book's own speed.
 */
class BookPlayer(private val library: MediaLibrary, private val player: Player) {
    /** Plays [book] from where it stopped; false when it has no parts to play. */
    suspend fun play(book: MediaId): Boolean {
        val (parts, start, speed) = withContext(Dispatchers.Default) {
            Triple(parts(book), ListenProgress.startAt(library.progress(book), PlaybackProfile.Audiobook), ListenSettings(library).speed(book))
        }
        if (parts.isEmpty()) return false
        player.playParts(parts, start, speed)
        return true
    }

    /**
     * Plays [book] from the start of chapter [index]. When the book is already queued it moves
     * there; otherwise it starts at that chapter.
     */
    suspend fun playChapter(book: Book, index: Int): Boolean {
        val chapter = book.chapters.getOrNull(index) ?: return false
        if (isQueued(book.id)) {
            BookControls(player, book.chapters).playChapter(index)
            return true
        }
        val (parts, speed) = withContext(Dispatchers.Default) { parts(book.id) to ListenSettings(library).speed(book.id) }
        if (parts.isEmpty()) return false
        player.playParts(parts, chapter.startMs, speed)
        return true
    }

    /** Whether [book]'s parts are the queue now, and it hasn't played to its end. */
    fun isQueued(book: MediaId): Boolean = player.state.value.let { s -> !s.ended && s.bookParts?.firstOrNull()?.bookId == book }

    private fun parts(book: MediaId): List<BookPart> = library.children(book).filterIsInstance<BookPart>()
}
