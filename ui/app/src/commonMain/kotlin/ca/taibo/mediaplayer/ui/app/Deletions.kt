package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import ca.taibo.mediaplayer.app.DeletePlan
import ca.taibo.mediaplayer.app.DeleteResult
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Folders Android must be allowed to change, waiting on the user's go-ahead in [AccessDialog]. */
internal class PendingAccess(val folders: List<String>, val answer: CompletableDeferred<Boolean>)

/** A delete waiting on the user's yes in [DeleteDialog]. */
internal class PendingDelete(val plan: DeletePlan, val what: String, val onDone: (DeleteResult) -> Unit)

/**
 * Every delete a menu asks for: it gets access to the folders first where Android needs it, asks
 * before deleting the user's own files, offers Undo before removing downloads (they can stream
 * again), and says how it went. [scope] must last as long as the window.
 */
@Stable
class Deletions(private val services: AppServices, private val scope: CoroutineScope) {
    val notices = SnackbarHostState()

    internal var pending by mutableStateOf<PendingDelete?>(null)
        private set

    internal var access by mutableStateOf<PendingAccess?>(null)
        private set

    private val deleter get() = services.core.deleter

    /** Shows [text] in the window's snackbar, outliving the bar or menu that asked. */
    fun notify(text: String) {
        scope.launch { notices.showSnackbar(text) }
    }

    /** What deleting [ids] would remove, for a menu to name its action. */
    suspend fun plan(ids: List<MediaId>): DeletePlan = withContext(Dispatchers.IO) { deleter.plan(ids) }

    /** Deletes [ids], named [what] in messages, such as a title or "12 episodes". */
    fun delete(ids: List<MediaId>, what: String, onDone: (DeleteResult) -> Unit = {}) {
        scope.launch {
            var plan = plan(ids)
            if (plan.needsAccess.isNotEmpty()) {
                val pickers = services.pickers
                val labels = plan.needsAccess.map(pickers.folderLabel)
                // Android's picker opens with no word of why, so say what to tap first.
                if (pickers.grantShowsPicker && !askAccess(labels)) return@launch
                for (folder in plan.needsAccess) {
                    if (!pickers.grantDelete(folder)) {
                        val label = pickers.folderLabel(folder)
                        notices.showSnackbar("Nothing was deleted: the app can't change $label yet. Try again and pick $label itself, then tap Allow.")
                        return@launch
                    }
                }
                plan = plan(ids)
                if (pickers.grantShowsPicker && plan.needsAccess.isNotEmpty()) {
                    notices.showSnackbar("Nothing was deleted: Android didn't allow changes to ${andList(plan.needsAccess.map(pickers.folderLabel))}")
                    return@launch
                }
            }
            when {
                plan.isEmpty -> notices.showSnackbar("Nothing of $what is on this device")
                plan.files.isNotEmpty() -> pending = PendingDelete(plan, what, onDone)
                else -> {
                    val undone = notices.showSnackbar(
                        "Removing the download of $what", actionLabel = "Undo", duration = SnackbarDuration.Short,
                    ) == SnackbarResult.ActionPerformed
                    if (!undone) run(plan, onDone)
                }
            }
        }
    }

    private suspend fun askAccess(labels: List<String>): Boolean {
        val answer = CompletableDeferred<Boolean>()
        access?.answer?.complete(false)
        access = PendingAccess(labels, answer)
        return try {
            answer.await()
        } finally {
            access = null
        }
    }

    internal fun answerAccess(go: Boolean) {
        access?.answer?.complete(go)
    }

    internal fun confirm() {
        val p = pending ?: return
        pending = null
        scope.launch { run(p.plan, p.onDone) }
    }

    internal fun cancel() {
        pending = null
    }

    private suspend fun run(plan: DeletePlan, onDone: (DeleteResult) -> Unit) {
        val result = withContext(Dispatchers.IO) { deleter.run(plan) }
        onDone(result)
        notices.showSnackbar(resultLine(result))
    }
}

/** The app's [Deletions]; menus reach it through this. */
val LocalDeletions = staticCompositionLocalOf<Deletions?> { null }

