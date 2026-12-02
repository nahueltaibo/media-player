package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.db.CandidateState
import ca.taibo.mediaplayer.db.TorrentCandidate
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.streaming.AlbumAvailability
import ca.taibo.mediaplayer.streaming.TrackAvailability
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val RETRY = "retry"

/** Other torrents for an album, to switch to when the match is wrong or slow, and Retry search. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VersionSheet(
    album: Album,
    tracks: List<Track>,
    services: AppServices,
    onChanged: (AlbumAvailability) -> Unit,
    onDismiss: () -> Unit,
) {
    val streaming = services.streaming ?: return
    val c = AppTheme.colors
    var versions by remember { mutableStateOf<List<TorrentCandidate>?>(null) }
    // The link being tried, or RETRY while searching.
    var busy by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    suspend fun refresh() {
        versions = withContext(Dispatchers.IO) { streaming.resolver.versions(album) }
    }
    LaunchedEffect(Unit) { refresh() }

    fun run(key: String, block: suspend () -> String?) = scope.launch {
        busy = key
        message = null
        message = withContext(Dispatchers.IO) { block() }
        if (message == null) {
            onChanged(withContext(Dispatchers.IO) { streaming.resolver.availability(album, tracks) })
            if (services.player.state.value.current?.track?.albumId == album.id) services.player.reload()
        }
        refresh()
        busy = null
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = c.surface) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = Space.screen).padding(bottom = Space.xxl),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            Text("Choose another version", style = AppTheme.type.section, color = c.text)
            Text(
                "Other torrents for this album. Pick one when the songs are wrong or slow.",
                style = AppTheme.type.caption,
                color = c.muted,
            )
            val list = versions
            when {
                list == null -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                list.isEmpty() -> Text("The search found no torrents for this album.", style = AppTheme.type.body, color = c.text)
                else -> LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(list, key = { it.link }) { version ->
                        VersionRow(version, working = busy == version.link, enabled = busy == null && version.state != CandidateState.Chosen) {
                            run(version.link) { streaming.resolver.choose(album, tracks, version.link) }
                        }
                    }
                }
            }
            message?.let { Text(it, style = AppTheme.type.body, color = c.accentInk) }
            OutlinedButton(onClick = {
                run(RETRY) {
                    val result = streaming.resolver.retry(album, tracks)
                    if (result is AlbumAvailability.Known && result.tracks.values.all { it == TrackAvailability.NotFound }) {
                        "Still nothing fits this album."
                    } else {
                        null
                    }
                }
            }, enabled = busy == null) {
                if (busy == RETRY) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Filled.Refresh, contentDescription = null)
                }
                Text("Retry search", modifier = Modifier.padding(start = Space.xs))
            }
        }
    }
}

@Composable
internal fun VersionRow(
    version: TorrentCandidate,
    working: Boolean,
    enabled: Boolean,
    describe: (TorrentCandidate) -> String = ::describe,
    onPick: () -> Unit,
) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onPick).padding(vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(version.title, style = AppTheme.type.body, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val detail = listOfNotNull(
                if (version.webSeed) "Web seed" else version.seeders?.let { "$it seeders" },
                version.sizeBytes?.let(::size),
                describe(version),
            ).joinToString(" · ")
            Text(detail, style = AppTheme.type.caption, color = if (version.state == CandidateState.Chosen) c.accentInk else c.muted)
        }
        if (working) CircularProgressIndicator(Modifier.padding(start = Space.s).size(20.dp), strokeWidth = 2.dp)
    }
}

private fun describe(v: TorrentCandidate): String = when (v.state) {
    CandidateState.Chosen -> "In use"
    CandidateState.Fits -> songs(v.matched) + " matched"
    CandidateState.Unfit -> "Only " + songs(v.matched) + " matched"
    CandidateState.Unreachable -> "No peer answered"
    CandidateState.Stalled -> "Stalled while playing"
    CandidateState.Untried -> "Not tried"
}

private fun songs(n: Int?) = if (n == 1) "1 song" else "${n ?: 0} songs"

private fun size(bytes: Long): String {
    val mb = bytes / (1L shl 20)
    return if (mb >= 1024) "${mb * 10 / 1024 / 10.0} GB" else "$mb MB"
}
