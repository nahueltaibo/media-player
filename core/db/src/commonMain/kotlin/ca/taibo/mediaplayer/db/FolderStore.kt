package ca.taibo.mediaplayer.db

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaId
import app.cash.sqldelight.coroutines.mapToOne
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The folders the user picked and what the scanner saw in them. */
interface FolderStore {
    fun folders(): Flow<List<LibraryFolder>>

    fun folderList(): List<LibraryFolder>

    /**
     * Saves [uri] as a [kind] folder unless it is, contains or sits inside a folder already added,
     * in any kind. [overlaps] tells whether two folder uris share files; equal uris always do.
     */
    fun addFolder(uri: String, kind: FolderKind, nowMs: Long, overlaps: (String, String) -> Boolean): AddFolderResult

    /** Forgets [uri] and everything scanned from it, then drops albums and artists left empty. */
    fun removeFolder(uri: String)

    fun scannedFiles(folder: String): List<ScannedFile>

    fun saveScannedFile(folder: String, file: ScannedFile)

    /** Forgets [uri], and the item's source in it, as for a download saved into the folder. */
    fun forgetScannedFile(uri: String)

    /** The added folder a scanned file came from; null for a file no scan found. */
    fun folderOf(uri: String): String?

    /**
     * Deletes local tracks, videos and book parts no file points at, and TMDB movies and episodes
     * neither downloaded nor part watched, then the albums, artists, seasons, shows and books left empty.
     */
    fun pruneOrphans()

    /**
     * TMDB movies and episodes downloaded (into a folder, or kept in the cache) or part watched
     * that have no library item yet: the video matcher gives them one, so Watch lists them by
     * name, and Continue watching lists those that stream.
     */
    fun undescribedVideos(): List<MediaId>

    /** Emits whenever the number of [undescribedVideos] changes. */
    fun undescribedVideoCount(): Flow<Long>
}

internal class SqlFolders(rows: LibraryRows) : SqlStore(rows), FolderStore {
    override fun folders(): Flow<List<LibraryFolder>> = collection.folders().asFlow().mapToList(Dispatchers.Default)
        .map { rows -> rows.map { it.toFolder() } }

    override fun folderList(): List<LibraryFolder> = collection.folders().executeAsList().map { it.toFolder() }

    override fun addFolder(uri: String, kind: FolderKind, nowMs: Long, overlaps: (String, String) -> Boolean): AddFolderResult =
        db.transactionWithResult {
            val clash = collection.folders().executeAsList().firstOrNull { it.uri == uri || overlaps(it.uri, uri) }
            if (clash != null) {
                val existing = clash.toFolder()
                AddFolderResult.Overlaps(existing.uri, existing.kind)
            } else {
                collection.addFolder(uri, kind.column, nowMs)
                AddFolderResult.Added
            }
        }

    override fun removeFolder(uri: String): Unit = db.transaction {
        collection.scannedFiles(uri).executeAsList().forEach { forgetScannedFile(it.uri) }
        collection.removeFolder(uri)
        pruneOrphans()
    }

    override fun scannedFiles(folder: String): List<ScannedFile> =
        collection.scannedFiles(folder).executeAsList().map {
            ScannedFile(it.uri, it.size_bytes, it.modified_at, MediaId(it.track_id))
        }

    override fun saveScannedFile(folder: String, file: ScannedFile) {
        collection.upsertScannedFile(
            Scanned_file(file.uri, folder, file.sizeBytes, file.modifiedAtMs, file.trackId.value),
        )
    }

    // A download saved into the folder belongs to a catalog item, which stays: only its file goes.
    override fun forgetScannedFile(uri: String): Unit = db.transaction {
        val item = collection.scannedItemOf(uri).executeAsOneOrNull()
        collection.removeScannedFile(uri)
        if (item != null) playback.removeSource(item, "user", uri)
    }

    override fun folderOf(uri: String): String? = collection.folderOfFile(uri).executeAsOneOrNull()

    override fun pruneOrphans(): Unit = db.transaction {
        collection.orphanTracks().executeAsList().forEach { id ->
            media.deleteItem(id)
            playback.removeSourcesOf(id)
        }
        // Only the row goes: the torrents found for it stay, so it streams again.
        collection.orphanCatalogVideos().executeAsList().forEach { media.deleteItem(it) }
        collection.emptyBooks().executeAsList().forEach {
            media.deleteItem(it)
            media.deleteChapters(it)
        }
        collection.emptyAlbums().executeAsList().forEach { media.deleteItem(it) }
        collection.emptyArtists().executeAsList().forEach { media.deleteItem(it) }
        collection.emptySeasons().executeAsList().forEach { media.deleteItem(it) }
        collection.emptyShows().executeAsList().forEach { media.deleteItem(it) }
    }

    override fun undescribedVideos(): List<MediaId> = collection.undescribedVideos().executeAsList().map(::MediaId)

    override fun undescribedVideoCount(): Flow<Long> =
        collection.undescribedVideoCount().asFlow().mapToOne(Dispatchers.Default)
}
