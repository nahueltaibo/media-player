package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.PlaybackProfile
import ca.taibo.mediaplayer.playback.ListenSettings
import ca.taibo.mediaplayer.playback.UNSUPPORTED_FORMAT_MESSAGE
import ca.taibo.mediaplayer.playback.speedKey
import ca.taibo.mediaplayer.ui.design.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The speed a book's parts play at, saved under [key], the book. When it's playing, the change
 * applies at once and the chip shows the player's speed, so every chip on screen agrees. [compact]
 * shows only the speed, for the desktop player bar.
 */
@Composable
internal fun SpeedChip(services: AppServices, key: MediaId, compact: Boolean = false) {
    val settings = remember(services) { ListenSettings(services.library) }
    val state by services.player.state.collectAsState()
    var saved by remember(key) { mutableStateOf(1f) }
    var open by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(key) { saved = withContext(Dispatchers.IO) { settings.speed(key) } }
    val playingThis = state.current?.item?.let(::speedKey) == key
    val speed = if (playingThis) state.speed else saved
    Box {
        AssistChip(
            onClick = { open = true },
            label = { Text(if (compact) speedLabel(speed) else "${speedLabel(speed)} speed") },
            leadingIcon = { Icon(Icons.Filled.Speed, contentDescription = if (compact) "Playback speed" else null) },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            PlaybackProfile.Audiobook.speedChoices.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(speedLabel(choice), color = if (choice == speed) AppTheme.colors.accentInk else AppTheme.colors.text) },
                    onClick = {
                        open = false
                        saved = choice
                        scope.launch(Dispatchers.IO) { settings.setSpeed(key, choice) }
                        val current = services.player.state.value.current?.item
                        if (current != null && speedKey(current) == key) services.player.setSpeed(choice)
                    },
                )
            }
        }
    }
}

/** "1×", "0.75×", "1.5×". */
internal fun speedLabel(speed: Float): String {
    val text = if (speed % 1f == 0f) speed.toInt().toString() else speed.toString()
    return "$text×"
}

/** What the player says when a book didn't play. */
internal fun playbackError(error: String): String =
    if (error == UNSUPPORTED_FORMAT_MESSAGE) error else "Couldn't play this book ($error)"
