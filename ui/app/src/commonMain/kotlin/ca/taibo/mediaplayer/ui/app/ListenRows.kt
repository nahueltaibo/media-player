package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.playback.UNSUPPORTED_FORMAT_MESSAGE
import ca.taibo.mediaplayer.playback.episodeDate
import ca.taibo.mediaplayer.playback.runtime
import ca.taibo.mediaplayer.playback.timeLeft
import ca.taibo.mediaplayer.streaming.EpisodeDownload
import ca.taibo.mediaplayer.streaming.PlaySource
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

internal const val DOWNLOADING = "Downloading…"

/**
 * One episode: its date, title, length or time left, progress, played check, and its download.
 * A tap plays it, a long press marks it played or unplayed. With [showArtwork] it shows the
 * podcast's picture too, as rows mixing podcasts do.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun EpisodeRow(
    services: AppServices,
    episode: PodcastEpisode,
    progress: PlaybackProgress?,
    downloaded: Boolean,
    showArtwork: Boolean = false,
) {
    val c = AppTheme.colors
    val scope = rememberCoroutineScope()
    val downloads = services.downloads
    val states by remember(downloads) { downloads?.states ?: flowOf(emptyMap()) }.collectAsState(emptyMap())
    val download = states[episode.id]
    val player by services.player.state.collectAsState()
    val current = player.current?.item?.id == episode.id
    val played = progress?.played == true
    val started = progress != null && !played && progress.positionMs > 0
    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(
                onClick = { scope.launch { playEpisode(services, episode) } },
                onLongClick = { scope.launch(Dispatchers.Default) { services.library.setPlayed(episode.id, !played, services.now()) } },
                onLongClickLabel = if (played) "Mark unplayed" else "Mark played",
            )
            .padding(horizontal = Space.screen, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showArtwork) {
            Artwork(episode.artworkUrl, Modifier.size(56.dp), RoundedCornerShape(6.dp), placeholder = Icons.Filled.Podcasts)
        }
        Column(Modifier.weight(1f).padding(start = if (showArtwork) Space.m else 0.dp)) {
            val when_ = episode.publishedAtMs?.let { episodeDate(it, services.now()) }
            val length = if (started) timeLeft(progress.positionMs, progress.durationMs ?: episode.durationMs) else episode.durationMs?.let(::runtime)
            val podcast = episode.podcastTitle?.takeIf { showArtwork }
            Text(
                listOfNotNull(podcast, when_, length).joinToString(" · "),
                style = AppTheme.type.caption,
                color = c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                episode.title,
                style = AppTheme.type.title,
                color = if (current) c.accentInk else if (played) c.muted else c.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (started) {
                val total = progress.durationMs ?: episode.durationMs
                if (total != null && total > 0) {
                    LinearProgressIndicator(
                        progress = { (progress.positionMs.toFloat() / total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().padding(top = Space.xs),
                        color = c.accent,
                        trackColor = c.line,
                    )
                }
            }
            val status = when {
                current && player.error != null -> player.error?.let(::playbackError)
                download is EpisodeDownload.Downloading ->
                    DOWNLOADING + (download.fraction?.let { " ${(it * 100).toInt()}%" } ?: "")
                download is EpisodeDownload.Queued -> DOWNLOADING
                download is EpisodeDownload.WaitingForWifi -> WAITING_FOR_WIFI
                download is EpisodeDownload.Failed -> download.message
                downloaded -> "Downloaded"
                else -> null
            }
            status?.let { Text(it, style = AppTheme.type.caption, color = c.accentInk, modifier = Modifier.padding(top = Space.xs)) }
        }
        if (played) Icon(Icons.Filled.CheckCircle, contentDescription = "Played", tint = c.muted, modifier = Modifier.size(20.dp))
        if (downloads != null) {
            when {
                downloaded -> IconButton(onClick = { scope.launch(Dispatchers.Default) { downloads.remove(episode.id) } }) {
                    Icon(Icons.Filled.Delete, contentDescription = "Remove download", tint = c.muted)
                }
                download != null && download !is EpisodeDownload.Failed -> IconButton(onClick = { downloads.cancel(episode.id) }) {
                    Icon(Icons.Filled.Close, contentDescription = "Cancel download", tint = c.muted)
                }
                else -> IconButton(onClick = { downloads.download(episode) }) {
                    Icon(Icons.Filled.Download, contentDescription = "Download", tint = c.text)
                }
            }
        }
    }
}

/** What a row or the player says when an episode didn't play. */
internal fun playbackError(error: String): String = when {
    error == INSECURE_MESSAGE || error == UNSUPPORTED_FORMAT -> error
    else -> "Couldn't play this episode ($error)"
}

internal const val INSECURE_MESSAGE = PlaySource.INSECURE_MESSAGE
internal const val UNSUPPORTED_FORMAT = UNSUPPORTED_FORMAT_MESSAGE
