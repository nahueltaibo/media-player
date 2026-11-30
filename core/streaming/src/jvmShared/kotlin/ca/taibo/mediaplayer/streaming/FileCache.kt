package ca.taibo.mediaplayer.streaming

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The cache folder on disk. */
class FileCache(private val dir: File) : CacheFiles {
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
