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
}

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
