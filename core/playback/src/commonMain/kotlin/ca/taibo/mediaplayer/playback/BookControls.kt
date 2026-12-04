package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.PlaybackProfile
import ca.taibo.mediaplayer.model.profile

/**
 * What spoken progress and plays are kept on: a part's book, at its place in the whole book, or
 * else the current item itself.
 */
data class ListenTarget(val id: MediaId, val positionMs: Long, val durationMs: Long?, val profile: PlaybackProfile)

/**
 * The [ListenTarget] of the current entry, or null when nothing is queued. A part in a queue that
 * isn't one whole book has no place in its book, so it has none either: its offset isn't the book's.
 */
fun PlayerState.listenTarget(): ListenTarget? {
    val item: Playable = current?.item ?: return null
    if (item is BookPart) return ListenTarget(item.bookId, bookPositionMs ?: return null, bookDurationMs, item.profile)
    return ListenTarget(item.id, positionMs, durationMs ?: item.durationMs, item.profile)
}

/** The queued book's timeline, with [chapters] (positions across the book), or null when no book is queued. */
fun PlayerState.bookTimeline(chapters: List<Chapter>): BookTimeline? =
    bookParts?.let { parts -> BookTimeline(parts.map { it.durationMs ?: 0 }, chapters) }

/**
 * Moves through the queued book by position across the whole book and by [chapters], turning each
 * move into a seek in the current part or one [Player.seekToEntry] to another. Relative skips are
 * the player's own [Player.skip], which crosses parts from its exact position.
 */
class BookControls(private val player: Player, private val chapters: List<Chapter>) {
    /** Goes to [bookMs] across the whole book, keeping play or pause. */
    fun seek(bookMs: Long) {
        val state = player.state.value
        val timeline = state.bookTimeline(chapters) ?: return
        val at = timeline.locate(bookMs)
        if (at.part == state.index) {
            player.seekTo(at.offsetMs)
        } else {
            player.seekToEntry(state.queue[at.part], at.offsetMs)
        }
    }

    /** The start of the chapter playing, or of the one before when it just started. */
    fun previousChapter() {
        val state = player.state.value
        val timeline = state.bookTimeline(chapters) ?: return
        val position = state.bookPositionMs ?: return
        val i = timeline.chapterAt(position)
        if (i < 0) return seek(0)
        val start = timeline.chapterStart(i)
        seek(if (position - start > RESTART_MS || i == 0) start else timeline.chapterStart(i - 1))
    }

    /** The start of the next chapter; nothing in the last. */
    fun nextChapter() {
        val state = player.state.value
        val timeline = state.bookTimeline(chapters) ?: return
        val i = timeline.chapterAt(state.bookPositionMs ?: return)
        if (i + 1 in chapters.indices) seek(timeline.chapterStart(i + 1))
    }

    /** Plays from the start of chapter [index]. */
    fun playChapter(index: Int) {
        val start = chapters.getOrNull(index)?.startMs ?: return
        seek(start)
        if (!player.state.value.playing) player.playPause()
    }

    private companion object {
        /** Previous chapter restarts the current one once it has played this long. */
        const val RESTART_MS = 3_000L
    }
}
