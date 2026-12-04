package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.engine.FeedUnreadableException
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.PlaybackProfile
import ca.taibo.mediaplayer.model.Podcast
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.playback.ListenSettings
import ca.taibo.mediaplayer.playback.speedKey
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A podcast's page: what it is, Subscribe, its speed, and its episodes, newest first. */
@Composable
internal fun PodcastPage(route: Route.Podcast, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val c = AppTheme.colors
    val library = services.library
    val podcasts = services.podcasts
    val scope = rememberCoroutineScope()
    val podcast by produceState<Podcast?>(null, route.id) {
        value = withContext(Dispatchers.IO) { library.item(route.id) as? Podcast }
    }
    // Opening the page reads the feed: a search hit isn't in the library yet, a subscription refreshes.
    var feedError by remember(route.id) { mutableStateOf<String?>(null) }
    var stored by remember(route.id) { mutableStateOf<Podcast?>(null) }
    LaunchedEffect(route.id) {
        if (podcasts == null) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val hit = route.hit
                if (hit != null && library.item(route.id) == null) {
                    podcasts.open(hit)
                } else {
                    podcasts.refresh(route.id)
                    library.item(route.id) as? Podcast
                }
            }
        }
        result.onSuccess { stored = it }.onFailure {
            feedError = if (it is FeedUnreadableException) "This feed can't be read" else it.message ?: "This feed can't be read"
        }
    }
    val shown = stored ?: podcast
    val subscribed by remember(route.id) { library.isSubscribed(route.id) }.collectAsState(false)
    val episodes by remember(route.id) { library.podcastEpisodes(route.id) }.collectAsState(null)
    val downloaded by remember(route.id, services.downloads) {
        if (services.downloads != null) library.downloadedEpisodes(route.id) else flowOf(emptyMap())
    }.collectAsState(emptyMap())

    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
        item {
            Row(Modifier.fillMaxWidth().padding(top = Space.s), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = navigator::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = c.text) }
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = Space.screen), verticalAlignment = Alignment.CenterVertically) {
                Artwork(
                    shown?.artworkUrl ?: route.hit?.artworkUrl, Modifier.size(120.dp), RoundedCornerShape(10.dp),
                    placeholder = Icons.Filled.Podcasts,
                )
                Column(Modifier.weight(1f).padding(start = Space.l)) {
                    Text(shown?.title ?: route.title, style = AppTheme.type.section, color = c.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    (shown?.author ?: route.hit?.author)?.let {
                        Text(it, style = AppTheme.type.body, color = c.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        shown?.overview?.let { item { Description(it) } }
        item {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Space.screen, vertical = Space.s),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (podcasts != null && shown != null) {
                    if (subscribed) {
                        OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { podcasts.unsubscribe(route.id) } }) { Text("Unsubscribe") }
                    } else {
                        Button(onClick = { scope.launch(Dispatchers.IO) { podcasts.subscribe(route.id) } }) { Text("Subscribe") }
                    }
                }
                if (services.player.speedSupported) SpeedChip(services, route.id)
            }
        }
        feedError?.let { item { MessageRow(it) } }
        val list = episodes
        when {
            list == null -> item { LoadingRow("Loading episodes…") }
            list.isEmpty() && feedError == null -> item { LoadingRow("Reading the feed…") }
            else -> items(list.distinctBy { it.episode.id }, key = { it.episode.id.value }) { row ->
                EpisodeRow(services, row.episode, row.progress, downloaded = row.episode.id in downloaded)
            }
        }
        item { Spacer(Modifier.padding(bottom = Space.xl)) }
    }
}

@Composable
private fun Description(text: String) {
    var expanded by remember(text) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = Space.screen, vertical = Space.s)) {
        Text(
            text,
            style = AppTheme.type.body,
            color = AppTheme.colors.text,
            maxLines = if (expanded) Int.MAX_VALUE else 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (!expanded) TextButton(onClick = { expanded = true }, contentPadding = PaddingValues(0.dp)) { Text("More") }
    }
}

/**
 * The speed a podcast's episodes or a book's parts play at, saved under [key], the podcast or the
 * book. When one of them is playing, the change applies at once.
 */
@Composable
internal fun SpeedChip(services: AppServices, key: MediaId) {
    val settings = remember(services) { ListenSettings(services.library) }
    var speed by remember(key) { mutableStateOf(1f) }
    var open by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(key) { speed = withContext(Dispatchers.IO) { settings.speed(key) } }
    Box {
        AssistChip(
            onClick = { open = true },
            label = { Text("${speedLabel(speed)} speed") },
            leadingIcon = { Icon(Icons.Filled.Speed, contentDescription = null) },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            PlaybackProfile.Podcast.speedChoices.forEach { choice ->
                DropdownMenuItem(text = { Text(speedLabel(choice)) }, onClick = {
                    open = false
                    speed = choice
                    scope.launch(Dispatchers.IO) { settings.setSpeed(key, choice) }
                    val current = services.player.state.value.current?.item
                    if (current != null && speedKey(current) == key) services.player.setSpeed(choice)
                })
            }
        }
    }
}

/** "1×", "0.75×", "1.5×". */
internal fun speedLabel(speed: Float): String {
    val text = if (speed % 1f == 0f) speed.toInt().toString() else speed.toString()
    return "$text×"
}
