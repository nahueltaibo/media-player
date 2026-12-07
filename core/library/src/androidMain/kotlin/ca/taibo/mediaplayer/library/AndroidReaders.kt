package ca.taibo.mediaplayer.library

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.inspector.MetadataRetriever
import ca.taibo.mediaplayer.model.Chapter
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** Walks a folder picked with the system folder picker (a document tree URI). */
class SafFolderReader(private val context: Context) : FolderReader {
    override fun audioFiles(folder: String, extraExtensions: Set<String>): List<AudioFile> {
        val tree = Uri.parse(folder)
        val out = mutableListOf<AudioFile>()
        walk(tree, DocumentsContract.getTreeDocumentId(tree), emptyList(), null, extraExtensions, out)
        return out
    }

    private data class Child(val id: String, val name: String, val mime: String, val size: Long, val modified: Long)

    /** [parentImage] is the book cover of the folder above, inside the picked one. */
    private fun walk(
        tree: Uri,
        documentId: String,
        path: List<String>,
        parentImage: String?,
        extraExtensions: Set<String>,
        out: MutableList<AudioFile>,
    ) {
        val children = mutableListOf<Child>()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
        val columns = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
        )
        context.contentResolver.query(uri, columns, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                children += Child(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getLong(3), c.getLong(4))
            }
        }
        val cover = pickCover(children.map { it.name })
            ?.let { name -> children.first { it.name == name } }
            ?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it.id).toString() }
        val names = children.map { it.name }
        fun uriOf(child: Child) = DocumentsContract.buildDocumentUriUsingTree(tree, child.id).toString()
        val ownImage = pickBookCover(names.filter { name -> children.any { it.name == name && it.mime != Document.MIME_TYPE_DIR } })
            ?.let { name -> uriOf(children.first { it.name == name }) }
        for (child in children) {
            if (child.mime == Document.MIME_TYPE_DIR) {
                if (child.name == TORRENT_FOLDER_NAME) continue
                walk(tree, child.id, path + child.name, ownImage, extraExtensions, out)
                continue
            }
            val type = mediaTypeOf(child.name, child.mime, extraExtensions) ?: continue
            val subtitles = if (type == MediaFileType.Video) {
                sidecarsOf(child.name, names).map { name -> uriOf(children.first { it.name == name }) }
            } else {
                emptyList()
            }
            out += AudioFile(
                uri = uriOf(child),
                name = child.name,
                sizeBytes = child.size,
                modifiedAtMs = child.modified,
                coverUri = cover,
                isVideo = type == MediaFileType.Video,
                subtitles = subtitles,
                folders = path,
                bookCoverUri = ownImage ?: parentImage?.takeIf { path.isNotEmpty() && isPartFolder(path.last()) },
            )
        }
    }

    override fun readBytes(uri: String): ByteArray? =
        context.contentResolver.openInputStream(Uri.parse(uri))?.use { it.readBytes() }

    override fun label(folder: String): String {
        val id = runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(folder)) }.getOrNull() ?: return folder
        // Tree ids look like "primary:Music/Albums"; show "Music/Albums".
        return id.substringAfter(':').ifEmpty { id }
    }
}

class RetrieverTagReader(private val context: Context) : TagReader {
    override fun read(file: AudioFile): AudioTags = retriever(file) { r ->
        fun get(key: Int) = r.extractMetadata(key)
        AudioTags(
            title = get(MediaMetadataRetriever.METADATA_KEY_TITLE),
            artist = get(MediaMetadataRetriever.METADATA_KEY_ARTIST),
            albumArtist = get(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
            album = get(MediaMetadataRetriever.METADATA_KEY_ALBUM),
            trackNumber = parseNumber(get(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)),
            discNumber = parseNumber(get(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)),
            year = parseYear(get(MediaMetadataRetriever.METADATA_KEY_YEAR) ?: get(MediaMetadataRetriever.METADATA_KEY_DATE)),
            genre = get(MediaMetadataRetriever.METADATA_KEY_GENRE),
            durationMs = get(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull(),
        )
    }

    override fun embeddedArtwork(file: AudioFile): ByteArray? = retriever(file) { it.embeddedPicture }

    private fun <T> retriever(file: AudioFile, block: (MediaMetadataRetriever) -> T): T {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, Uri.parse(file.uri))
            return block(r)
        } finally {
            r.release()
        }
    }
}

