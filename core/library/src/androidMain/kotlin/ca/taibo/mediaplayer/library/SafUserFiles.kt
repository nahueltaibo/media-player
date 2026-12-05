package ca.taibo.mediaplayer.library

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Deletes files in folders picked with the system folder picker. Android has no recycle bin for
 * them, so a delete is for good; the folder needs a persisted write grant.
 */
class SafUserFiles(private val context: Context) : UserFiles {
    override val recycles = false

    override fun canDelete(folder: String) =
        context.contentResolver.persistedUriPermissions.any { it.uri.toString() == folder && it.isWritePermission }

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

    private fun children(tree: Uri, dirId: String): List<Pair<String, String>> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirId)
        val out = mutableListOf<Pair<String, String>>()
        context.contentResolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            while (c.moveToNext()) out += (c.getString(0) ?: "") to (c.getString(1) ?: "")
        } ?: throw IOException("Couldn't list the folder")
        return out
    }
}
