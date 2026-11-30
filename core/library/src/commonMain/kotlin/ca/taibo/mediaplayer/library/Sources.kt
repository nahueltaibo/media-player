package ca.taibo.mediaplayer.library

/** An audio file found in a picked folder. [coverUri] is a cover image next to it, if any. */
data class AudioFile(
    val uri: String,
    val name: String,
    val sizeBytes: Long,
    val modifiedAtMs: Long,
    val coverUri: String? = null,
)

/** Lists audio files in a picked folder and its subfolders. */
interface FolderReader {
    fun audioFiles(folder: String): List<AudioFile>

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

/** Stores album covers on disk and returns a URI the image loader and the player can read. */
interface ArtworkStore {
    fun find(key: String): String?

    fun save(key: String, bytes: ByteArray): String?
}

internal val audioExtensions = setOf("mp3", "flac", "m4a", "aac", "ogg", "oga", "opus", "wav", "wma", "alac", "aiff", "aif")

internal val coverNames = listOf("cover", "folder", "front", "album")

internal fun isAudioName(name: String) = name.substringAfterLast('.', "").lowercase() in audioExtensions

/** The cover image among a folder's file names, preferring cover.jpg over folder.jpg and so on. */
internal fun pickCover(names: Collection<String>): String? = names
    .filter { it.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "webp") }
    .map { it to coverNames.indexOf(it.substringBeforeLast('.').lowercase()) }
    .filter { it.second >= 0 }
    .minByOrNull { it.second }
    ?.first

/** "3/12" and "3" both mean 3. */
internal fun parseNumber(value: String?): Int? = value?.trim()?.substringBefore('/')?.trim()?.toIntOrNull()

internal fun parseYear(value: String?): Int? = value?.trim()?.take(4)?.toIntOrNull()
