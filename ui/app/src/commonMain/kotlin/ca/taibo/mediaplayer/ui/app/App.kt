package ca.taibo.mediaplayer.ui.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.MiniPlayer
import ca.taibo.mediaplayer.ui.design.MiniPlayerState
import ca.taibo.mediaplayer.ui.design.ProvideWindowClass
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.ThemeMode
import ca.taibo.mediaplayer.ui.design.WindowClass

/** The three sections. Listen holds audiobooks. */
enum class Tab(val label: String, val icon: ImageVector, val kinds: Set<MediaKind>) {
    Music("Music", Icons.Filled.LibraryMusic, setOf(MediaKind.Music)),
    Watch("Watch", Icons.Filled.Movie, setOf(MediaKind.Video)),
    Listen("Listen", Icons.Filled.Headphones, setOf(MediaKind.Audiobook)),
}

/**
 * The app shell. It follows the window: phones get bottom tabs and a mini player; tablets a
 * navigation rail; landscape tablets and desktop windows a sidebar and a player bar along the
 * bottom, as Spotify, Prime Video and Audible do on big screens.
 * [about] lines describe the build, such as the engine version, in Settings.
 */
@Composable
fun App(services: AppServices, about: List<String>) {
    var themeMode by rememberSaveable { mutableStateOf(ThemeMode.System) }
    var settingsOpen by remember { mutableStateOf(false) }
    val navigator = remember { Navigator() }
    // Deletes outlive the menu that asked: they run on the window's scope.
    val windowScope = rememberCoroutineScope()
    val deletions = remember { Deletions(services, windowScope) }
    val selection = remember { Selection() }
    val deleteSelection = remember {
        {
            val items = selection.items.toList()
            if (items.isNotEmpty()) deletions.delete(items.map { it.id }, whatOfMany(items)) { selection.clear() }
        }
    }
    // A selection belongs to the page it was made on.
    LaunchedEffect(navigator.route, navigator.tab) { selection.clear() }
    DisposableEffect(selection) {
        SelectionKeys.selection = selection
        SelectionKeys.delete = deleteSelection
        SelectionKeys.busy = { deletions.pending != null || navigator.video != null || navigator.nowPlayingOpen }
        onDispose {
            SelectionKeys.selection = null
            SelectionKeys.delete = null
        }
    }

    // Back clears a selection before it leaves the page.
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = navigator.canGoBack || selection.active,
        onBackCompleted = {
            val onPage = navigator.video == null && !navigator.nowPlayingOpen && !navigator.queueOpen
            if (selection.active && onPage) selection.clear() else navigator.back()
        },
    )

    AppTheme(themeMode) { CompositionLocalProvider(LocalDeletions provides deletions, LocalSelection provides selection) {
        val c = AppTheme.colors
        BoxWithConstraints(Modifier.fillMaxSize().background(c.bg)) {
            val window = WindowClass.of(maxWidth)
            ProvideWindowClass(window) {
                val onSettings = { settingsOpen = true }
                Box(Modifier.fillMaxSize()) {
                    when (window) {
                        WindowClass.Compact -> PhoneShell(services, navigator, onSettings)
                        WindowClass.Medium -> RailShell(services, navigator, onSettings)
                        WindowClass.Expanded -> DesktopShell(services, navigator, onSettings)
                    }
                    AnimatedVisibility(
                        selection.active && navigator.video == null,
                        modifier = Modifier.align(Alignment.TopCenter),
                        enter = slideInVertically { -it },
                        exit = slideOutVertically { -it },
                    ) {
                        SelectionBar(selection, services, navigator, deleteSelection)
                    }
                    AnimatedVisibility(navigator.nowPlayingOpen, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
                        NowPlaying(services, navigator)
                    }
                    if (window.wide) {
                        // On a big screen the queue is a panel at the side, over what was open.
                        AnimatedVisibility(navigator.queueOpen, enter = fadeIn(), exit = fadeOut()) {
                            Box(
                                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = { navigator.queueOpen = false },
                                ),
                            )
                        }
                        AnimatedVisibility(
                            navigator.queueOpen,
                            modifier = Modifier.align(Alignment.CenterEnd),
                            enter = slideInHorizontally { it },
                            exit = slideOutHorizontally { it },
                        ) {
                            Box(Modifier.width(QUEUE_PANEL_WIDTH).fillMaxHeight()) { QueueScreen(services, navigator) }
                        }
                    } else {
                        AnimatedVisibility(navigator.queueOpen, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
                            QueueScreen(services, navigator)
                        }
                    }
                    if (navigator.video != null) VideoScreen(services, navigator)
                    // Over the pages, never over a playing video.
                    // Centred on the pages, clear of the rail or sidebar.
                    if (navigator.video == null) services.updater?.let { updater ->
                        val beside = when (window) {
                            WindowClass.Compact -> 0.dp
                            WindowClass.Medium -> 80.dp
                            WindowClass.Expanded -> SIDEBAR_WIDTH + Space.s
                        }
                        Box(Modifier.fillMaxWidth().padding(start = beside), contentAlignment = Alignment.TopCenter) {
                            UpdateBanner(updater)
                        }
                    }
                    // Above the tabs and the mini player, where they are.
                    SnackbarHost(
                        deletions.notices,
                        Modifier.align(Alignment.BottomCenter).padding(bottom = if (window == WindowClass.Expanded) Space.xl else 140.dp),
                    )
                }
                DeleteDialog(deletions)
                AccessDialog(deletions)
                if (settingsOpen) {
                    SettingsSheet(
                        themeMode, onThemeMode = { themeMode = it }, services, about,
                        onDismiss = { settingsOpen = false },
                        onDiagnostics = {
                            settingsOpen = false
                            navigator.open(Route.Diagnostics)
                        },
                        onStorage = {
                            settingsOpen = false
                            navigator.open(Route.Storage)
                        },
                    )
                }
            }
        }
    } }
}