/** Asks before a delete that takes the user's own files. */
@Composable
internal fun DeleteDialog(deletions: Deletions) {
    val pending = deletions.pending ?: return
    val plan = pending.plan
    val c = AppTheme.colors
    AlertDialog(
        onDismissRequest = deletions::cancel,
        title = { Text("Delete ${pending.what}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(confirmLine(plan), style = AppTheme.type.body, color = c.text)
                if (plan.downloads.isNotEmpty()) {
                    Text(
                        "Its download (${bytesLabel(plan.downloadBytes)}) is removed too. That can stream again.",
                        style = AppTheme.type.body, color = c.muted,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = deletions::confirm) { Text("Delete") } },
        dismissButton = { TextButton(onClick = deletions::cancel) { Text("Cancel") } },
    )
}

/** Explains the one-time Android folder grant before the picker opens. */
@Composable
internal fun AccessDialog(deletions: Deletions) {
    val access = deletions.access ?: return
    val c = AppTheme.colors
    val folders = andList(access.folders)
    AlertDialog(
        onDismissRequest = { deletions.answerAccess(false) },
        title = { Text("Allow deleting in $folders?") },
        text = {
            Text(
                accessLine(access.folders),
                style = AppTheme.type.body, color = c.text,
            )
        },
        confirmButton = { TextButton(onClick = { deletions.answerAccess(true) }) { Text("Continue") } },
        dismissButton = { TextButton(onClick = { deletions.answerAccess(false) }) { Text("Cancel") } },
    )
}

/** What to tap in Android's folder picker to let the app delete in [folders]. */
internal fun accessLine(folders: List<String>): String {
    val first = if (folders.size == 1) {
        "Android asks once before this app can delete files in a folder you added."
    } else {
        "Android asks once for each folder before this app can delete files in it."
    }
    val steps = if (folders.size == 1) {
        "Next, the folder picker opens on ${folders[0]}: tap \"Use this folder\", then \"Allow\"."
    } else {
        "Next, the folder picker opens on each one in turn: tap \"Use this folder\", then \"Allow\"."
    }
    return "$first $steps"
}

/** "Movies", "Movies and Camera", "Movies, Camera and Downloads". */
internal fun andList(names: List<String>): String = when (names.size) {
    0 -> ""
    1 -> names[0]
    else -> names.dropLast(1).joinToString(", ") + " and " + names.last()
}

/** "3 files (8.4 GB) will go to the Recycle Bin." or, without one, that it can't be undone. */
internal fun confirmLine(plan: DeletePlan): String {
    val files = "${plural(plan.files.size, "file")} (${bytesLabel(plan.fileBytes)})"
    return if (plan.recycles) {
        "$files will go to the Recycle Bin."
    } else {
        "$files will be deleted from this device. This can't be undone."
    }
}

/** What a delete did, in one line for a snackbar. */
internal fun resultLine(result: DeleteResult): String {
    val parts = buildList {
        if (result.recycled > 0) add("Moved ${plural(result.recycled, "file")} to the Recycle Bin")
        if (result.files > 0) add("Deleted ${plural(result.files, "file")}")
        if (result.downloads > 0) add("Removed ${plural(result.downloads, "download")}")
    }
    val done = parts.joinToString(". ").ifEmpty { if (result.torrents > 0) "Removed the downloaded data" else "Nothing was deleted" }
    if (result.failed.isEmpty()) return done
    val why = result.failed.first().substringAfter(": ", "")
    val failed = "${plural(result.failed.size, "file")} couldn't be deleted" + (why.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "")
    return if (parts.isEmpty()) failed else "$done. $failed"
}

/**
 * "609 KB", "3.1 MB", "820 MB", "8.4 GB". Rounds to the nearest unit and
 * never shows "0" for a file that has bytes in it.
 */
internal fun bytesLabel(bytes: Long): String {
    val kb = bytes / 1024.0
    val mb = kb / 1024
    val gb = mb / 1024
    return when {
        gb >= 0.95 -> "${oneDecimal(gb)} GB"
        mb >= 9.95 -> "${kotlin.math.round(mb).toLong()} MB"
        mb >= 0.95 -> "${oneDecimal(mb)} MB"
        bytes > 0 -> "${kotlin.math.round(kb).toLong().coerceAtLeast(1)} KB"
        else -> "0 KB"
    }
}

private fun oneDecimal(x: Double): String {
    val tenths = kotlin.math.round(x * 10).toLong()
    return "${tenths / 10}.${tenths % 10}"
}
