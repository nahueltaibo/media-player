package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.VideoQuality
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.launch

/** A movie's or a show's page. */
@Composable
fun WatchPage(route: Route, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    when (route) {
        is Route.Movie -> MoviePage(route, services, navigator, padding)
        is Route.Show -> ShowPage(route, services, navigator, padding)
        else -> Unit
    }
}

@Composable
private fun MoviePage(route: Route.Movie, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val library = services.library
    val movie = remember(route) { library.item(route.id) as? Movie }
    val sources = remember(route) { library.sources(route.id) }
    val progress by remember { library.videoProgress() }.collectAsState(emptyMap())
    val scope = rememberCoroutineScope()
    val c = AppTheme.colors
    LazyColumn(contentPadding = padding) {
        item { PageBar(movie?.title.orEmpty(), navigator) }
        if (movie == null) return@LazyColumn
        val saved = progress[movie.id]
        item {
            Artwork(
                movie.artworkUrl,
                Modifier.padding(horizontal = Space.screen).fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)),
            )
        }
        item {
            Column(Modifier.padding(Space.screen), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(movie.year?.let { "${movie.title} ($it)" } ?: movie.title, style = AppTheme.type.display, color = c.text)
                val facts = listOfNotNull(movie.durationMs?.let(::runtime), fileSize(sources)).joinToString(" · ")
                if (facts.isNotEmpty()) Text(facts, style = AppTheme.type.body, color = c.muted)
                Badges(movie.quality)
                subtitleLine(sources)?.let { Text(it, style = AppTheme.type.caption, color = c.muted) }
                PlayButtons(
                    resumeMs = saved?.takeIf { !it.played && it.positionMs > 0 }?.positionMs,
                    onPlay = { navigator.playVideo(movie, it) },
                )
                OutlinedButton(onClick = { scope.launch { toggleWatched(movie, saved, services) } }) {
                    if (saved?.played == true) Icon(Icons.Filled.Check, contentDescription = null)
                    Text(if (saved?.played == true) "Watched" else "Mark watched")
                }
            }
        }
    }
}

@Composable
private fun ShowPage(route: Route.Show, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val title = remember(route) { services.library.item(route.id)?.title.orEmpty() }
    LazyColumn(contentPadding = padding) { item { PageBar(title, navigator) } }
}

/** Play from the start, or Resume with Start over beside it. [onPlay] gets the start position. */
@Composable
internal fun PlayButtons(resumeMs: Long?, onPlay: (Long) -> Unit, label: String? = null) {
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        Button(onClick = { onPlay(resumeMs ?: 0) }) {
            Icon(Icons.Filled.PlayArrow, contentDescription = null)
            Text(label ?: if (resumeMs != null) "Resume from ${formatTime(resumeMs)}" else "Play")
        }
        if (resumeMs != null) OutlinedButton(onClick = { onPlay(0) }) { Text("Start over") }
    }
}

/** 4K, 1080p, HDR and codec badges, as Radarr shows a file's quality. */
@Composable
internal fun Badges(quality: VideoQuality?) {
    val labels = listOfNotNull(quality?.resolution, "HDR".takeIf { quality?.hdr == true }, quality?.codec?.let(::codecLabel))
    if (labels.isEmpty()) return
    val c = AppTheme.colors
    Row(horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalAlignment = Alignment.CenterVertically) {
        labels.forEach {
            Box(Modifier.clip(RoundedCornerShape(4.dp)).background(c.surface2).padding(horizontal = 6.dp, vertical = 2.dp)) {
                Text(it, style = AppTheme.type.label, color = c.text)
            }
        }
    }
}

internal fun codecLabel(codec: String) = when (codec) {
    "h264" -> "H.264"
    "mpeg2" -> "MPEG-2"
    "mpeg4" -> "MPEG-4"
    else -> codec.uppercase()
}

/** "2 h 16 min" or "48 min". */
internal fun runtime(ms: Long): String {
    val minutes = (ms + 30_000) / 60_000
    return if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min" else "$minutes min"
}

/** The video file's size, such as "8.4 GB", from its source row. */
internal fun fileSize(sources: List<StoredSource>): String? {
    val bytes = sources.firstOrNull { it.source is MediaSource.UserFile }?.sizeBytes ?: return null
    val gb = bytes / 1_000_000_000.0
    return if (gb >= 1) "${(gb * 10).toLong() / 10.0} GB" else "${bytes / 1_000_000} MB"
}

private fun subtitleLine(sources: List<StoredSource>): String? {
    val subtitles = sources.map { it.source }.filterIsInstance<MediaSource.Subtitle>()
    if (subtitles.isEmpty()) return null
    return "Subtitle files: " + subtitles.joinToString(", ") { it.language ?: "unnamed" }
}
