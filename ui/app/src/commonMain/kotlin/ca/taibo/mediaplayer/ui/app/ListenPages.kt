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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The speed a book's parts play at, saved under [key], the book. When it's playing, the change applies at once. */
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
            PlaybackProfile.Audiobook.speedChoices.forEach { choice ->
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

/** What the player says when a book didn't play. */
internal fun playbackError(error: String): String =
    if (error == UNSUPPORTED_FORMAT_MESSAGE) error else "Couldn't play this book ($error)"
