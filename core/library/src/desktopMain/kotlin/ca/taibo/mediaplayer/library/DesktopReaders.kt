package ca.taibo.mediaplayer.library

import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger

class FileFolderReader : FolderReader {
    override fun audioFiles(folder: String): List<AudioFile> {
        val out = mutableListOf<AudioFile>()
        File(folder).walkTopDown().filter { it.isDirectory }.forEach { dir ->
            val files = dir.listFiles()?.filter { it.isFile } ?: return@forEach
            val cover = pickCover(files.map { it.name })?.let { File(dir, it).path }
            files.filter { isAudioName(it.name) }.forEach {
                out += AudioFile(it.path, it.name, it.length(), it.lastModified(), cover)
            }
        }
        return out
    }

    override fun readBytes(uri: String): ByteArray? = File(uri).takeIf { it.isFile }?.readBytes()

    override fun label(folder: String): String = folder
}

class JaudiotaggerTagReader : TagReader {
    init {
        // jaudiotagger logs every quirk of every file at INFO.
        Logger.getLogger("org.jaudiotagger").level = Level.OFF
    }

    override fun read(file: AudioFile): AudioTags {
        val audio = AudioFileIO.read(File(file.uri))
        val tag = audio.tag
        fun get(key: FieldKey) = runCatching { tag?.getFirst(key) }.getOrNull()?.takeIf { it.isNotBlank() }
        return AudioTags(
            title = get(FieldKey.TITLE),
            artist = get(FieldKey.ARTIST),
            albumArtist = get(FieldKey.ALBUM_ARTIST),
            album = get(FieldKey.ALBUM),
            trackNumber = parseNumber(get(FieldKey.TRACK)),
            discNumber = parseNumber(get(FieldKey.DISC_NO)),
            year = parseYear(get(FieldKey.YEAR)),
            genre = get(FieldKey.GENRE),
            durationMs = audio.audioHeader?.trackLength?.toLong()?.times(1000),
        )
    }

    override fun embeddedArtwork(file: AudioFile): ByteArray? =
        AudioFileIO.read(File(file.uri)).tag?.firstArtwork?.binaryData
}
