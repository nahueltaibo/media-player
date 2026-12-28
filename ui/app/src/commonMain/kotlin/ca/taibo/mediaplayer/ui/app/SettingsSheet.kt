package ca.taibo.mediaplayer.ui.app

import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.playback.AutoplayNext
import ca.taibo.mediaplayer.streaming.MediaCache
import ca.taibo.mediaplayer.streaming.PlaySource
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.focusRing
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
    onStorage: () -> Unit,
) {
    val c = AppTheme.colors
    val folders by remember { services.library.folders() }.collectAsState(emptyList())
    val scan by services.scanner.state.collectAsState()
    val scope = rememberCoroutineScope()
    fun rescan() = scope.launch(Dispatchers.Default) { services.scanner.scan() }
    var cacheUsed by remember { mutableStateOf<Long?>(null) }
    var cacheLimit by remember { mutableStateOf(services.streaming?.cache?.limitBytes) }
    var confirmClear by remember { mutableStateOf(false) }
    var folderMessage by remember { mutableStateOf<String?>(null) }
    var licences by remember { mutableStateOf<Result<String>?>(null) }
    suspend fun measure() {
        cacheUsed = services.streaming?.let { withContext(Dispatchers.Default) { it.cache.usedBytes() } }
    }
    LaunchedEffect(Unit) { measure() }
    // What plays now stays, whatever the limit.
    fun withPlaying(block: (MediaId?, String?) -> Unit) = scope.launch(Dispatchers.Default) {
        val id = services.player.state.value.current?.item?.id
        val hash = id?.let { (services.streaming?.sources?.playable(it) as? PlaySource.Stream)?.infoHash }
        block(id, hash)
        measure()
    }

    SettingsContainer(onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = Space.screen).padding(bottom = Space.xxl),
            verticalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            Text("Settings", style = AppTheme.type.section, color = c.text)

            Text("Folders", style = AppTheme.type.label, color = c.muted)
            Text(
                "Each folder holds one kind of media, and can't be inside another folder.",
                style = AppTheme.type.caption,
                color = c.muted,
            )
            FolderKind.entries.forEach { kind ->
                val ofKind = folders.filter { it.kind == kind }
                Text(kind.title, style = AppTheme.type.body, color = c.text)
                if (ofKind.isEmpty()) Text("No ${kind.label} folders yet.", style = AppTheme.type.caption, color = c.muted)
                ofKind.forEach { folder ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            services.pickers.folderLabel(folder.uri),
                            style = AppTheme.type.body,
                            color = c.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { services.actions.removeFolder(folder.uri) }) {
                            Icon(Icons.Filled.Close, contentDescription = "Remove folder", tint = c.muted)
                        }
                    }
                }
                OutlinedButton(modifier = Modifier.focusRing(), onClick = {
                    folderMessage = null
                    scope.launch { folderMessage = services.pickAndAddFolder(kind) }
                }) {
                    Icon(Icons.Filled.CreateNewFolder, contentDescription = null)
                    Text("Add ${kind.label} folder", modifier = Modifier.padding(start = Space.xs))
                }
            }
            folderMessage?.let { Text(it, style = AppTheme.type.caption, color = MaterialTheme.colorScheme.error) }
            OutlinedButton(modifier = Modifier.focusRing(), onClick = { rescan() }, enabled = folders.isNotEmpty() && scan !is ScanState.Scanning) {
                Icon(Icons.Filled.Refresh, contentDescription = null)
                Text("Rescan", modifier = Modifier.padding(start = Space.xs))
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
            OutlinedButton(modifier = Modifier.focusRing(), onClick = onStorage) {
                Icon(Icons.Filled.Storage, contentDescription = null)
                Text("Storage: see and delete what's on this device", modifier = Modifier.padding(start = Space.xs))
            }

            val streaming = services.streaming
            val used = cacheUsed
            val limit = cacheLimit
            if (streaming != null && used != null && limit != null) {
                Text("Downloads", style = AppTheme.type.label, color = c.muted, modifier = Modifier.padding(top = Space.s))
                Text(
                    "${gigabytes(used)} of ${gigabytes(limit)} used. " +
                        "Streamed songs stay here; the least recently played go first when it's full. " +
                        "Albums and playlists kept offline are never removed.",
                    style = AppTheme.type.body,
                    color = c.text,
                )
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    MediaCache.LIMITS.forEachIndexed { index, bytes ->
                        SegmentedButton(
                            selected = bytes == limit,
                            onClick = {
                                cacheLimit = bytes
                                withPlaying { id, hash -> streaming.cache.setLimit(bytes, id, hash) }
                            },
                            shape = SegmentedButtonDefaults.itemShape(index, MediaCache.LIMITS.size),
                        ) { Text("${bytes shr 30} GB") }
                    }
                }
                OutlinedButton(modifier = Modifier.focusRing(), onClick = { confirmClear = true }) {
                    Icon(Icons.Filled.DeleteSweep, contentDescription = null)
                    Text("Clear cache", modifier = Modifier.padding(start = Space.xs))
                }
            }

            services.server?.let { ServerSection(it) }

            services.streaming?.let {
                NetworkSettings(it.rules)
                it.discovery?.let { d -> DiscoverySetting(d) }
                PrivacySection(services, it)
            }
            // Autoplay matters only where videos play.
            val autoplay = remember(services) { services.video?.let { AutoplayNext(services.library) } }
            val subtitleLanguages = services.video?.subtitleLanguages
            if (autoplay != null || subtitleLanguages != null) PlaybackSection(autoplay, subtitleLanguages)
            TmdbSection(services.tmdb)
            if (services.player.skipSilenceSupported) ListenSection(services)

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
            services.updater?.let { UpdatesSection(it) }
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
            Text(
                "This product uses the TMDB API but is not endorsed or certified by TMDB.",
                style = AppTheme.type.caption,
                color = c.muted,
            )
            services.licences?.let { read ->
                TextButton(onClick = { scope.launch { licences = runCatching { read() } } }) { Text("Open-source licences") }
                licences?.exceptionOrNull()?.let {
                    Text("The licences couldn't be read: ${it.message}", style = AppTheme.type.caption, color = c.accentInk)
                }
            }
        }
    }
    licences?.getOrNull()?.let { LicencesDialog(it, onDismiss = { licences = null }) }
    val streaming = services.streaming
    if (confirmClear && streaming != null) {
        ClearCacheDialog(
            onConfirm = { withPlaying { id, hash -> streaming.cache.clear(id, hash) } },
            onDismiss = { confirmClear = false },
        )
    }
}

