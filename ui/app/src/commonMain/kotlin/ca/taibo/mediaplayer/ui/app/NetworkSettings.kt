package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import ca.taibo.mediaplayer.engine.UploadPolicy
import ca.taibo.mediaplayer.streaming.PlaySource
import ca.taibo.mediaplayer.music.PreResolver
import ca.taibo.mediaplayer.streaming.RuleSettings
import ca.taibo.mediaplayer.streaming.StreamRules
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.appSwitchColors
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Wi-Fi only, who gets uploads, and speed limits. */
@Composable
internal fun NetworkSettings(rules: StreamRules) {
    val c = AppTheme.colors
    val settings by rules.settings.collectAsState()
    val scope = rememberCoroutineScope()
    fun change(new: RuleSettings) = scope.launch(Dispatchers.IO) { rules.update(new) }

    Text("Network", style = AppTheme.type.label, color = c.muted, modifier = Modifier.padding(top = Space.s))
    if (rules.detectsMobileData) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Download on Wi-Fi only", style = AppTheme.type.body, color = c.text)
                Text(
                    "On mobile data, streams wait and downloaded songs still play.",
                    style = AppTheme.type.caption,
                    color = c.muted,
                )
            }
            Switch(colors = appSwitchColors(), checked = settings.wifiOnly, onCheckedChange = { change(settings.copy(wifiOnly = it)) })
        }
    }
    Text("Upload to other listeners", style = AppTheme.type.body, color = c.text)
    Choice(
        UploadPolicy.entries, settings.upload,
        label = {
            when (it) {
                UploadPolicy.Off -> "Off"
                UploadPolicy.WhilePlaying -> "While playing"
                UploadPolicy.Always -> "Always"
            }
        },
    ) { change(settings.copy(upload = it)) }
    Text("Download speed", style = AppTheme.type.body, color = c.text)
    Choice(StreamRules.DOWNLOAD_LIMITS, settings.downloadLimitBps, ::speed) { change(settings.copy(downloadLimitBps = it)) }
    Text("Upload speed", style = AppTheme.type.body, color = c.text)
    Choice(StreamRules.UPLOAD_LIMITS, settings.uploadLimitBps, ::speed) { change(settings.copy(uploadLimitBps = it)) }
}

/** The switch for the background checks behind the For you row. */
@Composable
internal fun DiscoverySetting(discovery: PreResolver) {
    val c = AppTheme.colors
    val on by discovery.enabled.collectAsState()
    val scope = rememberCoroutineScope()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Find albums for you", style = AppTheme.type.body, color = c.text)
            Text(
                "On Wi-Fi, while nothing plays, the app checks which albums by your artists and similar ones can " +
                    "stream. Artist and album names go to torrent search services, and your top artists to " +
                    "MusicBrainz and ListenBrainz. Those two, like the music catalog, see your IP " +
                    "address even in a privacy mode; torrent search and swarms go through it, and " +
                    "swarms see your IP without one.",
                style = AppTheme.type.caption,
                color = c.muted,
            )
        }
        Switch(colors = appSwitchColors(), checked = on, onCheckedChange = { scope.launch(Dispatchers.IO) { discovery.setEnabled(it) } })
    }
}

@Composable
internal fun <T> Choice(options: List<T>, selected: T, label: (T) -> String, onPick: (T) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, option ->
            SegmentedButton(
                selected = option == selected,
                onClick = { onPick(option) },
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
            ) { Text(label(option), style = AppTheme.type.caption) }
        }
    }
}

private fun speed(bps: Long?): String = when {
    bps == null -> "No limit"
    bps >= 1024 * 1024 -> "${bps / (1024 * 1024)} MB/s"
    else -> "${bps / 1024} KB/s"
}

/** True while the current track streams and Wi-Fi only holds it back on mobile data. */
@Composable
internal fun waitingForWifi(services: AppServices): Boolean {
    val streaming = services.streaming ?: return false
    val waiting by remember { streaming.rules.waitingForWifi }.collectAsState(false)
    val state by services.player.state.collectAsState()
    val id = state.current?.item?.id
    var streams by remember(id) { mutableStateOf(false) }
    LaunchedEffect(id, waiting) {
        streams = id != null && withContext(Dispatchers.IO) { streaming.sources.playable(id) is PlaySource.Stream }
    }
    return waiting && streams
}

internal const val WAITING_FOR_WIFI = "Waiting for Wi-Fi"

/** True while streams wait because this device's storage is nearly full. */
@Composable
internal fun waitingForSpace(services: AppServices): Boolean {
    val streaming = services.streaming ?: return false
    return streaming.rules.waitingForSpace.collectAsState().value
}

internal const val WAITING_FOR_SPACE = "This device's storage is full, so streaming is paused. Free up space to keep playing."
