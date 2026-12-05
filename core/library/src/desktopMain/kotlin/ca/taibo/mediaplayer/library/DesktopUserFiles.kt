package ca.taibo.mediaplayer.library

import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.io.File
import java.io.IOException

/**
 * Deletes files in folders picked on the desktop. With a [trash], as on Windows, they go to the
 * Recycle Bin; a file the bin refuses, as on some network drives, fails rather than going for good.
 */
class DesktopUserFiles(private val trash: ((File) -> Boolean)? = systemTrash()) : UserFiles {
    override val recycles get() = trash != null

    override fun canDelete(folder: String) = File(folder).let { it.isDirectory && it.canWrite() }

    override fun delete(folder: String, uri: String): Removal {
        val root = File(folder).canonicalFile
        // Canonical paths resolve links and "..", so a path can't reach outside the folder.
        val file = File(uri).canonicalFile
        if (!isInside(file, root)) throw IOException("${file.name} isn't inside $folder")
        if (!file.exists()) return Removal.Deleted
        if (!file.isFile) throw IOException("${file.name} isn't a file")
        val how = remove(file)
        var dir = file.parentFile
        while (dir != null && isInside(dir, root)) {
            val left = dir.listFiles() ?: break
            if (left.any { it.isDirectory || !isLeftoverName(it.name) }) break
            remove(dir)
            dir = dir.parentFile
        }
        return how
    }

    private fun isInside(file: File, root: File) = file != root && file.toPath().startsWith(root.toPath())

    private fun remove(file: File): Removal {
        val bin = trash
        if (bin != null) {
            if (bin(file)) return Removal.Recycled
            throw IOException("Couldn't move ${file.name} to the Recycle Bin")
        }
        if (!file.deleteRecursively()) throw IOException("Couldn't delete ${file.name}")
        return Removal.Deleted
    }

    companion object {
        /** The system's recycle bin, where Java can reach one; null otherwise. */
        fun systemTrash(): ((File) -> Boolean)? {
            val desktop = runCatching {
                if (GraphicsEnvironment.isHeadless() || !Desktop.isDesktopSupported()) null else Desktop.getDesktop()
            }.getOrNull() ?: return null
            if (!desktop.isSupported(Desktop.Action.MOVE_TO_TRASH)) return null
            return { file -> desktop.moveToTrash(file) }
        }
    }
}