/** What the open tab shows: its top page, or the page on top of its stack. */
@Composable
private fun TabContent(services: AppServices, navigator: Navigator, padding: PaddingValues, onSettings: () -> Unit) {
    val route = navigator.route
    when {
        route != null -> MusicPage(route, services, navigator, padding)
        navigator.tab == Tab.Music -> MusicHome(services, navigator, padding, onSettings = onSettings)
        navigator.tab == Tab.Watch -> WatchHome(services, navigator, padding, onSettings = onSettings)
        else -> ListenHome(services, navigator, padding, onSettings = onSettings)
    }
}

/** Phones: the page over a mini player and the bottom tabs. */
@Composable
private fun PhoneShell(services: AppServices, navigator: Navigator, onSettings: () -> Unit) {
    val c = AppTheme.colors
    Scaffold(
        containerColor = c.bg,
        bottomBar = {
            // A video plays full screen, without the tabs or the mini player.
            if (navigator.video == null) Column {
                NowPlayingMini(services, navigator)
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
    ) { padding -> TabContent(services, navigator, padding, onSettings) }
}

/** Tablets in portrait and narrow desktop windows: a rail at the side, the mini player under the page. */
@Composable
private fun RailShell(services: AppServices, navigator: Navigator, onSettings: () -> Unit) {
    val c = AppTheme.colors
    Row(Modifier.fillMaxSize()) {
        if (navigator.video == null) {
            NavigationRail(containerColor = c.bg) {
                Box(Modifier.padding(top = Space.l))
                Tab.entries.forEach {
                    NavigationRailItem(
                        selected = it == navigator.tab,
                        onClick = { navigator.select(it) },
                        icon = { Icon(it.icon, contentDescription = null) },
                        label = { Text(it.label) },
                        colors = NavigationRailItemDefaults.colors(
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
        Scaffold(
            Modifier.weight(1f),
            containerColor = c.bg,
            bottomBar = {
                if (navigator.video == null) {
                    Box(Modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(bottom = Space.s)) {
                        NowPlayingMini(services, navigator)
                    }
                }
            },
        ) { padding -> TabContent(services, navigator, padding, onSettings) }
    }
}

/** Landscape tablets and desktop windows: the sidebar, the page, and the player bar along the bottom. */
@Composable
private fun DesktopShell(services: AppServices, navigator: Navigator, onSettings: () -> Unit) {
    val playing by services.player.state.collectAsState()
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.weight(1f)) {
            Sidebar(navigator, onSettings, Modifier.padding(start = Space.s, top = Space.s, bottom = Space.s))
            Box(Modifier.weight(1f).fillMaxHeight()) {
                TabContent(services, navigator, PaddingValues(bottom = Space.l), onSettings)
            }
        }
        if (navigator.video == null && playing.current != null) PlayerBar(services, navigator)
    }
}

/** The bar that shows what plays, on phones and tablets. Nothing while nothing plays. */
@Composable
private fun NowPlayingMini(services: AppServices, navigator: Navigator) {
    val playing by services.player.state.collectAsState()
    val current = playing.current ?: return
    val book = playingBook(services, playing)
    val waiting = waitingForWifi(services)
    // A book shows as the book, with the chapter under it, and its progress across the book.
    val part = current.item as? BookPart
    val chapter = book?.let { chapterAt(it, playing.bookPositionMs ?: 0) }?.takeIf { it >= 0 }
    val subtitle = current.track?.artistName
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

private val QUEUE_PANEL_WIDTH = 400.dp
