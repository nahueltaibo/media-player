package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import ca.taibo.mediaplayer.library.ScanState
import ca.taibo.mediaplayer.ui.design.EmptyState
import kotlinx.coroutines.launch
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

private val FolderKind.media get() = when (this) {
    FolderKind.Music -> "music"
    FolderKind.Watch -> "videos"
    FolderKind.Listen -> "audiobooks"
}

/**
 * What a tab shows while it has nothing of [kind]. With no folder yet, it asks for one; with
 * folders that hold nothing it can read, it names them and offers Rescan, since picking the
 * same folder again would only be refused.
 */
@Composable
internal fun FolderEmptyState(
    services: AppServices,
    kind: FolderKind,
    icon: ImageVector,
    title: String,
    body: String,
    action: String,
    modifier: Modifier = Modifier,
) {
    val folders by remember { services.library.folders() }.collectAsState(null)
    val scan by services.scanner.state.collectAsState()
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    val ofKind = folders?.filter { it.kind == kind } ?: return
    Column(modifier) {
        if (ofKind.isEmpty()) {
            EmptyState(
                icon, title, body,
                action = action,
                onAction = {
                    message = null
                    scope.launch { message = services.pickAndAddFolder(kind) }
                },
            )
        } else {
            val names = ofKind.joinToString(", ") { "“${services.pickers.folderLabel(it.uri)}”" }
            val scanning = scan is ScanState.Scanning
            EmptyState(
                icon,
                if (scanning) "Reading your folder" else "No ${kind.media} found",
                if (scanning) {
                    "Looking for ${kind.media} in $names."
                } else {
                    "Nothing in $names could be read as ${kind.media}. Add files there and rescan, or change folders in Settings."
                },
                action = if (scanning) null else "Rescan",
                onAction = { scope.launch(Dispatchers.Default) { services.scanner.scan() } },
            )
        }
        message?.let { FolderMessage(it) }
    }
}
