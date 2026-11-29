package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.EmptyState
import ca.taibo.mediaplayer.ui.design.MiniPlayer
import ca.taibo.mediaplayer.ui.design.MiniPlayerState
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.ThemeMode

/** The three bottom tabs. Podcasts and audiobooks share Listen. */
enum class Tab(val label: String, val icon: ImageVector, val kinds: Set<MediaKind>) {
    Music("Music", Icons.Filled.LibraryMusic, setOf(MediaKind.Music)),
    Watch("Watch", Icons.Filled.Movie, setOf(MediaKind.Video)),
    Listen("Listen", Icons.Filled.Headphones, setOf(MediaKind.Podcast, MediaKind.Audiobook)),
}

/** The app shell. [about] lines describe the build, such as the engine version, in Settings. */
@Composable
fun App(about: List<String>) {
    var themeMode by rememberSaveable { mutableStateOf(ThemeMode.System) }
    var tab by rememberSaveable { mutableStateOf(Tab.Music) }
    var settingsOpen by remember { mutableStateOf(false) }
    // Nothing plays until M1 adds the playback service; the mini player appears once it does.
    val nowPlaying: MiniPlayerState? = null

    AppTheme(themeMode) {
        val c = AppTheme.colors
        Scaffold(
            containerColor = c.bg,
            bottomBar = {
                Column {
                    if (nowPlaying != null) MiniPlayer(nowPlaying, onOpen = {}, onPlayPause = {})
                    NavigationBar(containerColor = c.bg) {
                        Tab.entries.forEach {
                            NavigationBarItem(
                                selected = it == tab,
                                onClick = { tab = it },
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
            TabScreen(tab, padding, onSettings = { settingsOpen = true })
        }
        if (settingsOpen) {
            SettingsSheet(themeMode, onThemeMode = { themeMode = it }, about, onDismiss = { settingsOpen = false })
        }
    }
}

@Composable
private fun TabScreen(tab: Tab, padding: PaddingValues, onSettings: () -> Unit) {
    val c = AppTheme.colors
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
        item {
            Row(
                Modifier.fillMaxWidth().padding(start = Space.screen, end = Space.s, top = Space.l),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(tab.label, style = AppTheme.type.display, color = c.text, modifier = Modifier.weight(1f))
                IconButton(onClick = onSettings) {
                    Icon(Icons.Outlined.Settings, contentDescription = "Settings", tint = c.text)
                }
            }
        }
        item {
            val (title, body) = when (tab) {
                Tab.Music -> "Your music lives here" to
                    "Artists, albums and playlists from your folders and the catalog will fill this page."
                Tab.Watch -> "Movies and shows" to
                    "Posters, seasons and Continue watching will fill this page."
                Tab.Listen -> "Podcasts and audiobooks" to
                    "Subscriptions, new episodes and your books will fill this page."
            }
            EmptyState(tab.icon, title, body, Modifier.padding(top = Space.xxl))
        }
    }
}
