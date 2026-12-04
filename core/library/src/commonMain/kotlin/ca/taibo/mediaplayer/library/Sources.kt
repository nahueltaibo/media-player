package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.model.Chapter

/**
 * An audio or video file found in a picked folder. [coverUri] is a cover image next to it, if any.
 * A video carries the URIs of its sidecar [subtitles], and [folders] names the folders from the
 * picked one down to the file's, which can name a show and season, or group a book's files.
 * [bookCoverUri] is a cover or any image in the file's folder, else, for a part folder such as
 * `Book/CD 1/`, in the folder above it, where such a book keeps its cover.
 */
data class AudioFile(
    val uri: String,
    val name: String,
    val sizeBytes: Long,
    val modifiedAtMs: Long,
    val coverUri: String? = null,
    val isVideo: Boolean = false,
    val subtitles: List<String> = emptyList(),
    val folders: List<String> = emptyList(),
    val bookCoverUri: String? = null,
)

/** Lists audio files, and videos where the platform plays them, in a picked folder and its subfolders. */
interface FolderReader {
    /**
     * Every audio and video file in [folder] and below. A name ending in one of [extraExtensions],
     * such as `m4b` for audiobooks, counts as audio whatever its MIME type.
     */
    fun audioFiles(folder: String, extraExtensions: Set<String> = emptySet()): List<AudioFile>

    fun readBytes(uri: String): ByteArray?

    /** A short name for the folder, for Settings. */
    fun label(folder: String): String
}

/** Tags as read from one file; every field may be missing. */
data class AudioTags(
    val title: String? = null,
    val artist: String? = null,
    val albumArtist: String? = null,
    val album: String? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val year: Int? = null,
    val genre: String? = null,
    val durationMs: Long? = null,
)

interface TagReader {
    fun read(file: AudioFile): AudioTags

    /** The embedded cover picture, if the file has one. */
    fun embeddedArtwork(file: AudioFile): ByteArray?
}

/** What a video file says about itself. [codec] is a short name such as `hevc`. */
data class VideoInfo(
    val durationMs: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val hdr: Boolean = false,
    val codec: String? = null,
)

interface VideoReader {
    fun read(file: AudioFile): VideoInfo

    /** A still from [atMs] into the video, as image bytes small enough for a card. */
    fun frame(file: AudioFile, atMs: Long): ByteArray?
}

/** A file's own chapters, from 0 within the file, and its length as the container says. */
data class FileChapters(val durationMs: Long? = null, val chapters: List<Chapter> = emptyList())

/** Reads the chapters an audiobook file holds: MP4 `chpl` and ID3 `CHAP`, where the platform can. */
interface ChapterReader {
    fun read(file: AudioFile): FileChapters
}

/** Stores album covers on disk and returns a URI the image loader and the player can read. */
interface ArtworkStore {
    fun find(key: String): String?

    fun save(key: String, bytes: ByteArray): String?
}

internal val audioExtensions = setOf("mp3", "flac", "m4a", "aac", "ogg", "oga", "opus", "wav", "wma", "alac", "aiff", "aif")

/** Audio that only listen folders read: audiobooks. */
internal val listenOnlyExtensions = setOf("m4b")

internal val coverNames = listOf("cover", "folder", "front", "album")

internal fun isAudioName(name: String, extraExtensions: Set<String> = emptySet()) =
    name.substringAfterLast('.', "").lowercase().let { it in audioExtensions || it in extraExtensions }

internal val videoExtensions = setOf("mp4", "mkv", "webm", "m4v", "mov", "avi")

internal val subtitleExtensions = setOf("srt", "vtt")

/**
 * Whether a file is audio, video or neither. The extension decides first, because some
 * providers report `.m4a` as `video/mp4`; the [mime] type decides only for unknown extensions.
 * [extraExtensions] count as audio too: a provider may call an `.m4b` `audio/mp4`, `video/mp4`
 * or `application/octet-stream`.
 */
internal fun mediaTypeOf(name: String, mime: String, extraExtensions: Set<String> = emptySet()): MediaFileType? {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when {
        ext in audioExtensions -> MediaFileType.Audio
        ext in extraExtensions -> MediaFileType.Audio
        // Not asked for, as in a music folder: an `.m4b` mustn't slip in as `audio/mp4`.
        ext in listenOnlyExtensions -> null
        ext in videoExtensions -> MediaFileType.Video
        ext in subtitleExtensions -> null
        mime.startsWith("audio/") -> MediaFileType.Audio
        mime.startsWith("video/") -> MediaFileType.Video
        else -> null
    }
}

internal enum class MediaFileType { Audio, Video }

/**
 * Sidecar subtitles of [video] among its folder's file names, ignoring case: `clip.srt`, `clip.en.srt`,
 * `clip.en.forced.vtt`. When several videos match, as `Dune.mkv` and `Dune.2021.mkv` both match
 * `Dune.2021.en.srt`, the subtitle goes to the longest name only.
 */
internal fun sidecarsOf(video: String, names: Collection<String>): List<String> {
    fun ext(name: String) = name.substringAfterLast('.', "").lowercase()
    val base = video.substringBeforeLast('.').lowercase()
    val videos = names.filter { ext(it) in videoExtensions }.map { it.substringBeforeLast('.').lowercase() } + base
    return names.filter { n ->
        if (ext(n) !in subtitleExtensions) return@filter false
        val stem = n.substringBeforeLast('.').lowercase()
        videos.filter { stem == it || stem.startsWith("$it.") }.maxByOrNull { it.length } == base
    }.sorted()
}

/** The cover image among a folder's file names, preferring cover.jpg over folder.jpg and so on. */
internal fun pickCover(names: Collection<String>): String? = names
    .filter { it.substringAfterLast('.', "").lowercase() in imageExtensions }
    .map { it to coverNames.indexOf(it.substringBeforeLast('.').lowercase()) }
    .filter { it.second >= 0 }
    .minByOrNull { it.second }
    ?.first

/** A book's cover among a folder's file names: the [pickCover] one, else the first image. */
internal fun pickBookCover(names: Collection<String>): String? = pickCover(names) ?: names
    .filter { it.substringAfterLast('.', "").lowercase() in imageExtensions }
    .minWithOrNull(naturalOrder)

private val imageExtensions = setOf("jpg", "jpeg", "png", "webp")

/** "3/12" and "3" both mean 3. */
internal fun parseNumber(value: String?): Int? = value?.trim()?.substringBefore('/')?.trim()?.toIntOrNull()

internal fun parseYear(value: String?): Int? = value?.trim()?.take(4)?.toIntOrNull()
