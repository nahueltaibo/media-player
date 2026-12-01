package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.ScannedFile
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface ScanState {
    data object Idle : ScanState

    data class Scanning(val read: Int, val toRead: Int) : ScanState

    data class Done(val added: Int, val removed: Int, val failed: Int, val elapsedMs: Long) : ScanState
}

/**
 * Keeps the library in step with the picked folders. Only files that are new or whose size or
 * date changed have their tags read, so a rescan of a big unchanged library is quick.
 */
class LibraryScanner(
    private val library: MediaLibrary,
    private val folders: FolderReader,
    private val tags: TagReader,
    private val artwork: ArtworkStore,
    private val now: () -> Long,
) {
    private val _state = MutableStateFlow<ScanState>(ScanState.Idle)
    val state: StateFlow<ScanState> = _state.asStateFlow()
    private val mutex = Mutex()

    /** Scans every folder. Call it from a background dispatcher; concurrent calls run one at a time. */
    suspend fun scan(): ScanState.Done = mutex.withLock {
        val started = now()
        var added = 0
        var removed = 0
        var failed = 0
        val work = library.folderList().map { folder ->
            val known = library.scannedFiles(folder).associateBy { it.uri }
            val found = runCatching { folders.audioFiles(folder) }.getOrElse { emptyList() }.filterNot { it.isVideo }
            val changed = found.filter { file ->
                val seen = known[file.uri]
                seen == null || seen.sizeBytes != file.sizeBytes || seen.modifiedAtMs != file.modifiedAtMs
            }
            val gone = known.keys - found.map { it.uri }.toSet()
            Triple(folder, changed, gone)
        }
        val toRead = work.sumOf { it.second.size }
        var read = 0
        _state.value = ScanState.Scanning(0, toRead)
        val albumArt = mutableMapOf<MediaId, String?>()
        for ((folder, changed, gone) in work) {
            library.batch { gone.forEach(library::forgetScannedFile) }
            removed += gone.size
            // Writes go in chunks, so the library updates on screen while a big first scan runs.
            for (chunk in changed.chunked(CHUNK)) {
                val entries = chunk.mapNotNull { file ->
                    runCatching { file to tags.read(file) }.getOrElse { failed++; null }
                }
                library.batch {
                    for ((file, tagged) in entries) {
                        save(folder, file, tagged, albumArt)
                        added++
                    }
                }
                read += chunk.size
                _state.value = ScanState.Scanning(read, toRead)
            }
        }
        library.pruneOrphans()
        return ScanState.Done(added, removed, failed, now() - started).also { _state.value = it }
    }

    private fun save(folder: String, file: AudioFile, tagged: AudioTags, albumArt: MutableMap<MediaId, String?>) {
        val title = tagged.title.clean() ?: file.name.substringBeforeLast('.')
        val artistName = tagged.artist.clean() ?: UNKNOWN_ARTIST
        val albumArtistName = tagged.albumArtist.clean() ?: artistName
        val albumTitle = tagged.album.clean() ?: UNKNOWN_ALBUM
        val artistId = artistId(artistName)
        val albumArtistId = artistId(albumArtistName)
        val albumId = MediaId("local:album:${key("${albumArtistName.lowercase()}|${albumTitle.lowercase()}")}")
        val cover = albumArt.getOrPut(albumId) { coverFor(albumId, file) }
        val stamp = now()

        library.upsert(Artist(artistId, artistName), stamp)
        if (albumArtistId != artistId) library.upsert(Artist(albumArtistId, albumArtistName), stamp)
        library.upsert(Album(albumId, albumTitle, albumArtistId, albumArtistName, tagged.year, cover), stamp)
        val track = Track(
            id = MediaId("local:track:${key(file.uri)}"),
            title = title,
            artistId = artistId,
            artistName = artistName,
            albumId = albumId,
            albumTitle = albumTitle,
            trackNumber = tagged.trackNumber,
            discNumber = tagged.discNumber,
            genre = tagged.genre.clean(),
            durationMs = tagged.durationMs,
            artworkUrl = cover,
        )
        library.upsert(track, stamp)
        library.addSource(track.id, StoredSource(MediaSource.UserFile(file.uri), file.sizeBytes, pinned = false, stamp))
        library.saveScannedFile(folder, ScannedFile(file.uri, file.sizeBytes, file.modifiedAtMs, track.id))
    }

    // An album's cover: one already stored, else the file's embedded picture, else cover.jpg beside it.
    private fun coverFor(album: MediaId, file: AudioFile): String? {
        val key = album.value.substringAfterLast(':')
        artwork.find(key)?.let { return it }
        val bytes = runCatching { tags.embeddedArtwork(file) }.getOrNull()
            ?: file.coverUri?.let { runCatching { folders.readBytes(it) }.getOrNull() }
            ?: return null
        return artwork.save(key, bytes)
    }

    companion object {
        const val UNKNOWN_ARTIST = "Unknown artist"
        const val UNKNOWN_ALBUM = "Unknown album"
        private const val CHUNK = 100

        fun artistId(name: String) = MediaId("local:artist:${key(name.lowercase())}")

        private fun String?.clean() = this?.trim()?.takeIf { it.isNotEmpty() }

        /** A stable 64-bit FNV-1a hash in hex: ids that survive rescans without a crypto library. */
        fun key(value: String): String {
            var hash = -0x340d631b7bdddcdbL
            for (byte in value.encodeToByteArray()) {
                hash = hash xor (byte.toLong() and 0xff)
                hash *= 0x100000001b3L
            }
            return hash.toULong().toString(16).padStart(16, '0')
        }
    }
}
