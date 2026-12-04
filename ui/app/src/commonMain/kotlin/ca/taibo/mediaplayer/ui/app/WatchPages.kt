package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.engine.SeasonDetail
import ca.taibo.mediaplayer.engine.ShowDetail
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.VideoItem
import ca.taibo.mediaplayer.model.VideoQuality
import ca.taibo.mediaplayer.playback.missingEpisodes
import ca.taibo.mediaplayer.playback.nextToWatch
import ca.taibo.mediaplayer.playback.VideoProgress
import ca.taibo.mediaplayer.playback.runtime
import ca.taibo.mediaplayer.streaming.EpisodeEntry
import ca.taibo.mediaplayer.streaming.LibraryVideoResolver
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.streaming.VideoAvailability
import ca.taibo.mediaplayer.streaming.VideoResolver
import ca.taibo.mediaplayer.streaming.VideoTarget
import ca.taibo.mediaplayer.streaming.WatchBrowse
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A movie's or a show's page. */
@Composable
fun WatchPage(route: Route, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    when (route) {
        is Route.Movie -> MoviePage(route, services, navigator, padding)
        is Route.Show -> ShowPage(route, services, navigator, padding)
        is Route.CatalogMovie -> CatalogMoviePage(route, services, navigator, padding)
        is Route.CatalogShow -> CatalogShowPage(route, services, navigator, padding)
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
    val availability = movie?.let { availabilityOf(VideoTarget(it.tmdbId, it), rememberVideoResolver(services)) }
    LazyColumn(contentPadding = padding) {
        item { PageBar(movie?.title.orEmpty(), navigator) }
        if (movie == null) return@LazyColumn
        val saved = progress[movie.id]
        item { Picture(movie.posterUrl, wideArtwork(movie), movie.artworkUrl) }
        item {
            Column(Modifier.padding(Space.screen), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(movie.year?.let { "${movie.title} ($it)" } ?: movie.title, style = AppTheme.type.display, color = c.text)
                val facts = listOfNotNull(movie.durationMs?.let(::runtime), fileSize(sources)).joinToString(" · ")
                if (facts.isNotEmpty()) Text(facts, style = AppTheme.type.body, color = c.muted)
                About(movie)
                Badges(movie.quality)
                AvailabilityBadge(availability)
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
        item { Spacer(Modifier.padding(bottom = Space.xl)) }
    }
}

@Composable
private fun ShowPage(route: Route.Show, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val show = remember(route) { services.library.item(route.id) as? Show }
    val browse = rememberWatchBrowse(services)
    // The library's seasons show alone until TMDB's load, and stay alone offline.
    val detail = show?.tmdbId?.let { id -> (load(id) { browse.show(id).detail } as? Load.Done)?.value }
    if (show == null) {
        LazyColumn(contentPadding = padding) { item { PageBar("", navigator) } }
        return
    }
    ShowBody(show, show.tmdbId, detail, services, navigator, padding)
}

@Composable
private fun CatalogShowPage(route: Route.CatalogShow, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val browse = rememberWatchBrowse(services)
    val page = load(route) { browse.show(route.id) }
    if (page is Load.Done) return ShowBody(page.value.local, route.id, page.value.detail, services, navigator, padding)
    LazyColumn(contentPadding = padding) {
        item { PageBar(route.title, navigator) }
        item { if (page is Load.Failed) Message(page.message) else Spinner() }
    }
}

/**
 * A show's page from the library's [show], TMDB's [detail] for [tmdbId], or both; only episodes on
 * the device play. [detail] may arrive after the first frame.
 */
@Composable
private fun ShowBody(show: Show?, tmdbId: Long?, detail: ShowDetail?, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val library = services.library
    val browse = rememberWatchBrowse(services)
    val seasons by remember(show?.id) { show?.let { library.seasonsOf(it.id) } ?: flowOf(emptyList()) }.collectAsState(emptyList())
    val episodes by remember(show?.id) { show?.let { library.episodesOf(it.id) } ?: flowOf(emptyList()) }.collectAsState(emptyList())
    val progress by remember { library.videoProgress() }.collectAsState(emptyMap())
    var picked by rememberSaveable(show?.id, tmdbId) { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    val c = AppTheme.colors
    val next = nextToWatch(episodes, progress)
    val numbers = WatchBrowse.seasonNumbers(seasons.map { it.number } + episodes.map { it.seasonNumber }, detail)
    // Opens on the season of the episode Play would start.
    val season = picked ?: next?.episode?.seasonNumber ?: (numbers.firstOrNull { it > 0 } ?: numbers.firstOrNull())
    val inSeason = episodes.filter { it.seasonNumber == season }
    // Loaded seasons stay, so going back to one neither reloads it nor reshuffles its rows.
    val seasonLoads = remember(tmdbId) { mutableStateMapOf<Int, Load<SeasonDetail>>() }
    val listed = detail?.seasons?.firstOrNull { it.number == season }
    LaunchedEffect(detail?.id, season) {
        if (detail == null || listed == null || seasonLoads[listed.number] is Load.Done) return@LaunchedEffect
        val n = listed.number
        seasonLoads[n] = Load.Loading
        seasonLoads[n] = withContext(Dispatchers.IO) {
            runCatching<Load<SeasonDetail>> { Load.Done(browse.season(detail.id, n)) }
                .getOrElse { Load.Failed(it.message ?: "TMDB can't be reached.") }
        }
    }
    val seasonLoad = listed?.let { seasonLoads[it.number] ?: Load.Loading }
    val seasonDetail = (seasonLoad as? Load.Done)?.value
    val rows = WatchBrowse.seasonEntries(inSeason, seasonDetail)
    val title = show?.title ?: detail?.title.orEmpty()
    val year = show?.year ?: detail?.year
    LazyColumn(contentPadding = padding) {
        item { PageBar(title, navigator) }
        item { Picture(show?.posterUrl ?: detail?.posterUrl, show?.let(::wideArtwork) ?: detail?.backdropUrl, show?.artworkUrl) }
        item {
            Column(Modifier.padding(Space.screen), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(year?.let { "$title ($it)" } ?: title, style = AppTheme.type.display, color = c.text)
                val total = detail?.seasons?.filter { it.number > 0 }?.sumOf { it.episodeCount } ?: episodes.size
                val counts = listOfNotNull(
                    plural(numbers.count { it > 0 }.takeIf { it > 0 } ?: numbers.size, "season"),
                    plural(total, "episode"),
                    "${episodes.size} on this device".takeIf { detail != null && episodes.isNotEmpty() },
                )
                Text(counts.joinToString(" · "), style = AppTheme.type.body, color = c.muted)
                About(
                    show?.overview ?: detail?.overview,
                    show?.cast?.ifEmpty { null } ?: detail?.cast?.map { it.name }.orEmpty(),
                    detail?.genres.orEmpty(),
                )
                if (next != null) {
                    Button(onClick = { navigator.playVideo(next.episode, next.startMs) }) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null)
                        Text(next.label)
                    }
                }
            }
        }
        if (season != null) {
            item {
                SeasonBar(
                    numbers, season, if (seasonDetail == null) maxOf(rows.size, listed?.episodeCount ?: 0) else rows.size,
                    gaps = if (seasonDetail == null) missingEpisodes(inSeason.map { it.episodeNumber }) else emptyList(),
                    allWatched = inSeason.isNotEmpty() && inSeason.all { progress[it.id]?.played == true },
                    onPick = { picked = it },
                    onMarkAll = if (inSeason.isEmpty()) {
                        null
                    } else {
                        { watched -> scope.launch(Dispatchers.Default) { inSeason.forEach { library.setPlayed(it.id, watched, services.now()) } } }
                    },
                )
            }
        }
        items(rows, key = { "${season}:${it.number}:${it.local?.id?.value}" }) { row ->
            val target = VideoTarget(detail?.id ?: show?.tmdbId, row.local, season, row.number)
            val local = row.local
            if (local != null) {
                EpisodeRow(local, row, progress[local.id], target, services, navigator)
            } else {
                CatalogEpisodeRow(row, target, title, services, navigator)
            }
        }
        when (seasonLoad) {
            Load.Loading -> item { Spinner() }
            is Load.Failed -> item {
                Message(if (inSeason.isEmpty()) seasonLoad.message else "Showing episodes on this device only. ${seasonLoad.message}")
            }
            else -> Unit
        }
        item { Spacer(Modifier.padding(bottom = Space.xl)) }
    }
}

@Composable
private fun CatalogMoviePage(route: Route.CatalogMovie, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val browse = rememberWatchBrowse(services)
    val page = load(route) { browse.movie(route.id) }
    val local = (page as? Load.Done)?.value?.local
    if (local != null) return MoviePage(Route.Movie(local.id), services, navigator, padding)
    val target = VideoTarget(route.id, null)
    val resolver = rememberVideoResolver(services)
    val stream = rememberStreamPlay(target, resolver, services, navigator)
    val availability = stream.badge(availabilityOf(target, resolver, stream.revision, stream.playing))
    val c = AppTheme.colors
    LazyColumn(contentPadding = padding) {
        item { PageBar(route.title, navigator) }
        when (page) {
            Load.Loading -> item { Spinner() }
            is Load.Failed -> item { Message(page.message) }
            is Load.Done -> {
                val d = page.value.detail
                item { Picture(d.posterUrl, d.backdropUrl, null) }
                item {
                    Column(Modifier.padding(Space.screen), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                        Text(d.year?.let { "${d.title} ($it)" } ?: d.title, style = AppTheme.type.display, color = c.text)
                        d.runtimeMin?.let { Text(runtime(it * 60_000L), style = AppTheme.type.body, color = c.muted) }
                        About(d.overview, d.cast.map { it.name }, d.genres)
                        AvailabilityBadge(availability)
                        if (resolver.streams) StreamPlayButtons(stream) { TmdbIds.movieItem(d) }
                    }
                }
                // Room below the last button, so it clears the tabs once scrolled to the end.
                item { Spacer(Modifier.padding(bottom = Space.xl)) }
            }
        }
    }
}

// TMDB's poster beside its backdrop when known; the grabbed frame alone otherwise.
@Composable
private fun Picture(posterUrl: String?, wideUrl: String?, frameUrl: String?) {
    Row(Modifier.padding(horizontal = Space.screen), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        posterUrl?.let { Artwork(it, Modifier.width(96.dp).aspectRatio(2f / 3f), RoundedCornerShape(8.dp), fallback = frameUrl) }
        Artwork(wideUrl, Modifier.weight(1f).aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)), fallback = frameUrl)
    }
}

