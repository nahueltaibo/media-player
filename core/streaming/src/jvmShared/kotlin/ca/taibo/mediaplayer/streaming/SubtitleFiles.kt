package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import java.io.File

// A download is saved before it is listed, so recent files are spared while one may be under way.
private const val SPARE_MS = 60 * 60 * 1000L

/** Deletes downloaded subtitles under [dir] that no video lists any more, as once its file is gone. */
fun pruneSubtitleFiles(library: MediaLibrary, dir: File, nowMs: Long) {
    val kept = library.downloadedSubtitles().map { File(it).absoluteFile }.toSet()
    dir.listFiles()?.filter { it.isDirectory }?.forEach { folder ->
        folder.listFiles()?.filter { it.absoluteFile !in kept && nowMs - it.lastModified() > SPARE_MS }?.forEach { it.delete() }
        if (folder.list()?.isEmpty() == true) folder.delete()
    }
}
