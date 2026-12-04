package ca.taibo.mediaplayer.db

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Where each item was left, and what was played. */
interface ProgressStore {
    fun saveProgress(id: MediaId, progress: PlaybackProgress)

    fun progress(id: MediaId): PlaybackProgress?

    fun recordPlay(id: MediaId, atMs: Long)

    /** Marks [id] watched or not. Either way it starts over next time. */
    fun setPlayed(id: MediaId, played: Boolean, nowMs: Long)

    /** Saved positions of every movie and episode. */
    fun videoProgress(): Flow<Map<MediaId, PlaybackProgress>>

    /**
     * Saves the length the player measured for catalog book part [id], over the estimate it was
     * found with. The book's length follows, and so do its chapters when they are one per part.
     * False when nothing changed, as for a local part, whose scanned length stands.
     */
    fun setPartDuration(id: MediaId, durationMs: Long): Boolean
}

internal class SqlProgress(rows: LibraryRows) : SqlStore(rows), ProgressStore {
    override fun setPartDuration(id: MediaId, durationMs: Long): Boolean = db.transactionWithResult {
        val part = media.item(id.value).executeAsOneOrNull()
        val book = part?.parent_id
        if (part == null || part.kind != MediaLibrary.BOOK_PART || book == null || !id.value.startsWith("ol:") ||
            durationMs <= 0 || part.duration_ms == durationMs
        ) {
            return@transactionWithResult false
        }
        media.setDuration(durationMs, id.value)
        val parts = media.children(book).executeAsList()
        media.setDuration(parts.sumOf { it.duration_ms ?: 0 }, book)
        // Chapters found one per part move with the parts' starts; an M4B's own chapters stay.
        val chapters = media.chapters(book).executeAsList()
        if (parts.size > 1 && chapters.size == parts.size) {
            media.deleteChapters(book)
            var start = 0L
            parts.zip(chapters).forEach { (p, c) ->
                media.insertChapter(book, start, c.title)
                start += maxOf(1L, p.duration_ms ?: 0)
            }
        }
        true
    }

    override fun saveProgress(id: MediaId, progress: PlaybackProgress) {
        playback.saveProgress(
            Progress(id.value, progress.positionMs, progress.durationMs, if (progress.played) 1 else 0, progress.updatedAtMs),
        )
    }

    override fun progress(id: MediaId): PlaybackProgress? = playback.progress(id.value).executeAsOneOrNull()
        ?.let { PlaybackProgress(it.position_ms, it.duration_ms, it.played != 0L, it.updated_at) }

    override fun recordPlay(id: MediaId, atMs: Long): Unit = db.transaction {
        playback.recordPlay(id.value, atMs)
        media.engage(id.value)
    }

    override fun setPlayed(id: MediaId, played: Boolean, nowMs: Long) {
        playback.setPlayed(id.value, if (played) 1 else 0, nowMs)
    }

    override fun videoProgress(): Flow<Map<MediaId, PlaybackProgress>> =
        playback.videoProgress().asFlow().mapToList(Dispatchers.Default).map { rows ->
            rows.associate { MediaId(it.item_id) to PlaybackProgress(it.position_ms, it.duration_ms, it.played != 0L, it.updated_at) }
        }
}
