package ca.taibo.mediaplayer.ui.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.compose.ui.graphics.vector.ImageVector
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.MiniPlayer
import ca.taibo.mediaplayer.ui.design.MiniPlayerState
import ca.taibo.mediaplayer.ui.design.ThemeMode

/** The three bottom tabs. Podcasts and audiobooks share Listen. */
enum class Tab(val label: String, val icon: ImageVector, val kinds: Set<MediaKind>) {
    Music("Music", Icons.Filled.LibraryMusic, setOf(MediaKind.Music)),
    Watch("Watch", Icons.Filled.Movie, setOf(MediaKind.Video)),
    Listen("Listen", Icons.Filled.Headphones, setOf(MediaKind.Podcast, MediaKind.Audiobook)),
}

/** The app shell. [about] lines describe the build, such as the engine version, in Settings. */
@Composable
fun App(services: AppServices, about: List<String>) {
    var themeMode by rememberSaveable { mutableStateOf(ThemeMode.System) }
    var settingsOpen by remember { mutableStateOf(false) }
    val navigator = remember { Navigator() }
    val playing by services.player.state.collectAsState()
    val book = playingBook(services, playing)

    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = navigator.canGoBack,
        onBackCompleted = navigator::back,
    )

    AppTheme(themeMode) {
        val c = AppTheme.colors
        Box(Modifier.fillMaxSize()) {
            Scaffold(
                containerColor = c.bg,
                bottomBar = {
                    // A video plays full screen, without the tabs or the mini player.
                    if (navigator.video == null) Column {
                        val current = playing.current
                        val waiting = waitingForWifi(services)
                        if (current != null) {
                            // A book shows as the book, with the chapter under it, and its progress across the book.
                            val part = current.item as? BookPart
                            val chapter = book?.let { chapterAt(it, playing.bookPositionMs ?: 0) }?.takeIf { it >= 0 }
                            val subtitle = current.track?.artistName ?: (current.item as? PodcastEpisode)?.podcastTitle
                                ?: chapter?.let { book.chapters[it].title } ?: part?.author
                            val progress = if (part != null) {
                                playing.bookDurationMs?.takeIf { it > 0 }?.let { (playing.bookPositionMs ?: 0).toFloat() / it }
                            } else {
                                playing.durationMs?.takeIf { it > 0 }?.let { playing.positionMs.toFloat() / it }
                            }
                            MiniPlayer(
                                MiniPlayerState(
                                    part?.bookTitle ?: current.item.title,
                                    if (waiting) WAITING_FOR_WIFI else subtitle,
                                    playing.playing,
                                    progress,
                                ),
                                onOpen = { navigator.nowPlayingOpen = true },
                                onPlayPause = services.player::playPause,
                                artwork = artworkOrNull(current.item.artworkUrl),
                            )
                        }
                        NavigationBar(containerColor = c.bg) {
                            Tab.entries.forEach {
                                NavigationBarItem(
                                    selected = it == navigator.tab,
                                    onClick = { navigator.select(it) },
                                    icon = { Icon(it.icon, contentDescription = null) },
                                    label = { Text(it.label) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = c.onAccent,
                                        indicatorColor = c.accent,
                                        selectedTextColor = c.text,
                                        unselectedIconColor = c.muted,
                                        unselectedTextColor = c.muted,
                                    ),
                                )
                            }
                        }
                    }
                },
            ) { padding ->
                val route = navigator.route
                when {
                    route != null -> MusicPage(route, services, navigator, padding)
                    navigator.tab == Tab.Music -> MusicHome(services, navigator, padding, onSettings = { settingsOpen = true })
                    navigator.tab == Tab.Watch -> WatchHome(services, navigator, padding, onSettings = { settingsOpen = true })
                    else -> ListenHome(services, navigator, padding, onSettings = { settingsOpen = true })
                }
            }
            AnimatedVisibility(navigator.nowPlayingOpen, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
                NowPlaying(services, navigator)
            }
            AnimatedVisibility(navigator.queueOpen, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
                QueueScreen(services, navigator)
            }
            if (navigator.video != null) VideoScreen(services, navigator)
        }
        if (settingsOpen) {
            SettingsSheet(
                themeMode, onThemeMode = { themeMode = it }, services, about,
                onDismiss = { settingsOpen = false },
                onDiagnostics = {
                    settingsOpen = false
                    navigator.open(Route.Diagnostics)
                },
            )
        }
    }
}