@Composable
private fun LicencesDialog(text: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Open-source licences") },
        text = {
            val paragraphs = remember(text) { text.split(Regex("\n\\s*\n")) }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                items(paragraphs) { Text(it.trim(), style = AppTheme.type.caption) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun ClearCacheDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Clear cache?") },
        text = { Text("Downloaded songs are removed and stream again when played. Kept albums and playlists and what is playing stay.") },
        confirmButton = {
            TextButton(onClick = {
                onConfirm()
                onDismiss()
            }) { Text("Clear") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun gigabytes(bytes: Long): String {
    val tenths = bytes * 10 / (1L shl 30)
    return "${tenths / 10}.${tenths % 10} GB"
}

/**
 * A bottom sheet on phones; on tablets and desktop windows a centred dialog, as Windows apps show
 * settings, instead of a narrow sheet rising from the bottom edge.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsContainer(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val c = AppTheme.colors
    if (AppTheme.window.wide) {
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = c.surface,
                modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(0.9f).fillMaxHeight(0.88f),
            ) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(top = Space.s, end = Space.s), horizontalArrangement = Arrangement.End) {
                        IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, contentDescription = "Close settings", tint = c.text) }
                    }
                    content()
                }
            }
        }
    } else {
        ModalBottomSheet(onDismissRequest = onDismiss, containerColor = c.surface) { content() }
    }
}
