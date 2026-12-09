package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.ScannedFile
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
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
 * and nothing without one. Listen folders give books, their files grouped by [groupBooks]; a
 * book with any file new, changed or gone is read again whole, its chapters through [chapters].
 */
class LibraryScanner(
    private val library: MediaLibrary,
    private val folders: FolderReader,
    private val tags: TagReader,
    private val artwork: ArtworkStore,
    private val video: VideoReader? = null,
    private val chapters: ChapterReader? = null,
    private val log: (String) -> Unit = {},
    private val now: () -> Long,
) {
    private val _state = MutableStateFlow<ScanState>(ScanState.Idle)
    val state: StateFlow<ScanState> = _state.asStateFlow()
    private val mutex = Mutex()

    private class FolderWork(
        val folder: String,
        val found: List<AudioFile>,
        val changed: List<AudioFile>,
        val gone: Set<String>,
        /** For a listen folder, the books to read again. [changed] is then empty. */
        val books: List<BookGroup> = emptyList(),
        /** Saved downloads to give back to their catalog items. */
        val reclaimed: List<Pair<AudioFile, MediaId>> = emptyList(),
    )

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
        val saved = library.savedDownloads()
        val work = library.folderList().map { (folder, kind) ->
            val known = library.scannedFiles(folder).associateBy { it.uri }
            // A folder gives only its kind's files: those that stop matching are forgotten as gone.
            val extra = if (kind == FolderKind.Listen) BOOK_EXTENSIONS else emptySet()
            val found = runCatching { folders.audioFiles(folder, extra) }.getOrElse { unreachable++; emptyList() }
                .filter {
                    when (kind) {
                        FolderKind.Music, FolderKind.Listen -> !it.isVideo
                        FolderKind.Watch -> it.isVideo && video != null
                    }
                }
            val gone = known.keys - found.map { it.uri }.toSet()
            // A download the app saved here belongs to its catalog item: the scan only notices it gone.
            // One an earlier scan read as the user's own, as when it ran while the file was being
            // saved, goes back to its item, and the item that scan made is pruned.
            val owners = found.associate { file -> file.uri to downloadOwner(file, known[file.uri], saved) }
            val own = found.filter { owners[it.uri] == null }
            val reclaimed = found.mapNotNull { file ->
                owners[file.uri]?.takeIf { it != known[file.uri]?.trackId }?.let { file to it }
            }
            val changed = own.filter { file ->
                val seen = known[file.uri]
                seen == null || seen.sizeBytes != file.sizeBytes || seen.modifiedAtMs != file.modifiedAtMs
            }
            if (kind == FolderKind.Listen) {
                FolderWork(folder, own, emptyList(), gone, booksToRead(folder, own, changed.map { it.uri }.toSet(), known), reclaimed)
            } else {
                FolderWork(folder, own, changed, gone, reclaimed = reclaimed)
            }
        }
        val toRead = work.sumOf { w -> w.changed.size + w.books.sumOf { it.files.size } }
        var read = 0
        _state.value = ScanState.Scanning(0, toRead)
        val albumArt = mutableMapOf<MediaId, String?>()
        val posters = mutableMapOf<MediaId, String?>()
        for (w in work) {
            library.batch {
                w.gone.forEach(library::forgetScannedFile)
                for ((file, owner) in w.reclaimed) reclaim(w.folder, file, owner)
            }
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
            for (book in w.books) {
                val (written, failures) = readBook(w.folder, book)
                added += written
                failed += failures
                read += book.files.size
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

    /**
     * The books of a listen folder to read again: those with a file in [changed], or whose parts
     * differ from what the library holds, as when a file went or moved to another book. A file
     * skipped before and unchanged since isn't expected among the parts.
     */
    private fun booksToRead(folder: String, found: List<AudioFile>, changed: Set<String>, known: Map<String, ScannedFile>): List<BookGroup> {
        val skipped = known.values.filter { it.trackId.value.startsWith(SKIPPED_PREFIX) }.map { it.uri }.toSet()
        return groupBooks(found).filter { book ->
            book.files.any { it.uri in changed } ||
                library.children(bookId(folder, book)).map { it.id } != book.files.filterNot { it.uri in skipped }.map { partId(it) }
        }
    }

    private class PartRead(val file: AudioFile, val tags: AudioTags, val durationMs: Long, val chapters: FileChapters)

    /** Reads every file of [book] and writes it whole. Returns the parts written and the files that failed. */
    private fun readBook(folder: String, book: BookGroup): Pair<Int, Int> {
        var failed = 0
        // Files with no length: remembered, so the book isn't read again until one changes. A read
        // error may pass, as a provider's IO can, so that file is tried again next scan.
        val noLength = mutableListOf<AudioFile>()
        val parts = book.files.mapNotNull { file ->
            val read = runCatching {
                val tagged = tags.read(file)
                val own = chapters?.let { r -> runCatching { r.read(file) }.getOrNull() } ?: FileChapters()
                val duration = tagged.durationMs?.takeIf { it > 0 } ?: own.durationMs?.takeIf { it > 0 }
                if (duration == null) {
                    log("Skipped ${file.name}: its length is unknown")
                    noLength += file
                    null
                } else {
                    PartRead(file, tagged, duration, own)
                }
            }.getOrElse {
                log("Skipped ${file.name}: ${it.message}")
                null
            }
            if (read == null) failed++
            read
        }
        if (noLength.isNotEmpty()) {
            library.batch {
                noLength.forEach {
                    library.saveScannedFile(folder, ScannedFile(it.uri, it.sizeBytes, it.modifiedAtMs, MediaId(SKIPPED_PREFIX + partId(it).value)))
                }
            }
        }
        if (parts.isEmpty()) return 0 to failed

        val id = bookId(folder, book)
        val name = book.file?.let { book.files.single().name.substringBeforeLast('.') }
            ?: book.path.lastOrNull()
            ?: folders.label(folder).trimEnd('/').substringAfterLast('/').substringAfterLast(':')
        val title = mostCommon(parts.map { it.tags.album.clean() }) ?: bookTitleOf(name)
        // An `Author/Title/` layout names the author when the tags don't.
        val author = mostCommon(parts.map { it.tags.albumArtist.clean() })
            ?: mostCommon(parts.map { it.tags.artist.clean() })
            ?: book.path.takeIf { book.file == null && it.size >= 2 }?.let { it[it.size - 2] }
        val cover = bookCover(id, parts.first().file)
        val stamp = now()
        val bookParts = parts.mapIndexed { i, p ->
            BookPart(
                partId(p.file), p.tags.title.clean() ?: p.file.name.substringBeforeLast('.'), id, title, author, i,
                p.durationMs, cover,
            )
        }
        val chapterList = bookChapters(
            parts.map { PartChapters(it.durationMs, it.chapters.chapters, it.tags.title.clean() ?: partTitleOf(it.file.name)) },
        )
        library.batch {
            library.upsert(Book(id, title, author, chapterList, parts.sumOf { it.durationMs }, cover), stamp)
            bookParts.zip(parts).forEach { (part, read) ->
                library.upsert(part, stamp)
                library.addSource(part.id, StoredSource(MediaSource.UserFile(read.file.uri), read.file.sizeBytes, pinned = false, stamp))
                library.saveScannedFile(folder, ScannedFile(read.file.uri, read.file.sizeBytes, read.file.modifiedAtMs, part.id))
            }
        }
        return parts.size to failed
    }

    // A book's cover: one already stored, else the first part's embedded picture, else an image beside it.
    private fun bookCover(book: MediaId, first: AudioFile): String? {
        val key = book.value.substringAfterLast(':')
        artwork.find(key)?.let { return it }
        val bytes = runCatching { tags.embeddedArtwork(first) }.getOrNull()
            ?: first.bookCoverUri?.let { runCatching { folders.readBytes(it) }.getOrNull() }
            ?: return null
        return artwork.save(key, bytes)
    }

    private fun readVideo(file: AudioFile, reader: VideoReader): Entry.Video {
        val info = reader.read(file)
        return Entry.Video(file, info, frameFor(key(file.uri), file, info))
    }

    /**
     * The catalog item [file] was saved for as a download, or null for the user's own file: as
     * [seen] by a scan before, as the library links it, or by the name the cache gave it.
     */
    private fun downloadOwner(file: AudioFile, seen: ScannedFile?, saved: Map<String, MediaId>): MediaId? =
        seen?.trackId?.takeIf(::isSavedDownload) ?: saved[file.uri] ?: if (file.isVideo) cachedVideoName(file.name) else null

    private fun reclaim(folder: String, file: AudioFile, owner: MediaId) {
        library.saveScannedFile(folder, ScannedFile(file.uri, file.sizeBytes, file.modifiedAtMs, owner))
        val source = MediaSource.UserFile(file.uri)
        if (library.sources(owner).none { it.source == source }) {
            library.addSource(owner, StoredSource(source, file.sizeBytes, pinned = false, now()))
        }
        log("Gave ${file.name} back to $owner")
    }

    private fun saveVideo(folder: String, entry: Entry.Video, posters: MutableMap<MediaId, String?>) {
        val file = entry.file
        // Saved as a download while the scan read it: it is the catalog item's, not a new movie.
        library.savedDownloadOf(file.uri)?.let { return reclaim(folder, file, it) }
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

        /** Read from listen folders only, so a music folder never lists an audiobook. */
        private val BOOK_EXTENSIONS = listenOnlyExtensions

        /** A scanned file's track id when the file was skipped: no item has it, so nothing treats it as one. */
        private const val SKIPPED_PREFIX = "skipped:"

        /**
         * The TMDB movie or episode a video file is for when it still has the name the cache gave
         * it, as "tmdb_episode_1399_1_3.mkv", or that name with a copy number, as "... (2).mkv".
         */
        fun cachedVideoName(name: String): MediaId? {
            val m = CACHED_VIDEO.matchEntire(name) ?: return null
            return MediaId("tmdb:" + m.groupValues[1].replace('_', ':'))
        }

        private val CACHED_VIDEO = Regex("tmdb_(movie_\\d+|episode_\\d+_\\d+_\\d+)(?: \\(\\d+\\))?\\.[A-Za-z0-9]{1,5}")

        /** Whether a scanned file is a download saved for a catalog item, rather than one the scan read. */
        internal fun isSavedDownload(id: MediaId) = !id.value.startsWith("local:") && !id.value.startsWith(SKIPPED_PREFIX)

        /** A book's id: its directory, or its file when it is one loose file. Renaming the folder makes a new book. */
        internal fun bookId(folder: String, book: BookGroup) = MediaId("local:book:${key(book.key(folder))}")

        internal fun partId(file: AudioFile) = MediaId("local:part:${key(file.uri)}")

        /** The value most parts share, the first one's on a tie; null when none has one. */
        private fun mostCommon(values: List<String?>): String? =
            values.filterNotNull().groupingBy { it }.eachCount().entries.maxByOrNull { it.value }?.key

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
