package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.OfflineKey
import ca.taibo.mediaplayer.library.Removal
import ca.taibo.mediaplayer.library.UserFiles
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Season
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.streaming.MediaCache
import kotlinx.coroutines.flow.first

/** A file in one of the user's folders that a delete removes. */
data class PlannedFile(val item: MediaId, val uri: String, val folder: String, val sizeBytes: Long)

/** A downloaded copy in the app's cache that a delete removes. It can stream again. */
data class PlannedDownload(val item: MediaId, val path: String, val sizeBytes: Long)

/** What deleting some items would remove, worked out before the user confirms. */
data class DeletePlan(
    /** The items picked, down to what plays: tracks, movies, episodes and book parts. */
    val items: Set<MediaId>,
    /** Files in the user's folders. They go for good unless [recycles]. */
    val files: List<PlannedFile>,
    /** Finished downloads in the app's cache. */
    val downloads: List<PlannedDownload>,
    /** Torrents the items stream from; each goes, with its partial pieces, once nothing else needs it. */
    val torrents: Set<String>,
    /** Folders the app needs write access to first, as on Android for folders added before deleting existed. */
    val needsAccess: Set<String>,
    /** The platform moves deleted files to the recycle bin. */
    val recycles: Boolean,
) {
    val fileBytes: Long get() = files.sumOf { it.sizeBytes }

    val downloadBytes: Long get() = downloads.sumOf { it.sizeBytes }

    /** Nothing on the device to delete: no file, download or torrent. */
    val isEmpty: Boolean get() = files.isEmpty() && downloads.isEmpty() && torrents.isEmpty()
}

/** What a delete did. [failed] names each file that stayed, with why. */
data class DeleteResult(val files: Int, val recycled: Int, val downloads: Int, val torrents: Int, val failed: List<String>)

/**
 * Deletes what the user picks: tracks, albums, artists, movies, shows, seasons, episodes and
 * books. Files in the user's folders are deleted through [userFiles] and leave the library at
 * once, with the albums, shows and books they leave empty. Downloads leave the cache, and their
 * torrents go once no other item needs them; those items stay in the library to stream again.
 */
class MediaDeleter(
    private val library: MediaLibrary,
    private val userFiles: UserFiles,
    private val cache: MediaCache,
    /** Removes a torrent and its partial pieces from the engine; null without one. */
    private val removeTorrent: ((String) -> Unit)?,
    private val now: () -> Long,
    /** Stops [items] wherever they play, queue or download, before their files go. */
    private val release: suspend (Set<MediaId>) -> Unit = {},
    /** Torrents busy for other items, which stay. */
    private val busyTorrents: suspend () -> Set<String> = { emptySet() },
    private val log: (String) -> Unit = {},
) {
    /** Works out what deleting [ids] removes. Call it off the main thread. */
    suspend fun plan(ids: Collection<MediaId>): DeletePlan {
        val items = ids.flatMap { expand(it) }.toCollection(LinkedHashSet())
        val files = mutableListOf<PlannedFile>()
        val downloads = mutableListOf<PlannedDownload>()
        val torrents = mutableSetOf<String>()
        for (id in items) {
            for (stored in library.sources(id)) {
                when (val source = stored.source) {
                    is MediaSource.UserFile -> {
                        // A file no scan found isn't in any added folder, so it is never deleted.
                        val folder = library.folderOf(source.path) ?: continue
                        files += PlannedFile(id, source.path, folder, stored.sizeBytes ?: 0)
                    }
                    is MediaSource.CachedFile -> downloads += PlannedDownload(id, source.path, stored.sizeBytes ?: 0)
                    is MediaSource.TorrentFile -> torrents += source.infoHash
                    else -> Unit
                }
            }
        }
        val needsAccess = files.map { it.folder }.toSet().filterNot(userFiles::canDelete).toSet()
        return DeletePlan(items, files, downloads, torrents, needsAccess, userFiles.recycles)
    }

    /** The items [id] stands for that play. */
    private suspend fun expand(id: MediaId): List<MediaId> = when (val item = library.item(id)) {
        // A TMDB movie or episode streams with no library item, only sources.
        null -> listOf(id).filter { library.sources(it).isNotEmpty() }
        is Album, is Book -> library.children(id).map { it.id }
        is Artist -> library.tracksBy(id).first().map { it.id }
        is Show -> library.episodesOf(id).first().map { it.id }
        is Season -> library.episodesOf(item.showId, item.number).first().map { it.id }
        else -> listOf(id)
    }

    /**
     * Deletes what [plan] lists. Files in folders that still need access are left, and counted
     * as failed. Call it off the main thread.
     */
    suspend fun run(plan: DeletePlan): DeleteResult {
        release(plan.items)
        val failed = mutableListOf<String>()

        // Downloads first: kept collections holding them stop being kept, or they would download again.
        val streamed = plan.items.filter { id ->
            library.sources(id).any { it.source is MediaSource.CachedFile || it.source is MediaSource.TorrentFile }
        }
        unkeep(streamed)
        plan.downloads.map { it.item }.distinct().forEach(cache::remove)

        var torrents = 0
        removeTorrent?.let { remove ->
            val busy = busyTorrents()
            for (hash in plan.torrents) {
                // Another item still streams from it and isn't downloaded: its pieces stay.
                val needed = library.itemsWithTorrent(hash).any { other ->
                    other !in plan.items && library.sources(other).none { it.source is MediaSource.CachedFile }
                }
                if (needed || hash in busy) continue
                runCatching { remove(hash) }
                    .onSuccess { torrents++ }
                    .onFailure { log("Couldn't remove torrent $hash: ${it.message}") }
            }
        }

        var deleted = 0
        var recycled = 0
        for (file in plan.files) {
            if (file.folder in plan.needsAccess) {
                failed += "${nameOf(file.uri)}: no access to delete in its folder"
                continue
            }
            // Sidecar subtitles first, so a folder left with only them still goes with the video.
            library.sources(file.item).mapNotNull { (it.source as? MediaSource.Subtitle)?.takeUnless { s -> s.online }?.path }
                .forEach { runCatching { userFiles.delete(file.folder, it) } }
            runCatching { userFiles.delete(file.folder, file.uri) }
                .onSuccess {
                    library.forgetScannedFile(file.uri)
                    if (it == Removal.Recycled) recycled++ else deleted++
                }
                .onFailure {
                    failed += "${nameOf(file.uri)}: ${it.message ?: "couldn't delete it"}"
                    log("Couldn't delete ${file.uri}: ${it.message}")
                }
        }
        // A TMDB movie or episode is listed only while downloaded, so a removed download prunes too.
        if (deleted + recycled > 0 || plan.downloads.isNotEmpty()) library.pruneOrphans()
        log("Deleted ${deleted + recycled} files ($recycled recycled), ${plan.downloads.size} downloads, $torrents torrents; ${failed.size} failed")
        return DeleteResult(deleted, recycled, plan.downloads.size, torrents, failed)
    }

    private fun unkeep(items: List<MediaId>) {
        val keys = buildSet {
            for (id in items) {
                when (val item = library.item(id)) {
                    is Track -> item.albumId?.let { add(OfflineKey.album(it)) }
                    is BookPart -> add(OfflineKey.book(item.bookId))
                    else -> Unit
                }
                library.playlistsWith(id).forEach { add(OfflineKey.playlist(it)) }
                add(OfflineKey.item(id))
            }
        }
        keys.forEach { library.setKept(it, false, now()) }
    }

    private fun nameOf(uri: String): String =
        uri.substringAfterLast('/').substringAfterLast('\\').substringAfterLast("%2F").substringAfterLast(':')
}
