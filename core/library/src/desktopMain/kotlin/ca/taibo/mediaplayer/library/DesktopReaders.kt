package ca.taibo.mediaplayer.library

import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger

class FileFolderReader : FolderReader {
    override fun audioFiles(folder: String, extraExtensions: Set<String>): List<AudioFile> {
        val root = File(folder)
        val out = mutableListOf<AudioFile>()
        root.walkTopDown().onEnter { it == root || it.name != TORRENT_FOLDER_NAME }.filter { it.isDirectory }.forEach { dir ->
            val files = dir.listFiles()?.filter { it.isFile } ?: return@forEach
            val names = files.map { it.name }
            val cover = pickCover(names)?.let { File(dir, it).path }
            val path = dir.relativeTo(root).invariantSeparatorsPath.split('/').filter { it.isNotEmpty() }
            val bookCover = pickBookCover(names)?.let { File(dir, it).path } ?: dir.parentFile
                ?.takeIf { path.isNotEmpty() && isPartFolder(path.last()) }
                ?.let { parent -> pickBookCover(parent.listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty())?.let { File(parent, it).path } }
            files.forEach {
                val type = mediaTypeOf(it.name, mime = "", extraExtensions) ?: return@forEach
                val video = type == MediaFileType.Video
                val subtitles = if (video) sidecarsOf(it.name, names).map { name -> File(dir, name).path } else emptyList()
                out += AudioFile(
                    it.path, it.name, it.length(), it.lastModified(), cover,
                    isVideo = video, subtitles = subtitles, folders = path, bookCoverUri = bookCover,
                )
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
            durationMs = audio.audioHeader?.preciseTrackLength?.let { (it * 1000).toLong() }?.takeIf { it > 0 },
        )
    }

    override fun embeddedArtwork(file: AudioFile): ByteArray? =
        AudioFileIO.read(File(file.uri)).tag?.firstArtwork?.binaryData
}

/**
 * Chapters from an MP3's ID3 `CHAP` frames, and the file's length from jaudiotagger. jaudiotagger
 * reads `CHAP` frames but drops the `TIT2` inside them, so the tag's bytes are read for titles. An
 * M4B gives no chapters here, so it plays as one.
 */
class JaudiotaggerChapterReader : ChapterReader {
    override fun read(file: AudioFile): FileChapters {
        val f = File(file.uri)
        val duration = runCatching { AudioFileIO.read(f).audioHeader?.preciseTrackLength }.getOrNull()
            ?.let { (it * 1000).toLong() }?.takeIf { it > 0 }
        val chapters = if (f.extension.equals("mp3", ignoreCase = true)) f.inputStream().buffered().use(::readId3Chapters) else emptyList()
        return FileChapters(duration, chapters)
    }
}
