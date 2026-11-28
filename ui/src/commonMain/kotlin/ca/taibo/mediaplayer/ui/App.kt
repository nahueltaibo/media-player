package ca.taibo.mediaplayer.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
)

private enum class Tab(val label: String, val icon: ImageVector) {
    Home("Home", Icons.Filled.Home),
    Search("Search", Icons.Filled.Search),
    Library("Library", Icons.Filled.LibraryMusic),
    Sources("Sources", Icons.Filled.Extension),
}

internal val Green = Color(0xFF1ED760)

private val colors = darkColorScheme(
    primary = Green,
    onPrimary = Color(0xFF04210F),
    secondaryContainer = Color(0xFF2A2A2A),
    onSecondaryContainer = Color.White,
    background = Color(0xFF121212),
    surface = Color(0xFF121212),
    surfaceVariant = Color(0xFF282828),
    surfaceContainer = Color(0xFF181818),
    surfaceContainerHigh = Color(0xFF242424),
)

@Composable
fun App(controller: AppController, platform: PlatformUi) {
    MaterialTheme(colorScheme = colors) {
        var tab by rememberSaveable { mutableStateOf(Tab.Home) }
        var nowPlaying by remember { mutableStateOf(false) }
        var settingsOpen by remember { mutableStateOf(false) }
        val snackbar = remember { SnackbarHostState() }
        val message by controller.messages.collectAsState()
        val playback by controller.playback.state.collectAsState()
        val pages by controller.pages.collectAsState()
        val review by controller.review.collectAsState()

        LaunchedEffect(Unit) { controller.rescan() }
        LaunchedEffect(message) {
            message?.let {
                snackbar.showSnackbar(it)
                controller.consumeMessage()
            }
        }

        Box(Modifier.fillMaxSize()) {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbar) },
                containerColor = MaterialTheme.colorScheme.background,
                bottomBar = {
                    Column {
                        if (playback.current != null) MiniPlayer(playback, controller) { nowPlaying = true }
                        NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                            Tab.entries.forEach {
                                NavigationBarItem(
                                    selected = tab == it,
                                    onClick = {
                                        tab = it
                                        controller.closePages()
                                        settingsOpen = false
                                    },
                                    icon = { Icon(it.icon, contentDescription = null) },
                                    label = { Text(it.label) },
                                )
                            }
                        }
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
                        page is Page.PluginPg -> PluginScreen(page.pluginId, controller, platform)
                        tab == Tab.Home -> HomeScreen(controller, onSettings = { settingsOpen = true })
                        tab == Tab.Search -> SearchScreen(controller)
                        tab == Tab.Library -> LibraryScreen(controller, platform)
                        tab == Tab.Sources -> SourcesScreen(controller)
                    }
                }
            }
            if (nowPlaying && playback.current != null) NowPlayingScreen(playback, controller) { nowPlaying = false }
            review?.let { ReviewDialog(it, controller) }
        }
    }
}