/** Reads a video's length, size, HDR and codec, and grabs stills, through the platform's own decoders. */
class RetrieverVideoReader(private val context: Context) : VideoReader {
    override fun read(file: AudioFile): VideoInfo {
        val r = MediaMetadataRetriever()
        val info = try {
            r.setDataSource(context, Uri.parse(file.uri))
            fun get(key: Int) = r.extractMetadata(key)
            // Transfer 6 is PQ (HDR10, Dolby Vision) and 7 is HLG.
            val hdr = Build.VERSION.SDK_INT >= 30 && get(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER) in setOf("6", "7")
            VideoInfo(
                durationMs = get(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull(),
                width = get(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull(),
                height = get(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull(),
                hdr = hdr,
            )
        } finally {
            r.release()
        }
        val mime = runCatching { videoMime(file) }.getOrNull()
        return info.copy(codec = codecOf(mime), hdr = info.hdr || mime == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION)
    }

    override fun frame(file: AudioFile, atMs: Long): ByteArray? {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, Uri.parse(file.uri))
            val bitmap = r.getFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            val scaled = if (bitmap.width > STILL_WIDTH) {
                Bitmap.createScaledBitmap(bitmap, STILL_WIDTH, bitmap.height * STILL_WIDTH / bitmap.width, true)
            } else {
                bitmap
            }
            return ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
                out.toByteArray()
            }
        } finally {
            r.release()
        }
    }

    private fun videoMime(file: AudioFile): String? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, Uri.parse(file.uri), null)
            return (0 until extractor.trackCount)
                .mapNotNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) }
                .firstOrNull { it.startsWith("video/") }
        } finally {
            extractor.release()
        }
    }

    private fun codecOf(mime: String?) = when (mime) {
        MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION -> "hevc"
        MediaFormat.MIMETYPE_VIDEO_AVC -> "h264"
        MediaFormat.MIMETYPE_VIDEO_AV1 -> "av1"
        MediaFormat.MIMETYPE_VIDEO_VP9 -> "vp9"
        MediaFormat.MIMETYPE_VIDEO_VP8 -> "vp8"
        MediaFormat.MIMETYPE_VIDEO_MPEG4 -> "mpeg4"
        MediaFormat.MIMETYPE_VIDEO_MPEG2 -> "mpeg2"
        else -> null
    }

    private companion object {
        const val STILL_WIDTH = 480
    }
}

/**
 * Reads chapters through Media3's extractors, which turn MP4 `chpl` and ID3 `CHAP` into
 * [androidx.media3.extractor.metadata.Chapter] entries, and the length the container gives.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class Media3ChapterReader(private val context: Context) : ChapterReader {
    override fun read(file: AudioFile): FileChapters =
        MetadataRetriever.Builder(context, MediaItem.fromUri(file.uri)).build().use { r ->
            val groups = r.retrieveTrackGroups().get(TIMEOUT_S, TimeUnit.SECONDS)
            val durationUs = runCatching { r.retrieveDurationUs().get(TIMEOUT_S, TimeUnit.SECONDS) }.getOrNull()
            val chapters = (0 until groups.length).asSequence()
                .flatMap { g -> (0 until groups[g].length).asSequence().map { groups[g].getFormat(it) } }
                .mapNotNull { it.metadata }
                .flatMap { m -> (0 until m.length()).asSequence().map { m[it] } }
                .filterIsInstance<androidx.media3.extractor.metadata.Chapter>()
                .filterNot { it.isHidden }
                .map { Chapter(it.title?.value.orEmpty(), it.startTimeMs) }
                .distinctBy { it.startMs }
                .sortedBy { it.startMs }
                .toList()
            FileChapters(durationUs?.takeIf { it > 0 }?.let { it / 1000 }, chapters)
        }

    private companion object {
        const val TIMEOUT_S = 20L
    }
}
