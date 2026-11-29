package ca.taibo.mediaplayer

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.DocumentsContract
import ca.taibo.mediaplayer.app.EmbeddedArtwork
import ca.taibo.mediaplayer.library.MediaScanner
import ca.taibo.mediaplayer.library.ScannedFile
import ca.taibo.mediaplayer.plugin.Connection
import ca.taibo.mediaplayer.plugin.ConnectionMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Walks folders the user granted through the system folder picker. */
class SafScanner(private val context: Context) : MediaScanner {

    override suspend fun scan(folders: List<String>): List<ScannedFile> = withContext(Dispatchers.IO) {
        folders.flatMap { folder ->
            val tree = Uri.parse(folder)
            val rootId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return@flatMap emptyList()
            buildList { walk(tree, rootId, this) }
        }
    }

    private fun walk(tree: Uri, documentId: String, out: MutableList<ScannedFile>) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val cursor = runCatching { context.contentResolver.query(children, columns, null, null, null) }.getOrNull() ?: return
        cursor.use {
            while (it.moveToNext()) {
                val id = it.getString(0)
                val name = it.getString(1) ?: continue
                val mime = it.getString(2).orEmpty()
                when {
                    mime == DocumentsContract.Document.MIME_TYPE_DIR -> walk(tree, id, out)
                    mime.startsWith("audio/") || name.substringAfterLast('.').lowercase() in audioExtensions ->
                        out += read(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, it.getLong(3))
                }
            }
        }
    }

    private fun read(uri: Uri, name: String, size: Long): ScannedFile {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            fun tag(key: Int) = retriever.extractMetadata(key)?.trim()?.takeIf { it.isNotEmpty() }
            ScannedFile(
                uri = uri.toString(),
                title = tag(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: name.substringBeforeLast('.'),
                artist = tag(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: tag(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                album = tag(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                genre = tag(MediaMetadataRetriever.METADATA_KEY_GENRE),
                durationMs = tag(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull(),
                sizeBytes = size,
            )
        } catch (e: Exception) {
            ScannedFile(uri.toString(), name.substringBeforeLast('.'), null, null, null, null, size)
        } finally {
            retriever.release()
        }
    }

    private companion object {
        val audioExtensions = setOf("mp3", "flac", "ogg", "opus", "m4a", "aac", "wav")
    }
}

class AndroidConnectionMonitor(context: Context, private val allowMobile: () -> Boolean) : ConnectionMonitor {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    override fun current(): Connection {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return Connection.None
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Connection.Wifi
            // Metered networks other than cellular, like a hotspot on Wi-Fi, still count as Wi-Fi here.
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Connection.Mobile
            else -> Connection.Wifi
        }
    }

    override fun allowSocketsOnMobile() = allowMobile()
}

/** A readable path for a folder the system picker returned, or a file inside one. */
fun folderLabel(uri: String): String = runCatching {
    val parsed = Uri.parse(uri)
    val id = if ("document" in parsed.pathSegments) DocumentsContract.getDocumentId(parsed) else DocumentsContract.getTreeDocumentId(parsed)
    Uri.decode(id).replace("primary:", "Internal storage/")
}.getOrDefault(uri)

/** Embedded pictures through the platform's tag reader, which also covers MP4 and Ogg files. */
class RetrieverArtwork(private val context: Context) : EmbeddedArtwork {
    override suspend fun read(uri: String): ByteArray? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            if (uri.contains("://")) retriever.setDataSource(context, Uri.parse(uri)) else retriever.setDataSource(uri)
            retriever.embeddedPicture
        } catch (e: Exception) {
            null
        } finally {
            retriever.release()
        }
    }
}
