package ca.taibo.mediaplayer

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.db.LibraryFolder
import java.io.File

/**
 * Where the engine keeps torrents while they download, and the cache its finished streams: the
 * app's own folder on the storage that holds the user's media folders, so a phone whose folders
 * are on an SD card downloads to the card, not to its internal storage. Watch folders count
 * first, being the largest downloads, then Music and Listen. Internal storage when the folders
 * are there, when none is added, or while the card is out.
 *
 * Read at launch: a folder added on another volume takes effect on the next one.
 */
internal fun mediaVolumeDir(context: Context, folders: List<LibraryFolder>): File {
    val internal = context.noBackupFilesDir
    val volume = volumeOfFolders(folders) ?: return internal
    val dir = context.getExternalFilesDirs(null).filterNotNull().firstOrNull { it.path.startsWith("/storage/$volume/") }
        ?: return internal
    val usable = Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED && (dir.isDirectory || dir.mkdirs())
    return if (usable) dir else internal
}

/** The volume id of the first media folder, as `1234-ABCD` for an SD card; null for internal storage or no folder. */
internal fun volumeOfFolders(folders: List<LibraryFolder>): String? {
    val first = folders.sortedBy { listOf(FolderKind.Watch, FolderKind.Music, FolderKind.Listen).indexOf(it.kind) }.firstOrNull()
        ?: return null
    val uri = Uri.parse(first.uri)
    if (uri.authority != EXTERNAL_STORAGE) return null
    val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
    return id.substringBefore(':').takeIf { it.isNotEmpty() && it != "primary" && it != "home" }
}

private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"
