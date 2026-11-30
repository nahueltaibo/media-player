package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import ca.taibo.mediaplayer.library.ScanState
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsSheet(
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    services: AppServices,
    about: List<String>,
    onDismiss: () -> Unit,
    onDiagnostics: () -> Unit,
) {
    val c = AppTheme.colors
    val folders by remember { services.library.folders() }.collectAsState(emptyList())
    val scan by services.scanner.state.collectAsState()
    val scope = rememberCoroutineScope()
    fun rescan() = scope.launch(Dispatchers.Default) { services.scanner.scan() }
    var cacheUsed by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(Unit) {
        cacheUsed = services.streaming?.let { withContext(Dispatchers.Default) { it.cache.usedBytes() } }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = c.surface) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = Space.screen).padding(bottom = Space.xxl),
            verticalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            Text("Settings", style = AppTheme.type.section, color = c.text)

            Text("Music folders", style = AppTheme.type.label, color = c.muted)
            if (folders.isEmpty()) Text("No folders yet.", style = AppTheme.type.body, color = c.text)
            folders.forEach { folder ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        services.folderLabel(folder),
                        style = AppTheme.type.body,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { scope.launch(Dispatchers.Default) { services.library.removeFolder(folder) } }) {
                        Icon(Icons.Filled.Close, contentDescription = "Remove folder", tint = c.muted)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                OutlinedButton(onClick = {
                    scope.launch {
                        val folder = services.pickFolder() ?: return@launch
                        withContext(Dispatchers.Default) {
                            services.library.addFolder(folder, services.now())
                            services.scanner.scan()
                        }
                    }
                }) {
                    Icon(Icons.Filled.CreateNewFolder, contentDescription = null)
                    Text("Add folder", modifier = Modifier.padding(start = Space.xs))
                }
                OutlinedButton(onClick = { rescan() }, enabled = folders.isNotEmpty() && scan !is ScanState.Scanning) {
                    Icon(Icons.Filled.Refresh, contentDescription = null)
                    Text("Rescan", modifier = Modifier.padding(start = Space.xs))
                }
            }
            val status = when (val s = scan) {
                ScanState.Idle -> null
                is ScanState.Scanning -> "Reading ${s.read} of ${s.toRead} changed files…"
                is ScanState.Done -> buildString {
                    append("Last scan: ${s.added} added or updated, ${s.removed} removed")
                    if (s.failed > 0) append(", ${s.failed} unreadable")
                    append(", in ${formatTime(s.elapsedMs)}")
                }
            }
            if (status != null) Text(status, style = AppTheme.type.caption, color = c.muted)

            val streaming = services.streaming
            val used = cacheUsed
            if (streaming != null && used != null) {
                Text("Downloads", style = AppTheme.type.label, color = c.muted, modifier = Modifier.padding(top = Space.s))
                Text(
                    "${gigabytes(used)} of ${gigabytes(streaming.cache.limitBytes)} used. " +
                        "Streamed songs stay here; the least recently played go first when it's full.",
                    style = AppTheme.type.body,
                    color = c.text,
                )
            }

            Text("Appearance", style = AppTheme.type.label, color = c.muted, modifier = Modifier.padding(top = Space.s))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                ThemeMode.entries.forEachIndexed { index, mode ->
                    SegmentedButton(
                        selected = mode == themeMode,
                        onClick = { onThemeMode(mode) },
                        shape = SegmentedButtonDefaults.itemShape(index, ThemeMode.entries.size),
                    ) { Text(mode.name) }
                }
            }
            Text("About", style = AppTheme.type.label, color = c.muted, modifier = Modifier.padding(top = Space.s))
            // A long press on the build lines opens the hidden torrent diagnostics.
            about.forEach {
                Text(
                    it,
                    style = AppTheme.type.body,
                    color = c.text,
                    modifier = Modifier.pointerInput(services.streaming) {
                        if (services.streaming != null) detectTapGestures(onLongPress = { onDiagnostics() })
                    },
                )
            }
        }
    }
}

private fun gigabytes(bytes: Long): String {
    val tenths = bytes * 10 / (1L shl 30)
    return "${tenths / 10}.${tenths % 10} GB"
}
