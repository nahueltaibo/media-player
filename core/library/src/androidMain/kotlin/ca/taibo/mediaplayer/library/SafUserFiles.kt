package ca.taibo.mediaplayer.library

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Deletes files in folders picked with the system folder picker. Android has no recycle bin for
 * them, so a delete is for good; the folder needs a persisted write grant.
 */
class SafUserFiles(private val context: Context) : UserFiles {
    override val recycles = false

    override fun canDelete(folder: String) =
        context.contentResolver.persistedUriPermissions.any { it.isWritePermission && sameFolder(it.uri.toString(), folder) }

    override fun delete(folder: String, uri: String): Removal {
        val resolver = context.contentResolver
        val tree = Uri.parse(folder)
        val doc = Uri.parse(uri)
        val treeId = DocumentsContract.getTreeDocumentId(tree)
        // The document ids from the picked folder down to the file, where the provider can say.
        val path = try {
            DocumentsContract.findDocumentPath(resolver, doc)?.path
        } catch (e: FileNotFoundException) {
            return Removal.Deleted
        } catch (e: Exception) {
            null
        }
        val start = path?.indexOf(treeId) ?: -1
        val inside = if (path != null) {
            start >= 0 && start < path.size - 1
        } else {
            // Providers that can't give a path still name children under the folder's id.
            val id = DocumentsContract.getDocumentId(doc)
            DocumentsContract.getTreeDocumentId(doc) == treeId && id != treeId &&
                id.startsWith(if (treeId.endsWith(":") || treeId.endsWith("/")) treeId else "$treeId/")
        }
        if (!inside) throw IOException("${doc.lastPathSegment} isn't inside the folder")
        try {
            if (!DocumentsContract.deleteDocument(resolver, doc)) throw IOException("Couldn't delete ${doc.lastPathSegment}")
        } catch (e: FileNotFoundException) {
            return Removal.Deleted
        }
        if (path != null) {
            // The folders between the picked one and the file, nearest first.
            for (dirId in path.subList(start + 1, path.size - 1).asReversed()) {
                val children = runCatching { children(tree, dirId) }.getOrNull() ?: break
                if (children.any { (name, mime) -> mime == Document.MIME_TYPE_DIR || !isLeftoverName(name) }) break
                val removed = runCatching {
                    DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, dirId))
                }.getOrDefault(false)
                if (!removed) break
            }
        }
        return Removal.Deleted
    }

    // The provider has no move from the app's own storage, so this copies, then deletes the source.
    override fun save(folder: String, dirs: List<String>, name: String, from: String): SavedFile {
        val resolver = context.contentResolver
        val tree = Uri.parse(folder)
        val source = File(from)
        if (!source.isFile) throw IOException("${source.name} isn't there")
        var dirId = DocumentsContract.getTreeDocumentId(tree)
        for (part in dirs.map { safeFileName(it) }) {
            dirId = childDir(tree, dirId, part) ?: run {
                val made = DocumentsContract.createDocument(
                    resolver, DocumentsContract.buildDocumentUriUsingTree(tree, dirId), Document.MIME_TYPE_DIR, part,
                ) ?: throw IOException("Couldn't make the folder $part")
                DocumentsContract.getDocumentId(made)
            }
        }
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        // The provider numbers a name already taken.
        val created = DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, dirId), mime, name)
            ?: throw IOException("Couldn't create $name")
        // Spelled as a scan of the folder spells it.
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(created))
        try {
            source.inputStream().use { input ->
                (resolver.openOutputStream(uri, "w") ?: throw IOException("Couldn't write $name")).use { input.copyTo(it, COPY_BUFFER) }
            }
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            throw e
        }
        var size = source.length()
        source.delete()
        var modified = System.currentTimeMillis()
        resolver.query(uri, arrayOf(Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                size = c.getLong(0)
                modified = c.getLong(1)
            }
        }
        return SavedFile(uri.toString(), size, modified)
    }

    private fun childDir(tree: Uri, dirId: String, name: String): String? {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirId)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        context.contentResolver.query(uri, columns, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(2) == Document.MIME_TYPE_DIR && c.getString(1).equals(name, ignoreCase = true)) return c.getString(0)
            }
        } ?: throw IOException("Couldn't list the folder")
        return null
    }

    private fun children(tree: Uri, dirId: String): List<Pair<String, String>> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirId)
        val out = mutableListOf<Pair<String, String>>()
        context.contentResolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            while (c.moveToNext()) out += (c.getString(0) ?: "") to (c.getString(1) ?: "")
        } ?: throw IOException("Couldn't list the folder")
        return out
    }
}

/**
 * Whether two picked-folder (tree) URIs name the same folder. The picker can hand back the same
 * folder spelled differently, such as `primary%3AMovies` against `primary:Movies`, so this
 * compares the provider and the folder's document id rather than the text.
 */
fun sameFolder(a: String, b: String): Boolean {
    if (a == b) return true
    val x = Uri.parse(a)
    val y = Uri.parse(b)
    if (x.authority != y.authority) return false
    val idX = runCatching { DocumentsContract.getTreeDocumentId(x) }.getOrNull() ?: return false
    val idY = runCatching { DocumentsContract.getTreeDocumentId(y) }.getOrNull() ?: return false
    return idX == idY
}

private const val COPY_BUFFER = 1 shl 20
