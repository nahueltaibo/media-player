package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.db.CandidateState
import ca.taibo.mediaplayer.db.TorrentCandidate
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.video.VideoAvailability
import ca.taibo.mediaplayer.video.VideoResolver
import ca.taibo.mediaplayer.streaming.VideoTarget
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.focusRing
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val RETRY = "retry"

/** Other torrents for a movie or episode, to switch to when the match is wrong or slow, and Retry search. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VideoVersionSheet(
    target: VideoTarget,
    resolver: VideoResolver,
    services: AppServices,
    onChanged: (VideoAvailability?) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = AppTheme.colors
    var versions by remember { mutableStateOf<List<TorrentCandidate>?>(null) }
    // The link being tried, or RETRY while searching.
    var busy by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    suspend fun refresh() {
        versions = withContext(Dispatchers.IO) { resolver.versions(target) }
    }
    LaunchedEffect(Unit) { refresh() }
    fun inUse() = TmdbIds.idOf(target)?.let { services.streaming?.sources?.playable(it) }

    fun run(key: String, block: suspend () -> String?) = scope.launch {
        busy = key
        message = null
        val before = withContext(Dispatchers.IO) { inUse() }
        message = withContext(Dispatchers.IO) { block() }
        if (message == null) {
            onChanged(withContext(Dispatchers.IO) { resolver.known(target) })
            // The open video moves to the new torrent from where it was; a retry that kept it doesn't interrupt.
            val video = services.video?.playback
            val open = video?.state?.value
            val item = open?.item
            val changed = withContext(Dispatchers.IO) { inUse() } != before
            if (changed && item != null && item.id == TmdbIds.idOf(target)) video.play(item, open.positionMs)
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
                "Other torrents for this video. Pick one when it's the wrong video, or slow.",
                style = AppTheme.type.caption,
                color = c.muted,
            )
            val list = versions
            when {
                list == null -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                list.isEmpty() -> Text("The search found no torrents for this video.", style = AppTheme.type.body, color = c.text)
                else -> LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(list, key = { it.link }) { version ->
                        VersionRow(
                            version, working = busy == version.link,
                            enabled = busy == null && version.state != CandidateState.Chosen, describe = ::describeVideo,
                        ) {
                            run(version.link) { resolver.choose(target, version.link) }
                        }
                    }
                }
            }
            message?.let { Text(it, style = AppTheme.type.body, color = c.accentInk) }
            OutlinedButton(modifier = Modifier.focusRing(), onClick = {
                run(RETRY) { if (resolver.retry(target) == VideoAvailability.NotFound) "Still nothing fits this video." else null }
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

private fun describeVideo(v: TorrentCandidate): String = when (v.state) {
    CandidateState.Chosen -> "In use"
    CandidateState.Fits -> "Holds this video"
    CandidateState.Unfit -> "Doesn't hold this video"
    CandidateState.Unreachable -> "No peer answered"
    CandidateState.Stalled -> "Stalled while playing"
    CandidateState.Untried -> "Not tried"
}