@Composable
private fun About(item: VideoItem) = About(item.overview, item.cast, emptyList())

@Composable
private fun About(overview: String?, cast: List<String>, genres: List<String>) {
    val c = AppTheme.colors
    if (genres.isNotEmpty()) Text(genres.joinToString(" · "), style = AppTheme.type.caption, color = c.muted)
    overview?.let { Text(it, style = AppTheme.type.body, color = c.text) }
    if (cast.isNotEmpty()) {
        Text("With ${cast.take(5).joinToString(", ")}", style = AppTheme.type.caption, color = c.muted)
    }
}

// The season dropdown, "8 episodes · Missing E3", and the whole-season watched action.
@Composable
private fun SeasonBar(
    seasons: List<Int>,
    season: Int,
    count: Int,
    gaps: List<String>,
    allWatched: Boolean,
    onPick: (Int) -> Unit,
    onMarkAll: ((Boolean) -> Unit)?,
) {
    val c = AppTheme.colors
    var open by remember { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = Space.screen)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                OutlinedButton(onClick = { open = true }) {
                    Text(seasonName(season))
                    Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
                }
                DropdownMenu(open, onDismissRequest = { open = false }) {
                    seasons.forEach {
                        DropdownMenuItem(
                            text = { Text(seasonName(it)) },
                            onClick = {
                                onPick(it)
                                open = false
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            if (onMarkAll != null) {
                TextButton(onClick = { onMarkAll(!allWatched) }) { Text(if (allWatched) "Mark unwatched" else "Mark season watched") }
            }
        }
        Text(
            (listOf(plural(count, "episode")) + gaps.map { "Missing $it" }).joinToString(" · "),
            style = AppTheme.type.caption, color = c.muted, modifier = Modifier.padding(vertical = Space.xs),
        )
    }
}

private fun seasonName(n: Int) = if (n == 0) "Specials" else "Season $n"

private fun plural(n: Int, word: String) = "$n $word${if (n == 1) "" else "s"}"

/** Frame, number and title, length, a progress bar, and a check when watched. Long-press toggles watched. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EpisodeRow(episode: Episode, row: EpisodeEntry, saved: PlaybackProgress?, target: VideoTarget, services: AppServices, navigator: Navigator) {
    val c = AppTheme.colors
    val availability = availabilityOf(target, rememberVideoResolver(services))
    val scope = rememberCoroutineScope()
    Row(
        Modifier.fillMaxWidth().combinedClickable(
            onClick = { navigator.playVideo(episode, saved?.takeIf { !it.played }?.positionMs ?: 0) },
            onLongClick = { scope.launch { toggleWatched(episode, saved, services) } },
        ).padding(horizontal = Space.screen, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Box(Modifier.width(128.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp))) {
            Artwork(row.stillUrl ?: wideArtwork(episode), Modifier.fillMaxSize(), fallback = episode.artworkUrl)
            fractionOf(saved, episode.durationMs)?.let { fraction ->
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp),
                    color = c.accent,
                )
            }
        }
        Column(Modifier.weight(1f)) {
            Text(
                "${episode.episodeNumber}. ${row.title}", style = AppTheme.type.title, color = c.text,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            val facts = listOfNotNull(episode.durationMs?.let(::runtime), episode.quality?.resolution).joinToString(" · ")
            if (facts.isNotEmpty()) Text(facts, style = AppTheme.type.caption, color = c.muted)
            row.overview?.let { Overview(it) }
            AvailabilityBadge(availability)
        }
        if (saved?.played == true) Icon(Icons.Filled.CheckCircle, contentDescription = "Watched", tint = c.accent)
    }
}

/** An episode only TMDB has: a tap finds it a source and plays it, where streaming is set up. */
@Composable
private fun CatalogEpisodeRow(row: EpisodeEntry, target: VideoTarget, showTitle: String, services: AppServices, navigator: Navigator) {
    val c = AppTheme.colors
    val resolver = rememberVideoResolver(services)
    val stream = rememberStreamPlay(target, resolver, services, navigator)
    val availability = stream.badge(availabilityOf(target, resolver, stream.revision, stream.playing))
    val show = target.tmdbId
    val season = target.season
    val item = { TmdbIds.episodeItem(show!!, showTitle, season!!, row.number, row.title, row.runtimeMin, row.overview, row.stillUrl) }
    val playable = resolver.streams && show != null && season != null
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = playable && !stream.finding) { stream.play(stream.resumeMs ?: 0, item) }
            .padding(horizontal = Space.screen, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Box(Modifier.width(128.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp))) {
            Artwork(row.stillUrl, Modifier.fillMaxSize())
            if (stream.finding) CircularProgressIndicator(Modifier.align(Alignment.Center).size(24.dp), strokeWidth = 2.dp)
        }
        Column(Modifier.weight(1f)) {
            Text("${row.number}. ${row.title}", style = AppTheme.type.title, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            row.runtimeMin?.let { Text(runtime(it * 60_000L), style = AppTheme.type.caption, color = c.muted) }
            row.overview?.let { Overview(it) }
            AvailabilityBadge(availability)
        }
        if (playable && availability == VideoAvailability.ReadyToStream) {
            IconButton(onClick = { stream.versionsOpen = true }) {
                Icon(Icons.Filled.SwapHoriz, contentDescription = "Choose another version", tint = c.muted)
            }
        }
    }
    StreamVersions(stream)
}

/** Where Play stands for a video that streams: finding a source, its answer, and the version sheet. */
@Stable
internal class StreamPlay(
    val target: VideoTarget,
    val resolver: VideoResolver,
    val services: AppServices,
    private val navigator: Navigator,
    private val scope: CoroutineScope,
) {
    var finding by mutableStateOf(false)
        private set

    /** True when the last Play found nothing, for the badge when the resolver saved no answer. */
    var failed by mutableStateOf(false)
        private set

    /** Bumped when a source may have changed, so the badge and versions are read again. */
    var revision by mutableStateOf(0)
    var resumeMs by mutableStateOf<Long?>(null)
    var hasVersions by mutableStateOf(false)
    var versionsOpen by mutableStateOf(false)

    // Only this video's own rows re-read their state as its player opens and closes.
    val playing: Boolean get() = navigator.video?.id?.let { it == TmdbIds.idOf(target) } == true

    /** Finds a source, searching if none is known, then plays [item] from [startMs]; else says it's not available. */
    fun play(startMs: Long, item: () -> Playable) {
        if (finding) return
        scope.launch {
            finding = true
            val found = try {
                withContext(Dispatchers.IO) { resolver.resolve(target) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } finally {
                finding = false
            }
            val plays = found == VideoAvailability.ReadyToStream || found == VideoAvailability.Downloaded
            failed = !plays
            revision++
            if (plays) navigator.playVideo(item(), startMs)
        }
    }

    /** The badge: what the resolver knows, else Not available after a Play that found nothing. */
    fun badge(known: VideoAvailability?) = known ?: VideoAvailability.NotFound.takeIf { failed }
}

@Composable
internal fun rememberStreamPlay(target: VideoTarget, resolver: VideoResolver, services: AppServices, navigator: Navigator): StreamPlay {
    val scope = rememberCoroutineScope()
    val stream = remember(target, resolver) { StreamPlay(target, resolver, services, navigator, scope) }
    // Read again as the player closes, so Resume offers where it stopped.
    LaunchedEffect(stream, stream.playing, stream.revision) {
        val id = TmdbIds.idOf(target) ?: return@LaunchedEffect
        stream.resumeMs = withContext(Dispatchers.IO) { VideoProgress.resumePoint(services.library.progress(id)) }
        stream.hasVersions = withContext(Dispatchers.IO) { resolver.versions(target).isNotEmpty() }
    }
    return stream
}

/** Play or Resume for a video that streams, with Choose another version once a source is known. */
@Composable
private fun StreamPlayButtons(stream: StreamPlay, item: () -> Playable) {
    val c = AppTheme.colors
    if (stream.finding) {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Text("Finding a source…", style = AppTheme.type.body, color = c.muted)
        }
    } else {
        PlayButtons(resumeMs = stream.resumeMs, onPlay = { stream.play(it, item) })
    }
    if (stream.hasVersions) {
        TextButton(onClick = { stream.versionsOpen = true }) {
            Icon(Icons.Filled.SwapHoriz, contentDescription = null)
            Text("Choose another version", modifier = Modifier.padding(start = Space.xs))
        }
    }
    StreamVersions(stream)
}

@Composable
private fun StreamVersions(stream: StreamPlay) {
    if (!stream.versionsOpen) return
    VideoVersionSheet(stream.target, stream.resolver, stream.services, onChanged = { stream.revision++ }, onDismiss = { stream.versionsOpen = false })
}

@Composable
private fun Overview(text: String) {
    Text(text, style = AppTheme.type.caption, color = AppTheme.colors.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun rememberVideoResolver(services: AppServices): VideoResolver =
    services.video?.resolver ?: remember(services) { LibraryVideoResolver(services.library) }

/** What the resolver knows of [target], then what its pre-resolve finds, again whenever [keys] change. */
@Composable
private fun availabilityOf(target: VideoTarget, resolver: VideoResolver, vararg keys: Any?): VideoAvailability? {
    var state by remember(target) { mutableStateOf<VideoAvailability?>(null) }
    LaunchedEffect(target, *keys) {
        state = withContext(Dispatchers.IO) { resolver.known(target) }
        withContext(Dispatchers.IO) { resolver.preResolve(target) }?.let { state = it }
    }
    return state
}

/** The availability badge; nothing while unknown. */
@Composable
private fun AvailabilityBadge(availability: VideoAvailability?) {
    val label = when (availability) {
        VideoAvailability.Downloaded -> "Downloaded"
        VideoAvailability.ReadyToStream -> "Ready to stream"
        VideoAvailability.NotFound -> "Not available"
        null -> return
    }
    Text(label, style = AppTheme.type.caption, color = AppTheme.colors.accentInk)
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
