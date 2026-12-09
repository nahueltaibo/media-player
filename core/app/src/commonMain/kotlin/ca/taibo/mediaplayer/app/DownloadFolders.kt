package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.OfflineKey
import ca.taibo.mediaplayer.db.ScannedFile
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.library.LibraryScanner
import ca.taibo.mediaplayer.library.UserFiles
import ca.taibo.mediaplayer.library.safeFileName
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.streaming.TmdbIds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Where one download goes: under [dirs] in the user's [folder], as [name]. */
data class DownloadTarget(val folder: String, val dirs: List<String>, val name: String)

/**
 * Saves what the user downloads into the folders they added for its kind: tracks into a Music
 * folder, book parts into a Listen folder, movies and episodes into a Watch folder. The saved
 * file is then the item's own file in that folder, as if the user had put it there: the cache
 * never evicts it, its size doesn't count against the cache limit, and Delete from device
 * deletes it. Without a folder of that kind the app may write to, a download stays in the cache.
 */
class DownloadFolders(
    private val library: MediaLibrary,
    private val userFiles: UserFiles,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Told of each file saved, as to drop the torrent it came from. It must not block. */
    private val saved: (MediaId) -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    private val saving = MutableStateFlow(emptySet<MediaId>())

    // One copy at a time: they share a disk, and SD cards write slowly.
    private val copying = Mutex()

    /** Where [id]'s download from [file] would go; null when it isn't kept or no folder takes its kind. */
    fun target(id: MediaId, file: String): DownloadTarget? {
        if (!isKept(id)) return null
        val item = library.item(id)
        val kind = when {
            item is Track -> FolderKind.Music
            item is BookPart -> FolderKind.Listen
            item is Movie || item is Episode || TmdbIds.isVideo(id) -> FolderKind.Watch
            else -> return null
        }
        val folder = library.folderList().filter { it.kind == kind }.firstOrNull { userFiles.canDelete(it.uri) }?.uri ?: return null
        val original = file.substringAfterLast('/').substringAfterLast('\\')
        val ext = original.substringAfterLast('.', "").takeIf { it.length in 1..5 && it != original }?.let { ".$it" } ?: ""
        // A file from the cache is named by its id, so it takes the show's or movie's name instead.
        val video: CatalogItem? = (item as? Episode) ?: (item as? Movie)
        if (video != null && LibraryScanner.cachedVideoName(original) != null) {
            val dirs = if (video is Episode) listOfNotNull(video.showTitle, "Season ${video.seasonNumber}") else emptyList()
            return DownloadTarget(folder, dirs.map { safeFileName(it) }, safeFileName(readableName(video)) + ext)
        }
        return when (item) {
            is Track -> {
                val album = item.albumId?.let { library.item(it) as? Album }
                val artist = album?.artistName ?: item.artistName ?: UNKNOWN_ARTIST
                val number = item.trackNumber?.let { n ->
                    val disc = item.discNumber?.takeIf { it > 1 }?.let { "$it-" } ?: ""
                    "$disc${n.toString().padStart(2, '0')} - "
                } ?: ""
                DownloadTarget(
                    folder, listOf(artist, album?.title ?: item.albumTitle ?: UNKNOWN_ALBUM),
                    safeFileName(number + item.title) + ext,
                )
            }
            is BookPart -> {
                val book = item.bookTitle ?: library.item(item.bookId)?.title ?: "Untitled book"
                DownloadTarget(folder, listOf(item.author ?: UNKNOWN_AUTHOR, book), safeFileName(original.removeSuffix(ext)) + ext)
            }
            // A movie or episode keeps its torrent's names: season packs then stay together.
            else -> {
                val torrent = library.sources(id).firstNotNullOfOrNull { it.source as? MediaSource.TorrentFile }
                    ?.let { library.torrent(it.infoHash)?.name }
                val dirs = listOfNotNull(torrent?.takeIf { it.isNotBlank() && it != original })
                DownloadTarget(folder, dirs, safeFileName(original.removeSuffix(ext)) + ext)
            }
        }
    }

    /**
     * Takes [id]'s finished download at [file] to save into its folder, in the background.
     * False when it goes to the cache instead, as [target] says. A save that fails hands the
     * file to [fallback], so it isn't lost.
     */
    fun offer(id: MediaId, file: String, fallback: (MediaId, String) -> Unit): Boolean {
        val target = runCatching { target(id, file) }.getOrNull() ?: return false
        if (!claim(id)) return true
        scope.launch(io) {
            try {
                if (!save(id, file, target)) fallback(id, file)
            } finally {
                release(id)
            }
        }
        return true
    }

    /**
     * Moves kept downloads that are still in the cache into their folders, as after an update
     * or once a folder of their kind is added. [busy] are items playing now, left for later.
     */
    suspend fun moveCached(busy: Set<MediaId> = emptySet()) {
        for (entry in library.cacheEntries()) {
            if (!entry.pinned || entry.itemId in busy) continue
            val target = runCatching { target(entry.itemId, entry.path) }.getOrNull() ?: continue
            if (!claim(entry.itemId)) continue
            try {
                if (save(entry.itemId, entry.path, target)) library.removeSource(entry.itemId, MediaSource.CachedFile(entry.path))
            } finally {
                release(entry.itemId)
            }
        }
    }

    private fun claim(id: MediaId): Boolean {
        var added = false
        saving.update { held -> added = id !in held; held + id }
        return added
    }

    private fun release(id: MediaId) = saving.update { it - id }

    private suspend fun save(id: MediaId, file: String, target: DownloadTarget): Boolean = copying.withLock {
        val started = now()
        val result = runCatching { userFiles.save(target.folder, target.dirs, target.name, file) }
        result.onFailure { log("Couldn't save $id into ${target.folder}: ${it.message}") }
        val written = result.getOrNull() ?: return false
        library.batch {
            library.saveScannedFile(target.folder, ScannedFile(written.uri, written.sizeBytes, written.modifiedAtMs, id))
            library.addSource(id, StoredSource(MediaSource.UserFile(written.uri), written.sizeBytes, pinned = false, now()))
            // A scan that ran during the copy may have read the file as a new movie of its own.
            library.pruneOrphans()
        }
        log("Saved $id into ${(target.dirs + target.name).joinToString("/")} in ${(now() - started) / 1000} s")
        saved(id)
        true
    }

    // "Show - S01E03 - Title" or "Movie (1999)", as media servers name them.
    private fun readableName(item: CatalogItem): String = when (item) {
        is Episode -> {
            val code = "S" + item.seasonNumber.toString().padStart(2, '0') + "E" + item.episodeNumber.toString().padStart(2, '0')
            listOfNotNull(item.showTitle, code, item.title.takeUnless { it == "Episode ${item.episodeNumber}" }).joinToString(" - ")
        }
        is Movie -> item.year?.let { "${item.title} ($it)" } ?: item.title
        else -> item.title
    }

    /** Kept on its own, or in a kept album, book or playlist. */
    private fun isKept(id: MediaId): Boolean {
        if (library.keptNow(OfflineKey.item(id))) return true
        val parent = when (val item = library.item(id)) {
            is Track -> item.albumId
            is BookPart -> item.bookId
            else -> null
        }
        if (parent != null && library.keptNow(parent.value)) return true
        return library.playlistsWith(id).any { library.keptNow(OfflineKey.playlist(it)) }
    }

    private companion object {
        const val UNKNOWN_ARTIST = "Unknown artist"
        const val UNKNOWN_ALBUM = "Unknown album"
        const val UNKNOWN_AUTHOR = "Unknown author"
    }
}
