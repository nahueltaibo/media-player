package ca.taibo.mediaplayer.streaming

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The cache folder on disk. */
class FileCache(val dir: File) : CacheFiles {
    override fun exists(path: String) = File(path).isFile

    override fun size(path: String) = File(path).length()

    // A rename when the engine's store is on the same disk, else a copy.
    override fun moveIn(from: String, name: String): String {
        dir.mkdirs()
        val target = File(dir, name)
        Files.move(File(from).toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return target.absolutePath
    }

    override fun delete(path: String) {
        File(path).delete()
    }
}

/**
 * Deletes the episode files older versions left in the cache: partial downloads under
 * `downloads`, and finished ones, named after their `pod:ep:` ids. Their library rows are
 * already gone, so nothing else would ever reclaim them.
 *
 * An upgrade sweep for what builds before #65 left behind: it can go once no install predates
 * that change.
 */
fun FileCache.removeEpisodeFiles() {
    File(dir, "downloads").deleteRecursively()
    dir.listFiles { file -> file.isFile && file.name.startsWith(EPISODE_FILE_PREFIX) }?.forEach { it.delete() }
}

private const val EPISODE_FILE_PREFIX = "pod_ep_"
