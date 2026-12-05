package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import ca.taibo.mediaplayer.playback.ListenSettings
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.appSwitchColors
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings › Listen: skip silence, shown where the player has it. */
@Composable
internal fun ListenSection(services: AppServices) {
    val c = AppTheme.colors
    val settings = remember(services) { ListenSettings(services.library) }
    val scope = rememberCoroutineScope()
    var skipSilence by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { skipSilence = withContext(Dispatchers.IO) { settings.skipSilence } }
    Text("Listen", style = AppTheme.type.label, color = c.muted, modifier = Modifier.padding(top = Space.s))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Skip silence", style = AppTheme.type.body, color = c.text)
            Text("Books skip quiet stretches. Music never does.", style = AppTheme.type.caption, color = c.muted)
        }
        Switch(colors = appSwitchColors(), checked = skipSilence, onCheckedChange = { on ->
            skipSilence = on
            scope.launch(Dispatchers.IO) { settings.skipSilence = on }
            services.player.setSkipSilence(on)
        })
    }
}
