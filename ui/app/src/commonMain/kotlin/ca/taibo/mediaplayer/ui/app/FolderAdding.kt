package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import ca.taibo.mediaplayer.db.AddFolderResult
import ca.taibo.mediaplayer.library.foldersOverlap
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Asks for a folder, adds it as [kind] and scans. Returns why the folder was refused, for the
 * screen to show, or null when it was added or the picker was cancelled.
 */
internal suspend fun AppServices.pickAndAddFolder(kind: FolderKind): String? {
    val uri = pickers.folder() ?: return null
    return withContext(Dispatchers.Default) {
        when (val result = library.addFolder(uri, kind, now(), ::foldersOverlap)) {
            AddFolderResult.Added -> {
                scanner.scan()
                null
            }
            is AddFolderResult.Overlaps -> {
                // The same folder picked again shares its access with the saved one, so that stays.
                if (result.existingUri != uri) pickers.releaseFolder(uri)
                val existing = "${result.existingKind.label} folder “${pickers.folderLabel(result.existingUri)}”"
                if (result.existingUri == uri) {
                    "“${pickers.folderLabel(uri)}” is already your $existing."
                } else {
                    "Can't add “${pickers.folderLabel(uri)}”: it overlaps your $existing. " +
                        "A folder can't be inside another one or hold one."
                }
            }
        }
    }
}

internal val FolderKind.title get() = when (this) {
    FolderKind.Music -> "Music"
    FolderKind.Watch -> "Watch"
    FolderKind.Listen -> "Audiobook"
}

internal val FolderKind.label get() = title.lowercase()

/** Why the folder just picked was refused, under the empty state that asked for it. */
@Composable
internal fun FolderMessage(text: String) {
    Text(
        text,
        style = AppTheme.type.body,
        color = MaterialTheme.colorScheme.error,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.xxl),
    )
}
