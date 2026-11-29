package ca.taibo.mediaplayer.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import ca.taibo.mediaplayer.app.AppController
import ca.taibo.mediaplayer.app.Page
import kotlinx.coroutines.flow.StateFlow

/** Platform hooks the shared UI can't provide itself. */
class PlatformUi(
    /** Opens the platform folder picker. Null where folders are typed in instead. */
    val pickFolder: ((onPicked: (String) -> Unit) -> Unit)?,
    val pluginLogs: StateFlow<Map<String, List<String>>>,
    val folderLabel: (String) -> String = { it },
    /** Lets the platform match system bar icons to the app theme. */
    val onDarkTheme: (Boolean) -> Unit = {},
    val version: String = "dev",
    val hourOfDay: () -> Int = { 12 },
    /** Picks a folder downloads can be written to as a plain path. Null where only the default folder works. */
    val pickDownloadFolder: ((onPicked: (String) -> Unit) -> Unit)? = null,
)

private enum class Tab(val label: String, val icon: ImageVector) {
    Home("Home", Icons.Rounded.Home),
    Search("Search", Icons.Rounded.Search),
    Library("Library", Icons.Rounded.LibraryMusic),
    Sources("Sources", Icons.Rounded.Extension),
}

@Composable
fun App(controller: AppController, platform: PlatformUi) {
    val settings by controller.settings.state.collectAsState()
    val dark = isDark(settings.theme)
    LaunchedEffect(dark) { platform.onDarkTheme(dark) }
    AppTheme(dark) {
        var tab by rememberSaveable { mutableStateOf(Tab.Home) }
        var nowPlaying by remember { mutableStateOf(false) }
        var settingsOpen by remember { mutableStateOf(false) }
        val snackbar = remember { SnackbarHostState() }
        val message by controller.messages.collectAsState()
        val playback by controller.playback.state.collectAsState()
        val pages by controller.pages.collectAsState()
        val review by controller.review.collectAsState()

        LaunchedEffect(Unit) {
            controller.rescan()
            controller.checkUpdatesQuietly()
        }
        LaunchedEffect(message) {
            message?.let {
                snackbar.showSnackbar(it)
                controller.consumeMessage()
            }
        }
        fun go(to: Tab) {
            tab = to
            controller.closePages()
            settingsOpen = false
        }

        Box(Modifier.fillMaxSize()) {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbar) },
                containerColor = AppTheme.colors.bg,
                contentColor = AppTheme.colors.text,
                bottomBar = {
                    Column {
                        if (playback.current != null) MiniPlayer(playback, controller) { nowPlaying = true }
                        BottomNav(Tab.entries.map { it.label to it.icon }, tab.ordinal) { go(Tab.entries[it]) }
                    }
                },
            ) { padding ->
                Box(Modifier.padding(padding)) {
                    val page = pages.lastOrNull()
                    when {
                        settingsOpen -> SettingsScreen(controller, platform) { settingsOpen = false }
                        page is Page.ArtistPg -> ArtistScreen(page, controller)
                        page is Page.AlbumPg -> AlbumScreen(page, controller)
                        page is Page.PlaylistPg -> PlaylistScreen(page, controller)
                        page is Page.SongsPg -> SongsScreen(page, controller)
                        page is Page.PluginPg -> PluginScreen(page.pluginId, controller, platform)
                        tab == Tab.Home -> HomeScreen(controller, platform, onSettings = { settingsOpen = true })
                        tab == Tab.Search -> SearchScreen(controller)
                        tab == Tab.Library -> LibraryScreen(controller, platform, onSearch = { go(Tab.Search) }, onSettings = { settingsOpen = true })
                        tab == Tab.Sources -> SourcesScreen(controller)
                    }
                }
            }
            if (nowPlaying && playback.current != null) NowPlayingScreen(playback, controller, platform) { nowPlaying = false }
            review?.let { ReviewDialog(it, controller) }
        }
    }
}
