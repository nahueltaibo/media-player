package ca.taibo.mediaplayer.library

/** How a file in one of the user's folders went. */
enum class Removal {
    /** Into the system's recycle bin, where the user can get it back. */
    Recycled,

    /** For good. */
    Deleted,
}

/**
 * Deletes files in the folders the user added, when the user asks. Every call names the added
 * folder the file must sit inside: a file outside it is refused, whatever its path says.
 */
interface UserFiles {
    /** Deleted files go to the system's recycle bin rather than away for good. */
    val recycles: Boolean

    /** Whether the app may delete in [folder]. On Android the user must have granted write access. */
    fun canDelete(folder: String): Boolean

    /**
     * Deletes [uri], which sits inside [folder], then each folder above it left holding only
     * [isLeftoverName] files, up to but never [folder] itself. A file already gone counts as
     * deleted. Throws when the file can't be deleted.
     */
    fun delete(folder: String, uri: String): Removal

    /**
     * Copies [from], a file of the app's own on this device, into [folder] under the folders
     * [dirs], made where missing, as [name]; then deletes [from]. A name already taken gets a
     * number. Returns the new file as a scan of [folder] reports it. Throws when it can't be
     * written, leaving [from] where it was.
     */
    fun save(folder: String, dirs: List<String>, name: String, from: String): SavedFile =
        throw UnsupportedOperationException("Saving into folders isn't supported here")
}

/**
 * The folder inside one of the user's media folders where the engine keeps torrents while they
 * download. Scans skip it, so half-saved files never show up as media.
 */
const val TORRENT_FOLDER_NAME = ".torrents"

/** The media folders to keep torrents in, best first: videos are the largest downloads, then music, then books. */
fun torrentFolderOrder(kind: ca.taibo.mediaplayer.model.FolderKind): Int = when (kind) {
    ca.taibo.mediaplayer.model.FolderKind.Watch -> 0
    ca.taibo.mediaplayer.model.FolderKind.Music -> 1
    ca.taibo.mediaplayer.model.FolderKind.Listen -> 2
}

/** A file written into one of the user's folders, as a scan reports it. */
data class SavedFile(val uri: String, val sizeBytes: Long, val modifiedAtMs: Long)

/**
 * [name] made safe as one file or folder name on every system the files may reach, FAT32 SD
 * cards and Windows included: no path separators or reserved characters, no trailing dots or
 * spaces, and not too long. Blank names give [fallback].
 */
fun safeFileName(name: String, fallback: String = "Untitled"): String {
    val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .trimEnd('.', ' ')
    val short = if (cleaned.length > MAX_NAME) cleaned.take(MAX_NAME).trimEnd('.', ' ') else cleaned
    return short.ifEmpty { fallback }
}

private const val MAX_NAME = 120

/** A platform that can't delete the user's files. */
object NoUserFiles : UserFiles {
    override val recycles = false

    override fun canDelete(folder: String) = false

    override fun delete(folder: String, uri: String): Removal = throw UnsupportedOperationException("Deleting files isn't supported here")
}

/**
 * Files a media folder keeps beside its media that mean nothing once the media is gone: covers,
 * subtitles, release notes, checksums and the system's own thumbnails.
 */
fun isLeftoverName(name: String): Boolean {
    val lower = name.lowercase()
    return lower in LEFTOVER_NAMES || lower.substringAfterLast('.', "") in LEFTOVER_EXTENSIONS
}

private val LEFTOVER_NAMES = setOf("thumbs.db", "desktop.ini", ".ds_store", ".nomedia")

private val LEFTOVER_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "webp", "gif", "bmp",
    "srt", "sub", "idx", "ass", "ssa", "vtt",
    "nfo", "txt", "sfv", "md5", "url", "cue", "log", "m3u", "m3u8", "torrent",
)
