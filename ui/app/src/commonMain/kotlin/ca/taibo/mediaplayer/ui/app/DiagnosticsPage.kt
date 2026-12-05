package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.SuggestionState
import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.engine.TorrentStats
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.music.DiscoveryStats
import ca.taibo.mediaplayer.music.DiscoveryTotal
import ca.taibo.mediaplayer.music.PreResolver
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.textEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Torrents laid bare: paste a magnet, pick a file, watch peers, speed and pieces. */
@Composable
fun DiagnosticsPage(services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val streaming = services.streaming ?: return
    val c = AppTheme.colors
    val scope = rememberCoroutineScope()
    var link by rememberSaveable { mutableStateOf("") }
    var opening by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var torrents by remember { mutableStateOf<List<TorrentInfo>>(emptyList()) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var stats by remember { mutableStateOf<TorrentStats?>(null) }
    var discovery by remember { mutableStateOf<DiscoveryStats?>(null) }

    LaunchedEffect(Unit) {
        var ticks = 0
        while (isActive) {
            withContext(Dispatchers.IO) {
                torrents = streaming.engine.torrents().mapNotNull(streaming.engine::added)
                stats = selected?.let { runCatching { streaming.engine.stats(it) }.getOrNull() }
                if (ticks++ % 5 == 0) discovery = streaming.discovery?.let(PreResolver::stats)
            }
            delay(1_000)
        }
    }

    LazyColumn(contentPadding = padding) {
        item { PageBar("Diagnostics", navigator) }
        discovery?.let { d -> item { DiscoveryCounts(d) } }
        item {
            Column(Modifier.padding(horizontal = Space.screen), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it },
                    label = { Text("Paste a magnet") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().textEntry(),
                )
                Button(
                    enabled = link.isNotBlank() && !opening,
                    onClick = {
                        opening = true
                        error = null
                        scope.launch {
                            val opened = withContext(Dispatchers.IO) {
                                runCatching { streaming.sources.open(link.trim(), OPEN_TIMEOUT_SECS) }
                            }
                            opened.onSuccess { selected = it.infoHash; link = "" }
                            error = opened.exceptionOrNull()?.message
                            opening = false
                        }
                    },
                ) { Text(if (opening) "Finding peers…" else "Open") }
                error?.let { Text(it, style = AppTheme.type.caption, color = MaterialTheme.colorScheme.error) }
            }
        }
        items(torrents, key = { it.infoHash }) { torrent ->
            val open = torrent.infoHash == selected
            Column(Modifier.fillMaxWidth().clickable { selected = torrent.infoHash }.padding(Space.screen)) {
                Text(torrent.name, style = AppTheme.type.title, color = if (open) c.accentInk else c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${torrent.files.size} files · ${bytes(torrent.files.sumOf { it.sizeBytes })}", style = AppTheme.type.caption, color = c.muted)
                val s = stats
                if (open && s != null) TorrentDetail(torrent, s, onPlay = { file -> scope.launch { play(services, torrent, file) } })
            }
        }
    }
}

@Composable
private fun DiscoveryCounts(d: DiscoveryStats) {
    val c = AppTheme.colors
    fun n(state: SuggestionState) = d.counts[state] ?: 0
    Column(Modifier.padding(horizontal = Space.screen, vertical = Space.s)) {
        Text("Discovery", style = AppTheme.type.title, color = c.text)
        Text(
            "${n(SuggestionState.Candidate)} candidates · ${n(SuggestionState.Searched)} searched · " +
                "${n(SuggestionState.Verified)} verified · ${n(SuggestionState.Stale)} stale · ${n(SuggestionState.Missing)} missing",
            style = AppTheme.type.caption,
            color = c.text,
        )
        Text(
            "Today: ${d.searchesToday} searches, ${d.resolvesToday} resolves · All time: " +
                "${d.totals[DiscoveryTotal.Verified] ?: 0} verified of ${d.totals[DiscoveryTotal.Attempted] ?: 0} tried, " +
                "${d.totals[DiscoveryTotal.Stalled] ?: 0} stalled",
            style = AppTheme.type.caption,
            color = c.muted,
        )
    }
}

@Composable
private fun TorrentDetail(torrent: TorrentInfo, stats: TorrentStats, onPlay: (TorrentFileInfo) -> Unit) {
    val c = AppTheme.colors
    Column(Modifier.padding(top = Space.s), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        Text(
            "${stats.state} · ↓ ${bytes(stats.downloadBps)}/s · ↑ ${bytes(stats.uploadBps)}/s · " +
                "${stats.peersLive} peers of ${stats.peersSeen} seen",
            style = AppTheme.type.caption,
            color = c.text,
        )
        stats.error?.let { Text(it, style = AppTheme.type.caption, color = MaterialTheme.colorScheme.error) }
        // One cell per 64th of the torrent, darker as more of its pieces are present.
        Row(Modifier.fillMaxWidth().height(14.dp)) {
            stats.pieces.forEach { percent ->
                Box(Modifier.weight(1f).height(14.dp).background(c.accent.copy(alpha = 0.1f + 0.9f * percent / 100f)))
            }
        }
        torrent.files.forEach { file ->
            val have = stats.fileBytes.getOrNull(file.index) ?: 0
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(file.path, style = AppTheme.type.caption, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    LinearProgressIndicator(
                        progress = { if (file.sizeBytes > 0) have.toFloat() / file.sizeBytes else 0f },
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    )
                }
                if (file.audio) {
                    IconButton(onClick = { onPlay(file) }) { Icon(Icons.Filled.PlayArrow, contentDescription = "Play ${file.path}") }
                }
            }
        }
    }
}

// A file played from here becomes a library track, so the player and the cache treat it as any other.
private suspend fun play(services: AppServices, torrent: TorrentInfo, file: TorrentFileInfo) {
    val track = withContext(Dispatchers.IO) {
        val name = file.path.substringAfterLast('/').substringBeforeLast('.')
        val track = Track(MediaId("torrent:${torrent.infoHash}:${file.index}"), name, null, torrent.name, null, null)
        services.library.upsert(track, services.now())
        services.library.addSource(
            track.id, StoredSource(MediaSource.TorrentFile(torrent.infoHash, file.index), file.sizeBytes, false, services.now()),
        )
        track
    }
    services.player.playAll(listOf(track))
}

private fun bytes(n: Long): String = when {
    n >= 1L shl 30 -> "${(n * 10 shr 30) / 10.0} GB"
    n >= 1L shl 20 -> "${(n * 10 shr 20) / 10.0} MB"
    n >= 1L shl 10 -> "${n shr 10} KB"
    else -> "$n B"
}

private const val OPEN_TIMEOUT_SECS = 90
