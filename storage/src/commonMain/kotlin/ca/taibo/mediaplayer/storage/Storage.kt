package ca.taibo.mediaplayer.storage

import ca.taibo.mediaplayer.model.Song
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.Serializable

@Serializable
sealed interface StorageMode {
    @Serializable
    data object KeepAll : StorageMode

    @Serializable
    data class FitCap(val capBytes: Long) : StorageMode
}

/** A file the app downloaded. Files the user added are never one of these. */
data class StoredDownload(
    val path: String,
    val sizeBytes: Long,
    val plays: Int,
    val lastPlayedAt: Long?,
    val addedAt: Long,
)

class DoesNotFitException(message: String) : Exception(message)

/**
 * Downloads to delete so [incomingBytes] fits under the cap: fewest plays first,
 * then least recently played, then oldest. Empty in keep-everything mode.
 */
fun pickEvictions(downloads: List<StoredDownload>, mode: StorageMode, incomingBytes: Long): List<StoredDownload> {
    val cap = (mode as? StorageMode.FitCap)?.capBytes ?: return emptyList()
    if (incomingBytes > cap) throw DoesNotFitException("This file is bigger than the whole storage limit")
    var used = downloads.sumOf { it.sizeBytes }
    val order = downloads.sortedWith(
        compareBy<StoredDownload>({ it.plays }, { it.lastPlayedAt ?: Long.MIN_VALUE }, { it.addedAt }),
    )
    val evict = mutableListOf<StoredDownload>()
    for (candidate in order) {
        if (used + incomingBytes <= cap) break
        evict += candidate
        used -= candidate.sizeBytes
    }
    return evict
}

/** The library's record of app downloads. */
interface DownloadIndex {
    suspend fun downloads(): List<StoredDownload>
    suspend fun register(path: String, sizeBytes: Long, song: Song)
    suspend fun forget(path: String)
}

class StorageManager(
    private val index: DownloadIndex,
    private val downloadDir: () -> String,
    private val mode: () -> StorageMode,
) {
    /**
     * Moves a finished download into the download folder, evicting what the
     * storage rule says must go first. Returns the file's new path.
     */
    suspend fun admit(tempPath: String, song: Song, extension: String): String {
        val size = SystemFileSystem.metadataOrNull(Path(tempPath))?.size ?: 0
        for (old in pickEvictions(index.downloads(), mode(), size)) {
            runCatching { SystemFileSystem.delete(Path(old.path), mustExist = false) }
            index.forget(old.path)
        }
        val target = targetPath(song, extension)
        Path(target).parent?.let { SystemFileSystem.createDirectories(it) }
        moveOrCopy(Path(tempPath), Path(target))
        index.register(target, size, song)
        return target
    }

    suspend fun remaining(): Long? {
        val cap = (mode() as? StorageMode.FitCap)?.capBytes ?: return null
        return cap - index.downloads().sumOf { it.sizeBytes }
    }

    private fun targetPath(song: Song, extension: String): String {
        val dir = downloadDir().trimEnd('/', '\\')
        val artist = safeName(song.artist ?: "Unknown artist")
        val album = safeName(song.album ?: "Singles")
        val base = "$dir/$artist/$album/${safeName(song.title)}"
        var candidate = "$base.$extension"
        var n = 2
        while (SystemFileSystem.exists(Path(candidate))) candidate = "$base (${n++}).$extension"
        return candidate
    }

    private fun moveOrCopy(from: Path, to: Path) {
        try {
            SystemFileSystem.atomicMove(from, to)
        } catch (e: Exception) {
            SystemFileSystem.source(from).buffered().use { src ->
                SystemFileSystem.sink(to).buffered().use { it.transferFrom(src) }
            }
            SystemFileSystem.delete(from, mustExist = false)
        }
    }
}

private val unsafe = Regex("""[\\/:*?"<>|\x00-\x1F]""")

fun safeName(value: String): String = value.replace(unsafe, "_").trim().trimEnd('.').take(80).ifEmpty { "_" }
