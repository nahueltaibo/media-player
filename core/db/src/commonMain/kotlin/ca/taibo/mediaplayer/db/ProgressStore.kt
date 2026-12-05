package ca.taibo.mediaplayer.db

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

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
        reestimate(book, id.value, durationMs)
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

    /**
     * Parts still at the length guessed from their size take the bitrate [measured]'s file turned
     * out to have: a release's files share one, and a guess of 64 kbps for a 192 kbps copy
     * triples the book.
     */
    private fun reestimate(book: String, measured: String, durationMs: Long) {
        val kbps = sizeOf(measured)?.let { bitrate(it, durationMs) }?.takeIf { it in MIN_KBPS..MAX_KBPS } ?: return
        for (part in media.children(book).executeAsList()) {
            if (part.id == measured || part.kind != MediaLibrary.BOOK_PART) continue
            val size = sizeOf(part.id) ?: continue
            val length = part.duration_ms ?: continue
            if (!isEstimate(size, length)) continue
            val estimate = estimateMs(size, kbps)
            if (estimate != length) media.setDuration(estimate, part.id)
        }
    }

    private fun sizeOf(item: String): Long? =
        playback.sources(item).executeAsList().firstNotNullOfOrNull { it.size_bytes?.takeIf { size -> size > 0 } }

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

private const val MIN_KBPS = 16
private const val MAX_KBPS = 320

/** How long [sizeBytes] of audio at [kbps] plays; the guess a catalog book's parts start with. */
fun estimateMs(sizeBytes: Long, kbps: Int): Long = maxOf(1_000L, sizeBytes * 8 / kbps.coerceAtLeast(1))

/** The whole kbps that [sizeBytes] over [durationMs] comes to. */
internal fun bitrate(sizeBytes: Long, durationMs: Long): Int = (sizeBytes * 8.0 / durationMs.coerceAtLeast(1)).roundToInt()

/**
 * Whether [durationMs] is [estimateMs]'s guess for [sizeBytes] rather than a measured length: a
 * measured one almost never lands on the exact millisecond a whole bitrate gives.
 */
internal fun isEstimate(sizeBytes: Long, durationMs: Long): Boolean {
    val kbps = bitrate(sizeBytes, durationMs)
    return kbps in MIN_KBPS..MAX_KBPS && estimateMs(sizeBytes, kbps) == durationMs
}
