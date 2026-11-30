package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.cast.CastDevice
import ca.taibo.mediaplayer.cast.CastSession
import ca.taibo.mediaplayer.cast.Casting
import ca.taibo.mediaplayer.cast.DeviceKind
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space

/** Opens the device picker; shows when playback is on another device. */
@Composable
internal fun CastButton(casting: Casting) {
    val session by casting.session.collectAsState()
    var open by remember { mutableStateOf(false) }
    val connected = session is CastSession.Connected
    IconButton(onClick = { open = true }) {
        Icon(
            if (connected) Icons.Filled.CastConnected else Icons.Filled.Cast,
            contentDescription = "Play on another device",
            tint = if (connected) AppTheme.colors.accentInk else AppTheme.colors.text,
        )
    }
    if (open) CastSheet(casting, onDismiss = { open = false })
}

/** The device playing now, for a caption under the track; null while playing here. */
@Composable
internal fun castTarget(casting: Casting?): String? {
    val session = casting?.session?.collectAsState()?.value ?: return null
    return when (session) {
        is CastSession.Connected -> "Playing on ${session.device.name}"
        is CastSession.Connecting -> "Connecting to ${session.device.name}…"
        else -> null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CastSheet(casting: Casting, onDismiss: () -> Unit) {
    val c = AppTheme.colors
    val devices by casting.devices.collectAsState()
    val session by casting.session.collectAsState()
    val volume by casting.volume.collectAsState()
    // Searching floods the network with discovery packets, so only while the picker is open.
    DisposableEffect(casting) {
        casting.startSearch()
        onDispose { casting.stopSearch() }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = c.surface) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = Space.screen).padding(bottom = Space.xxl),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            Text("Play on", style = AppTheme.type.section, color = c.text)
            val here = session is CastSession.Local || session is CastSession.Lost
            DeviceRow(Icons.Filled.PhoneAndroid, "This device", null, selected = here, busy = false) {
                if (!here) casting.disconnect()
            }
            devices.forEach { device ->
                val selected = (session as? CastSession.Connected)?.device == device
                val busy = (session as? CastSession.Connecting)?.device == device
                DeviceRow(iconOf(device), device.name, describe(device), selected, busy) {
                    if (!selected && !busy) casting.connect(device)
                }
            }
            if (devices.isEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = c.muted)
                    Text("Looking for devices on your network…", style = AppTheme.type.caption, color = c.muted)
                }
            }
            (session as? CastSession.Lost)?.let {
                Text("Couldn't keep playing on ${it.device.name}: ${it.message}", style = AppTheme.type.caption, color = c.accentInk)
            }
            val v = volume
            if (session is CastSession.Connected && v != null) {
                // Sent once on release: every step of a drag would be a network call.
                var dragging by remember { mutableStateOf<Float?>(null) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = "Volume", tint = c.muted)
                    Slider(
                        value = dragging ?: v,
                        onValueChange = { dragging = it },
                        onValueChangeFinished = {
                            dragging?.let(casting::setVolume)
                            dragging = null
                        },
                        modifier = Modifier.weight(1f).padding(start = Space.s),
                        colors = SliderDefaults.colors(thumbColor = c.text, activeTrackColor = c.text, inactiveTrackColor = c.line),
                    )
                }
            }
            Text(
                "While casting, this app serves your music to the device you pick over your local network.",
                style = AppTheme.type.caption,
                color = c.muted,
            )
        }
    }
}

@Composable
private fun DeviceRow(icon: ImageVector, name: String, detail: String?, selected: Boolean, busy: Boolean, onClick: () -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = if (selected) c.accentInk else c.text)
        Column(Modifier.weight(1f).padding(horizontal = Space.m)) {
            Text(name, style = AppTheme.type.title, color = if (selected) c.accentInk else c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            detail?.let { Text(it, style = AppTheme.type.caption, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        when {
            busy -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = c.muted)
            selected -> Icon(Icons.Filled.Check, contentDescription = "Playing here", tint = c.accentInk)
        }
    }
}

private fun iconOf(device: CastDevice) = when (device.kind) {
    DeviceKind.GoogleCast -> Icons.Filled.Cast
    DeviceKind.Dlna -> Icons.Filled.Speaker
}

private fun describe(device: CastDevice): String {
    val kind = when (device.kind) {
        DeviceKind.GoogleCast -> "Google Cast"
        DeviceKind.Dlna -> "DLNA"
    }
    return listOfNotNull(kind, device.model).joinToString(" · ")
}
