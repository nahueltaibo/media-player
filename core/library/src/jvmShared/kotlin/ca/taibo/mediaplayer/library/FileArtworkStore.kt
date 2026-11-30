package ca.taibo.mediaplayer.library

import java.io.File

/**
 * Album covers as files in [dir], capped at [maxBytes]. When a save goes over the cap, the
 * covers used least recently go first; [find] counts as a use.
 */
class FileArtworkStore(private val dir: File, private val maxBytes: Long = 200L * 1024 * 1024) : ArtworkStore {
    override fun find(key: String): String? {
        val file = File(dir, "$key.img")
        if (!file.exists()) return null
        file.setLastModified(System.currentTimeMillis())
        return file.toURI().toString()
    }

    override fun save(key: String, bytes: ByteArray): String? = runCatching {
        dir.mkdirs()
        val file = File(dir, "$key.img")
        file.writeBytes(bytes)
        trim(keep = file)
        file.toURI().toString()
    }.getOrNull()

    private fun trim(keep: File) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes) break
            if (file == keep) continue
            total -= file.length()
            file.delete()
        }
    }
}
