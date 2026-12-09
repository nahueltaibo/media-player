package ca.taibo.mediaplayer.db

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** A file on the device that [item] plays from. [folder] is the user's folder it is in; null for a download. */
data class StoredFile(val item: MediaId, val path: String, val folder: String?, val sizeBytes: Long)

/** Where each item's bytes and subtitles are. */
interface SourceStore {
    fun addSource(id: MediaId, stored: StoredSource)

    fun sources(id: MediaId): List<StoredSource>

    fun removeSource(id: MediaId, source: MediaSource)

    /** The catalog item [uri], a file in one of the user's folders, was saved for as a download; null for the user's own file. */
    fun savedDownloadOf(uri: String): MediaId?

    /** [savedDownloadOf] for every saved download at once, by uri. */
    fun savedDownloads(): Map<String, MediaId>

    /** Every item that streams from the torrent [infoHash]. */
    fun itemsWithTorrent(infoHash: String): List<MediaId>

    /** Paths of every downloaded subtitle a video still lists. */
    fun downloadedSubtitles(): Set<String>

    /** Replaces [id]'s sidecar subtitle sources with [paths]; downloaded ones stay. */
    fun setSubtitles(id: MediaId, paths: List<String>, nowMs: Long)

    /** Every file on the device the library plays from, for the Storage page. */
    fun storedFiles(): Flow<List<StoredFile>>
}

internal class SqlSources(rows: LibraryRows) : SqlStore(rows), SourceStore {
    override fun addSource(id: MediaId, stored: StoredSource) {
        val (kind, location, index) = stored.source.columns()
        playback.addSource(
            Source(id.value, kind, location, index, stored.sizeBytes, if (stored.pinned) 1 else 0, stored.addedAtMs),
        )
    }

    override fun sources(id: MediaId): List<StoredSource> = playback.sources(id.value).executeAsList().mapNotNull {
        val source = when (it.kind) {
            "user" -> MediaSource.UserFile(it.location)
            "cache" -> MediaSource.CachedFile(it.location)
            "torrent" -> MediaSource.TorrentFile(it.location, it.file_index?.toInt() ?: 0)
            MediaLibrary.SUBTITLE_SOURCE -> MediaSource.Subtitle(it.location)
            MediaLibrary.ONLINE_SUBTITLE_SOURCE -> MediaSource.Subtitle(it.location, online = true)
            else -> return@mapNotNull null
        }
        StoredSource(source, it.size_bytes, it.pinned != 0L, it.added_at)
    }

    override fun removeSource(id: MediaId, source: MediaSource) {
        val (kind, location) = source.columns()
        playback.removeSource(id.value, kind, location)
    }

    override fun savedDownloadOf(uri: String): MediaId? =
        playback.savedDownloadOf(uri).executeAsOneOrNull()?.let(::MediaId)

    // Oldest last, so each uri keeps its first item, as savedDownloadOf picks.
    override fun savedDownloads(): Map<String, MediaId> =
        playback.savedDownloads().executeAsList().associate { it.location to MediaId(it.item_id) }

    override fun itemsWithTorrent(infoHash: String): List<MediaId> =
        playback.itemsWithSource("torrent", infoHash).executeAsList().map { MediaId(it) }

    override fun downloadedSubtitles(): Set<String> = playback.locationsOfKind(MediaLibrary.ONLINE_SUBTITLE_SOURCE).executeAsList().toSet()

    override fun setSubtitles(id: MediaId, paths: List<String>, nowMs: Long): Unit = db.transaction {
        playback.removeSourcesOfKind(id.value, MediaLibrary.SUBTITLE_SOURCE)
        paths.forEach { addSource(id, StoredSource(MediaSource.Subtitle(it), null, pinned = false, nowMs)) }
    }

    override fun storedFiles(): Flow<List<StoredFile>> = playback.storedFiles().asFlow().mapToList(Dispatchers.Default).map { rows ->
        rows.map { StoredFile(MediaId(it.item_id), it.location, it.folder_uri, it.size_bytes) }
    }

    private fun MediaSource.columns(): Triple<String, String, Long?> = when (this) {
        is MediaSource.UserFile -> Triple("user", path, null)
        is MediaSource.CachedFile -> Triple("cache", path, null)
        is MediaSource.TorrentFile -> Triple("torrent", infoHash, fileIndex.toLong())
        is MediaSource.Subtitle -> Triple(if (online) MediaLibrary.ONLINE_SUBTITLE_SOURCE else MediaLibrary.SUBTITLE_SOURCE, path, null)
    }
}
