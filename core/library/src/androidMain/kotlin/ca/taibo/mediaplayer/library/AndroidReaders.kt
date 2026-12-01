package ca.taibo.mediaplayer.library

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document

/** Walks a folder picked with the system folder picker (a document tree URI). */
class SafFolderReader(private val context: Context) : FolderReader {
    override fun audioFiles(folder: String): List<AudioFile> {
        val tree = Uri.parse(folder)
        val out = mutableListOf<AudioFile>()
        walk(tree, DocumentsContract.getTreeDocumentId(tree), emptyList(), out)
        return out
    }

    private data class Child(val id: String, val name: String, val mime: String, val size: Long, val modified: Long)

    private fun walk(tree: Uri, documentId: String, path: List<String>, out: MutableList<AudioFile>) {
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
        for (child in children) {
            if (child.mime == Document.MIME_TYPE_DIR) {
                walk(tree, child.id, path + child.name, out)
                continue
            }
            val type = mediaTypeOf(child.name, child.mime) ?: continue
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
