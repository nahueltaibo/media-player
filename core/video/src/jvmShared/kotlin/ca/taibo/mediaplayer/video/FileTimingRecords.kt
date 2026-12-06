package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.engine.SubtitleTiming
import java.io.File
import java.util.Properties

/**
 * [TimingRecords] in a properties [file], one line per subtitle. Each keeps the file's size and
 * time as they were after the sync, so a file replaced or edited since is synced again.
 */
class FileTimingRecords(private val file: File) : TimingRecords {
    private val lock = Any()

    override fun get(path: String): TimingFix? = synchronized(lock) {
        val line = load().getProperty(path) ?: return null
        val parts = line.split(',')
        if (parts.size != 6) return null
        val subtitle = File(path)
        if (parts[0].toLongOrNull() != subtitle.length() || parts[1].toLongOrNull() != subtitle.lastModified()) return null
        val timing = runCatching { SubtitleTiming.valueOf(parts[2]) }.getOrNull() ?: return null
        TimingFix(timing, parts[3].toBoolean(), parts[4].toDoubleOrNull() ?: 0.0, parts[5].toDoubleOrNull() ?: 1.0)
    }

    override fun put(path: String, fix: TimingFix) {
        synchronized(lock) {
            val subtitle = File(path)
            val all = load()
            // Files deleted since go, so the list doesn't grow forever.
            all.stringPropertyNames().filter { !File(it).isFile }.forEach(all::remove)
            all.setProperty(
                path,
                listOf(subtitle.length(), subtitle.lastModified(), fix.timing.name, fix.fixed, fix.offsetSeconds, fix.scale).joinToString(","),
            )
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.outputStream().use { all.store(it, "Subtitle syncs") }
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }

    private fun load(): Properties = Properties().also { p ->
        if (file.isFile) runCatching { file.inputStream().use(p::load) }
    }
}
