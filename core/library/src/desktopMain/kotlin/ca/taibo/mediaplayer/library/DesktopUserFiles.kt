package ca.taibo.mediaplayer.library

import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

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

    // A rename on the same drive; across drives a copy to a temporary name first, so a scan or
    // player never sees half a file under the real one.
    override fun save(folder: String, dirs: List<String>, name: String, from: String): SavedFile {
        val root = File(folder).canonicalFile
        if (!root.isDirectory) throw IOException("$folder isn't there")
        // Built on the folder as added, so the path matches what a scan of it reports.
        val dir = dirs.fold(File(folder)) { d, part -> File(d, safeFileName(part)) }
        if (dir.canonicalFile != root && !isInside(dir.canonicalFile, root)) throw IOException("$name would land outside $folder")
        val source = File(from)
        if (!source.isFile) throw IOException("${source.name} isn't there")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Couldn't make ${dir.name}")
        val target = freeName(dir, name)
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            val part = File(dir, ".${target.name}.part")
            try {
                Files.copy(source.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING)
                Files.move(part.toPath(), target.toPath())
            } catch (copy: IOException) {
                part.delete()
                throw copy
            }
            source.delete()
        }
        return SavedFile(target.path, target.length(), target.lastModified())
    }

    private fun freeName(dir: File, name: String): File {
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
        var n = 1
        var file = File(dir, name)
        while (file.exists()) file = File(dir, "$base (${++n})$ext")
        return file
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

/**
 * Where the engine keeps torrents on the desktop: a hidden [TORRENT_FOLDER_NAME] folder inside
 * the user's first media folder it can write to (Watch first), so downloads fill the drive the
 * user picked rather than the one holding their profile. [fallback] when there is none.
 */
fun torrentDir(folders: List<ca.taibo.mediaplayer.db.LibraryFolder>, fallback: File): File {
    val folder = folders.sortedBy { torrentFolderOrder(it.kind) }
        .map { File(it.uri) }
        .firstOrNull { it.isDirectory && it.canWrite() }
        ?: return fallback
    val dir = File(folder, TORRENT_FOLDER_NAME)
    if (!dir.isDirectory && !dir.mkdirs()) return fallback
    // A leading dot hides it elsewhere; Windows needs the attribute.
    runCatching { Files.setAttribute(dir.toPath(), "dos:hidden", true) }
    return dir
}
