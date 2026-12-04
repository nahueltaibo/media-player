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
}

internal class SqlProgress(rows: LibraryRows) : SqlStore(rows), ProgressStore {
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
