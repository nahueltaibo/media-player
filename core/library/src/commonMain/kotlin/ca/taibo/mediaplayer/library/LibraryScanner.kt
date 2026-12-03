package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.ScannedFile
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Season
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.model.VideoQuality
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface ScanState {
    data object Idle : ScanState

    data class Scanning(val read: Int, val toRead: Int) : ScanState

    /** [unreachable] counts folders that couldn't be listed, such as on a removed SD card. */
    data class Done(val added: Int, val removed: Int, val failed: Int, val elapsedMs: Long, val unreachable: Int = 0) : ScanState
}

/**
 * Keeps the library in step with the picked folders. Only files that are new or whose size or
 * date changed have their tags read, so a rescan of a big unchanged library is quick. Music
 * folders give tracks; watch folders give movies and episodes when there is a [video] reader,
 * and nothing without one.
 */
class LibraryScanner(
    private val library: MediaLibrary,
    private val folders: FolderReader,
    private val tags: TagReader,
    private val artwork: ArtworkStore,
    private val video: VideoReader? = null,
    private val now: () -> Long,
) {
    private val _state = MutableStateFlow<ScanState>(ScanState.Idle)
    val state: StateFlow<ScanState> = _state.asStateFlow()
    private val mutex = Mutex()

    private class FolderWork(val folder: String, val found: List<AudioFile>, val changed: List<AudioFile>, val gone: Set<String>)

    private sealed interface Entry {
        class Audio(val file: AudioFile, val tags: AudioTags) : Entry

        class Video(val file: AudioFile, val info: VideoInfo, val still: String?) : Entry
    }

    /** Scans every folder. Call it from a background dispatcher; concurrent calls run one at a time. */
    suspend fun scan(): ScanState.Done = mutex.withLock {
        val started = now()
        var added = 0
        var removed = 0
        var failed = 0
        var unreachable = 0
        val work = library.folderList().map { (folder, kind) ->
            val known = library.scannedFiles(folder).associateBy { it.uri }
            // A folder gives only its kind's files: those that stop matching are forgotten as gone.
            val found = runCatching { folders.audioFiles(folder) }.getOrElse { unreachable++; emptyList() }
                .filter { if (kind == FolderKind.Music) !it.isVideo else it.isVideo && video != null }
            val changed = found.filter { file ->
                val seen = known[file.uri]
                seen == null || seen.sizeBytes != file.sizeBytes || seen.modifiedAtMs != file.modifiedAtMs
            }
            FolderWork(folder, found, changed, known.keys - found.map { it.uri }.toSet())
        }
        val toRead = work.sumOf { it.changed.size }
        var read = 0
        _state.value = ScanState.Scanning(0, toRead)
        val albumArt = mutableMapOf<MediaId, String?>()
        val posters = mutableMapOf<MediaId, String?>()
        for (w in work) {
            library.batch { w.gone.forEach(library::forgetScannedFile) }
            removed += w.gone.size
            // Writes go in chunks, so the library updates on screen while a big first scan runs.
            for (chunk in w.changed.chunked(CHUNK)) {
                val entries = chunk.mapNotNull { file ->
                    runCatching {
                        val reader = video
                        if (file.isVideo && reader != null) readVideo(file, reader) else Entry.Audio(file, tags.read(file))
                    }.getOrElse { failed++; null }
                }
                // Reads and frame grabs happen above, so the write transaction stays short.
                library.batch {
                    for (entry in entries) {
                        when (entry) {
                            is Entry.Audio -> save(w.folder, entry.file, entry.tags, albumArt)
                            is Entry.Video -> saveVideo(w.folder, entry, posters)
                        }
                        added++
                    }
                }
                read += chunk.size
                _state.value = ScanState.Scanning(read, toRead)
            }
            // Adding or deleting a sidecar leaves the video unchanged, so every video is checked, and
            // only those whose sidecars differ are rewritten.
            val videos = w.found.filter { it.isVideo }
            if (videos.isNotEmpty()) {
                val ids = library.scannedFiles(w.folder).associate { it.uri to it.trackId }
                val stale = videos.mapNotNull { v -> ids[v.uri]?.let { it to v.subtitles } }.filter { (id, paths) ->
                    library.sources(id).mapNotNull { (it.source as? MediaSource.Subtitle)?.takeUnless { s -> s.online }?.path }
                        .toSet() != paths.toSet()
                }
                if (stale.isNotEmpty()) library.batch { stale.forEach { (id, paths) -> library.setSubtitles(id, paths, now()) } }
            }
        }
        library.pruneOrphans()
        return ScanState.Done(added, removed, failed, now() - started, unreachable).also { _state.value = it }
    }

    private fun readVideo(file: AudioFile, reader: VideoReader): Entry.Video {
        val info = reader.read(file)
        return Entry.Video(file, info, frameFor(key(file.uri), file, info))
    }

    private fun saveVideo(folder: String, entry: Entry.Video, posters: MutableMap<MediaId, String?>) {
        val file = entry.file
        val info = entry.info
        val name = parseVideoName((file.folders + file.name).joinToString("/"))
        // A letterboxed 1920x800 film is still 1080p, so a landscape width counts too.
        val (width, height) = info.width to info.height
        val lines = (if (width != null && height != null && width > height) maxOf(height, width * 9 / 16) else height)?.takeIf { it > 0 }
        val quality = VideoQuality(lines ?: name.resolution, info.hdr || name.hdr, info.codec ?: name.codec)
            .takeIf { it.height != null || it.hdr || it.codec != null }
        val stamp = now()
        val fileKey = key(file.uri)
        val season = name.season
        val number = name.episode
        val item: Playable = if (season != null && number != null) {
            // Same-named shows of different years stay apart; TMDB matching joins a show split across names.
            val show = listOfNotNull(name.title.lowercase(), name.year).joinToString("|")
            val showId = MediaId("local:show:${key(show)}")
            val id = MediaId("local:episode:$fileKey")
            val still = entry.still
            val existing = library.item(showId) as? Show
            // The show's poster is the first episode still found for it, kept across scans.
            val poster = posters[showId] ?: (existing?.artworkUrl ?: still).also { posters[showId] = it }
            library.upsert(Show(showId, existing?.title ?: name.title, name.year ?: existing?.year, artworkUrl = poster), stamp)
            library.upsert(Season(MediaId("local:season:${key("$show|$season")}"), showId, season), stamp)
            Episode(
                id, name.episodeTitle ?: "Episode $number", showId, season, number, info.durationMs, still,
                showTitle = existing?.title ?: name.title, quality = quality,
            )
        } else {
            Movie(
                MediaId("local:movie:$fileKey"), name.title, name.year, durationMs = info.durationMs,
                artworkUrl = entry.still, quality = quality,
            )
        }
        library.upsert(item, stamp)
        library.addSource(item.id, StoredSource(MediaSource.UserFile(file.uri), file.sizeBytes, pinned = false, stamp))
        library.saveScannedFile(folder, ScannedFile(file.uri, file.sizeBytes, file.modifiedAtMs, item.id))
    }

    // A still from a tenth of the way in, grabbed once: a stored one is never replaced.
    private fun frameFor(key: String, file: AudioFile, info: VideoInfo): String? =
        artwork.find(key) ?: frameBytes(file, info)?.let { artwork.save(key, it) }

    private fun frameBytes(file: AudioFile, info: VideoInfo): ByteArray? =
        runCatching { video?.frame(file, (info.durationMs ?: 0) / 10) }.getOrNull()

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
