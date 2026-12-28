package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OfflinePin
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import ca.taibo.mediaplayer.engine.ShowDetail
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.VideoItem
import ca.taibo.mediaplayer.model.VideoQuality
import ca.taibo.mediaplayer.playback.runtime
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.streaming.VideoTarget
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.focusRing
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.WindowClass
import ca.taibo.mediaplayer.ui.design.SelectMark
import ca.taibo.mediaplayer.video.EpisodeEntry
import ca.taibo.mediaplayer.video.LibraryVideoResolver
import ca.taibo.mediaplayer.video.VideoAvailability
import ca.taibo.mediaplayer.video.VideoResolver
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
    val c = AppTheme.colors
    val availability = movie?.let { availabilityOf(VideoTarget(it.tmdbId, it), rememberVideoResolver(services)) }
    LazyColumn(contentPadding = padding) {
        val saved = movie?.let { progress[it.id] }
        item {
            PageBar(movie?.title.orEmpty(), navigator) {
                if (movie != null) ItemMenuButton(movie, services, navigator, played = saved?.played == true, onDeleted = navigator::back)
            }
        }
        if (movie == null) return@LazyColumn
        item { Picture(movie.posterUrl, wideArtwork(movie), movie.artworkUrl) }
        item {
            Column(Modifier.padding(Space.screen).widthIn(max = READABLE_WIDTH), verticalArrangement = Arrangement.spacedBy(Space.s)) {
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
                OutlinedButton(modifier = Modifier.focusRing(), onClick = { services.actions.setPlayed(listOf(movie.id), saved?.played != true) }) {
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
    val c = AppTheme.colors
    val view = remember(seasons, episodes, progress, detail, picked) {
        ShowView(seasons.map { it.number }, episodes, progress, detail, picked)
    }
    val next = view.next
    val season = view.season
    val inSeason = view.inSeason
    val listed = view.listed
    val seasonLoads = remember(tmdbId) { SeasonLoads { id, n -> withContext(Dispatchers.IO) { browse.season(id, n) } } }
    LaunchedEffect(detail?.id, season) {
        if (detail != null && listed != null) seasonLoads.load(detail.id, listed.number)
    }
    val seasonLoad = listed?.let { seasonLoads[it.number] }
    val seasonDetail = (seasonLoad as? Load.Done)?.value
    val rows = view.rows(seasonDetail)
    val title = show?.title ?: detail?.title.orEmpty()
    val year = show?.year ?: detail?.year
    val tmdbShow = detail?.id ?: show?.tmdbId
    // Each row's episode: the file on this device, else TMDB's, which streams and can download.
    val rowItems = remember(rows, tmdbShow, season, title) {
        rows.map { row ->
            row.local ?: if (tmdbShow != null && season != null) {
                TmdbIds.episodeItem(tmdbShow, title, season, row.number, row.title, row.runtimeMin, row.overview, row.stillUrl)
            } else {
                null
            }
        }
    }
    // Select all picks every episode the season lists, on this device or not.
    SelectableItems(remember(rowItems) { rowItems.filterNotNull() })
    val resolver = rememberVideoResolver(services)
    // TMDB's episodes of the season, which Download season keeps offline.
    val streamed = remember(rowItems) { rowItems.filterIsInstance<Episode>().filter { TmdbIds.isVideo(it.id) } }
    val canDownload = resolver.streams && services.streaming?.keeper != null && streamed.isNotEmpty()
    val keptState = rememberKeptProgress(remember(streamed) { streamed.map { it.id } }, services)
    val keptProgress = keptState.progress
    LazyColumn(contentPadding = padding) {
        item { PageBar(title, navigator) { if (show != null) ItemMenuButton(show, services, navigator, onDeleted = navigator::back) } }
        item { Picture(show?.posterUrl ?: detail?.posterUrl, show?.let(::wideArtwork) ?: detail?.backdropUrl, show?.artworkUrl) }
        item {
            Column(Modifier.padding(Space.screen).widthIn(max = READABLE_WIDTH), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(year?.let { "$title ($it)" } ?: title, style = AppTheme.type.display, color = c.text)
                Text(view.counts, style = AppTheme.type.body, color = c.muted)
                About(
                    show?.overview ?: detail?.overview,
                    show?.cast?.ifEmpty { null } ?: detail?.cast?.map { it.name }.orEmpty(),
                    detail?.genres.orEmpty(),
                )
                if (next != null) {
                    Button(modifier = Modifier.focusRing(), onClick = { navigator.playVideo(next.episode, next.startMs) }) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null)
                        Text(next.label)
                    }
                }
            }
        }
        if (season != null) {
            item {
                SeasonBar(
                    view.numbers, season, view.episodeCount(seasonDetail),
                    gaps = view.gaps(seasonDetail),
                    downloads = keptProgress?.let(::keptText),
                    allWatched = view.allWatched,
                    onPick = { picked = it },
                    onMarkAll = if (inSeason.isEmpty()) {
                        null
                    } else {
                        { watched -> services.actions.setPlayed(inSeason.map { it.id }, watched) }
                    },
                    menu = {
                        if (canDownload) {
                            SeasonDownloadButton(
                                streamed, keptState.kept, keptState.onDevice, keptProgress?.complete == true, progress, services,
                            )
                        }
                        // Only a season with episodes on the device has anything to delete.
                        val local = seasons.firstOrNull { it.number == season }
                        if (local != null && inSeason.isNotEmpty()) ItemMenuButton(local, services, navigator)
                    },
                )
            }
        }
        itemsIndexed(rows, key = { _, row -> "${season}:${row.number}:${row.local?.id?.value}" }) { i, row ->
            val target = VideoTarget(tmdbShow, row.local, season, row.number)
            val local = row.local
            if (local != null) {
                EpisodeRow(local, row, progress[local.id], target, services, navigator)
            } else {
                CatalogEpisodeRow(row, rowItems[i] as? Episode, target, title, progress, keptState, services, navigator)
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
                    Column(Modifier.padding(Space.screen).widthIn(max = READABLE_WIDTH), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                        Text(d.year?.let { "${d.title} ($it)" } ?: d.title, style = AppTheme.type.display, color = c.text)
                        d.runtimeMin?.let { Text(runtime(it * 60_000L), style = AppTheme.type.body, color = c.muted) }
                        About(d.overview, d.cast.map { it.name }, d.genres)
                        AvailabilityBadge(availability)
                        if (resolver.streams) StreamPlayButtons(stream, services) { TmdbIds.movieItem(d) }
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
    if (AppTheme.window.wide) {
        // Big screens: a taller poster beside a backdrop cropped to its height, as a cinema-wide
        // strip, so the title and Play stay in view below it.
        val poster = if (AppTheme.window == WindowClass.Expanded) 200.dp else 160.dp
        Row(Modifier.padding(horizontal = Space.screen), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            posterUrl?.let { Artwork(it, Modifier.width(poster).aspectRatio(2f / 3f), RoundedCornerShape(8.dp), fallback = frameUrl) }
            Artwork(wideUrl, Modifier.weight(1f).height(poster * 1.5f).clip(RoundedCornerShape(12.dp)), fallback = frameUrl)
        }
        return
    }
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
    /** "Downloading 3 of 10" while kept episodes download, then "Downloaded". */
    downloads: String? = null,
    allWatched: Boolean,
    onPick: (Int) -> Unit,
    onMarkAll: ((Boolean) -> Unit)?,
    menu: @Composable () -> Unit = {},
) {
    val c = AppTheme.colors
    var open by remember { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = Space.screen)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                OutlinedButton(modifier = Modifier.focusRing(), onClick = { open = true }) {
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
            menu()
        }
        Text(
            (listOf(plural(count, "episode")) + gaps.map { "Missing $it" } + listOfNotNull(downloads)).joinToString(" · "),
            style = AppTheme.type.caption, color = c.muted, modifier = Modifier.padding(vertical = Space.xs),
        )
    }
}

private fun seasonName(n: Int) = if (n == 0) "Specials" else "Season $n"

/** Frame, number and title, length, a progress bar, and a check when watched. ⋮, a long press or a right-click opens its menu. */
@Composable
private fun EpisodeRow(episode: Episode, row: EpisodeEntry, saved: PlaybackProgress?, target: VideoTarget, services: AppServices, navigator: Navigator) {
    val c = AppTheme.colors
    val availability = availabilityOf(target, rememberVideoResolver(services))
    val menu = rememberMenuState()
    // A right-click opens the menu at the pointer; ⋮ opens it under the button.
    val pointerMenu = rememberMenuState()
    val selected = LocalSelection.current.mark(episode.id)
    Box { Row(
        Modifier.fillMaxWidth().selectableClicks(
            episode,
            onClick = { navigator.playVideo(episode, saved?.takeIf { !it.played }?.positionMs ?: 0) },
            onMenu = { at -> if (at == null) menu.show(null) else pointerMenu.show(at) },
        ).selectedTint(selected).padding(start = Space.screen, end = Space.xs, top = Space.s, bottom = Space.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Box(Modifier.width(128.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp))) {
            Artwork(row.stillUrl ?: wideArtwork(episode), Modifier.fillMaxSize(), fallback = episode.artworkUrl)
            if (selected != null) SelectMark(selected, Modifier.align(Alignment.TopStart).padding(Space.xs))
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
        if (saved?.played == true && selected == null) Icon(Icons.Filled.CheckCircle, contentDescription = "Watched", tint = c.accent)
        Box {
            IconButton(onClick = { menu.show(null) }) {
                Icon(Icons.Filled.MoreVert, contentDescription = "More for ${row.title}", tint = c.muted)
            }
            ItemMenu(episode, menu, services, navigator, played = saved?.played == true)
        }
    }
    ItemMenu(episode, pointerMenu, services, navigator, played = saved?.played == true) }
}

/**
 * An episode only TMDB has: a tap finds it a source and plays it, where streaming is set up.
 * [item] is the episode as it streams, which can be picked, kept offline or marked watched.
 */
@Composable
private fun CatalogEpisodeRow(
    row: EpisodeEntry,
    item: Episode?,
    target: VideoTarget,
    showTitle: String,
    progress: Map<MediaId, PlaybackProgress>,
    kept: KeptState,
    services: AppServices,
    navigator: Navigator,
) {
    val c = AppTheme.colors
    val resolver = rememberVideoResolver(services)
    val stream = rememberStreamPlay(target, resolver, services, navigator)
    val availability = stream.badge(availabilityOf(target, resolver, stream.revision, stream.playing))
    val show = target.tmdbId
    val season = target.season
    val playable = resolver.streams && show != null && season != null
    val saved = item?.let { progress[it.id] }
    val play = { if (playable && !stream.finding && item != null) stream.play(stream.resumeMs ?: 0) { item } }
    val menu = rememberMenuState()
    val pointerMenu = rememberMenuState()
    val selected = item?.let { LocalSelection.current.mark(it.id) }
    // The badge is worked out as the row appears; these follow each download as it lands.
    val onDevice = item != null && item.id in kept.onDevice
    val downloading = item != null && item.id in kept.kept && !onDevice
    val clicks = if (item != null) {
        Modifier.selectableClicks(item, onClick = play, onMenu = { at -> if (at == null) menu.show(null) else pointerMenu.show(at) })
    } else {
        Modifier.clickable(enabled = playable && !stream.finding) { play() }
    }
    Box { Row(
        Modifier.fillMaxWidth().then(clicks).selectedTint(selected)
            .padding(start = Space.screen, end = Space.xs, top = Space.s, bottom = Space.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Box(Modifier.width(128.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp))) {
            Artwork(row.stillUrl, Modifier.fillMaxSize())
            if (selected != null) SelectMark(selected, Modifier.align(Alignment.TopStart).padding(Space.xs))
            if (stream.finding) CircularProgressIndicator(Modifier.align(Alignment.Center).size(24.dp), strokeWidth = 2.dp)
            fractionOf(saved, item?.durationMs)?.let { fraction ->
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp),
                    color = c.accent,
                )
            }
        }
        Column(Modifier.weight(1f)) {
            Text("${row.number}. ${row.title}", style = AppTheme.type.title, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            row.runtimeMin?.let { Text(runtime(it * 60_000L), style = AppTheme.type.caption, color = c.muted) }
            row.overview?.let { Overview(it) }
            when {
                downloading -> Text("Downloading", style = AppTheme.type.caption, color = c.accentInk)
                onDevice -> AvailabilityBadge(VideoAvailability.Downloaded)
                else -> AvailabilityBadge(availability)
            }
        }
        if (saved?.played == true && selected == null) Icon(Icons.Filled.CheckCircle, contentDescription = "Watched", tint = c.accent)
        if (playable && availability == VideoAvailability.ReadyToStream && selected == null) {
            IconButton(onClick = { stream.versionsOpen = true }) {
                Icon(Icons.Filled.SwapHoriz, contentDescription = "Choose another version", tint = c.muted)
            }
        }
        if (item != null) {
            Box {
                IconButton(onClick = { menu.show(null) }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = "More for ${row.title}", tint = c.muted)
                }
                ItemMenu(item, menu, services, navigator, played = saved?.played == true)
            }
        }
    }
    if (item != null) ItemMenu(item, pointerMenu, services, navigator, played = saved?.played == true) }
    StreamVersions(stream, services)
}

/**
 * Downloads a season's TMDB episodes, all of them or those not yet watched, to watch offline.
 * While some are kept it offers to stop those that are still downloading.
 */
@Composable
private fun SeasonDownloadButton(
    episodes: List<Episode>,
    kept: Set<MediaId>,
    /** Already downloaded, as by a download cancelled after it finished: nothing to add. */
    onDevice: Set<MediaId>,
    complete: Boolean,
    progress: Map<MediaId, PlaybackProgress>,
    services: AppServices,
) {
    val keeper = services.streaming?.keeper ?: return
    val colors = AppTheme.colors
    val deletions = LocalDeletions.current
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    val unwatched = episodes.filter { progress[it.id]?.played != true }
    fun keep(list: List<Episode>, kept: Boolean, message: String) {
        open = false
        scope.launch {
            withContext(Dispatchers.IO) { keeper.setKept(list.mapNotNull(::offlineKeyOf), kept) }
            deletions?.notify(message)
        }
    }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(
                if (complete || episodes.all { it.id in onDevice }) Icons.Filled.OfflinePin else Icons.Filled.DownloadForOffline,
                contentDescription = "Download season",
                tint = if (kept.isNotEmpty()) colors.accentInk else colors.text,
            )
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            val missing = episodes.filter { it.id !in kept && it.id !in onDevice }
            if (missing.isNotEmpty()) {
                // Once some are downloading, this adds the rest.
                val label = if (missing.size == episodes.size) "Download season" else "Download the rest"
                DropdownMenuItem(
                    text = { Text("$label (${plural(missing.size, "episode")})") },
                    leadingIcon = { Icon(Icons.Filled.DownloadForOffline, contentDescription = null) },
                    onClick = { keep(missing, true, "Downloading ${plural(missing.size, "episode")}") },
                )
            }
            val unwatchedMissing = unwatched.filter { it.id !in kept && it.id !in onDevice }
            if (unwatchedMissing.isNotEmpty() && unwatchedMissing.size < missing.size) {
                DropdownMenuItem(
                    text = { Text("Download unwatched (${plural(unwatchedMissing.size, "episode")})") },
                    leadingIcon = { Icon(Icons.Filled.DownloadForOffline, contentDescription = null) },
                    onClick = { keep(unwatchedMissing, true, "Downloading ${plural(unwatchedMissing.size, "unwatched episode")}") },
                )
            }
            if (kept.isNotEmpty() && !complete) {
                val stopping = episodes.filter { it.id in kept }
                DropdownMenuItem(
                    text = { Text("Cancel downloads") },
                    leadingIcon = { Icon(Icons.Filled.Close, contentDescription = null) },
                    onClick = { keep(stopping, false, "Stopped downloading ${plural(stopping.size, "episode")}") },
                )
            }
            if (missing.isEmpty() && (complete || kept.isEmpty())) {
                DropdownMenuItem(
                    text = { Text("Season downloaded") },
                    leadingIcon = { Icon(Icons.Filled.OfflinePin, contentDescription = null) },
                    enabled = false,
                    onClick = {},
                )
            }
        }
    }
}

@Composable
internal fun rememberStreamPlay(target: VideoTarget, resolver: VideoResolver, services: AppServices, navigator: Navigator): StreamPlay {
    val scope = rememberCoroutineScope()
    val stream = remember(target, resolver) {
        StreamPlay(target, resolver, services.library, scope, { navigator.video?.id }, navigator::playVideo)
    }
    // Read again as the player closes, so Resume offers where it stopped.
    LaunchedEffect(stream, stream.playing, stream.revision) { stream.refresh() }
    return stream
}

/** Play or Resume for a video that streams, with Choose another version once a source is known. */
@Composable
private fun StreamPlayButtons(stream: StreamPlay, services: AppServices, item: () -> Playable) {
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
    StreamVersions(stream, services)
}

@Composable
private fun StreamVersions(stream: StreamPlay, services: AppServices) {
    if (!stream.versionsOpen) return
    VideoVersionSheet(stream.target, stream.resolver, services, onChanged = { stream.revision++ }, onDismiss = { stream.versionsOpen = false })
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
        VideoAvailability.OnServer -> "On your server"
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
        Button(modifier = Modifier.focusRing(), onClick = { onPlay(resumeMs ?: 0) }) {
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
    return bytesLabel(bytes)
}

private fun subtitleLine(sources: List<StoredSource>): String? {
    val subtitles = sources.map { it.source }.filterIsInstance<MediaSource.Subtitle>()
    if (subtitles.isEmpty()) return null
    return "Subtitle files: " + subtitles.joinToString(", ") { it.language ?: "unnamed" }
}
