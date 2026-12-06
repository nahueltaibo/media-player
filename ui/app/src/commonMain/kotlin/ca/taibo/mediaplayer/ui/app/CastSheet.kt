package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.cast.CastDevice
import ca.taibo.mediaplayer.cast.CastSession
import ca.taibo.mediaplayer.cast.Casting
import ca.taibo.mediaplayer.cast.DeviceKind
import ca.taibo.mediaplayer.cast.VideoCastState
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.delay

/**
 * Opens the device picker; shows when playback is on another device. With [onPick] it picks for
 * the open video, whose cast is apart from the music's; [tint] colours it over a picture.
 */
@Composable
internal fun CastButton(casting: Casting, onPick: ((CastDevice) -> Unit)? = null, tint: Color? = null) {
    var open by remember { mutableStateOf(false) }
    CastIcon(casting, forVideo = onPick != null, tint = tint) { open = true }
    if (open) CastSheet(casting, onPick, onDismiss = { open = false })
}

/** The cast button alone, for a screen that keeps the picker's open state itself. */
@Composable
internal fun CastIcon(casting: Casting, forVideo: Boolean, tint: Color? = null, onClick: () -> Unit) {
    val session by casting.session.collectAsState()
    val video by casting.videoCast.collectAsState()
    val connected = if (forVideo) video is VideoCastState.Casting else session is CastSession.Connected
    IconButton(onClick = onClick) {
        Icon(
            if (connected) Icons.Filled.CastConnected else Icons.Filled.Cast,
            contentDescription = "Play on another device",
            tint = if (connected) AppTheme.colors.accentInk else tint ?: AppTheme.colors.text,
        )
    }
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

/** The picker for music, or for the open video when [onPick] is given. One cast runs at a time. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CastSheet(casting: Casting, onPick: ((CastDevice) -> Unit)?, onDismiss: () -> Unit) {
    val c = AppTheme.colors
    val devices by casting.devices.collectAsState()
    val missing by casting.missing.collectAsState()
    val session by casting.session.collectAsState()
    val video by casting.videoCast.collectAsState()
    val volume by casting.volume.collectAsState()
    val forVideo = onPick != null
    // A video on a device keeps music from casting until it stops.
    val videoDevice = (video as? VideoCastState.Casting)?.device ?: (video as? VideoCastState.Connecting)?.device
    // Searching floods the network with discovery packets, so only while the picker is open.
    DisposableEffect(casting) {
        casting.startSearch()
        onDispose { casting.stopSearch() }
    }
    // Each Refresh restarts the wait before the hint about missing devices shows.
    var scans by remember { mutableStateOf(0) }
    var hint by remember { mutableStateOf(false) }
    LaunchedEffect(scans) {
        hint = false
        delay(HINT_DELAY_MS)
        hint = true
    }
    // Why a pick was refused, such as a book playing.
    val notices = remember { SnackbarHostState() }
    LaunchedEffect(casting) { casting.notices.collect { notices.showSnackbar(it) } }
    // Opens all the way and scrolls: on a phone in landscape a home with a few speakers and TVs
    // fills the sheet, and the TVs, which sort last, were cut off below the fold.
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, containerColor = c.surface) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = Space.screen).padding(bottom = Space.xxl),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Play on", style = AppTheme.type.section, color = c.text, modifier = Modifier.weight(1f))
                IconButton(onClick = {
                    casting.rescan()
                    scans++
                }) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Look for devices again", tint = c.text)
                }
            }
            SnackbarHost(notices)
            val here = if (forVideo) {
                video is VideoCastState.Local || video is VideoCastState.Lost
            } else {
                session is CastSession.Local || session is CastSession.Lost
            }
            DeviceRow(Icons.Filled.PhoneAndroid, "This device", null, selected = here, busy = false) {
                if (here) return@DeviceRow
                if (forVideo) casting.endVideo() else casting.disconnect()
            }
            val blocked = !forVideo && videoDevice != null
            // A device found before keeps its place, dimmed, while the search waits for it.
            val rows = (devices.map { it to true } + missing.map { it to false }).sortedBy { it.first.name.lowercase() }
            rows.forEach { (device, found) ->
                if (!found) {
                    DeviceRow(iconOf(device), device.name, "Looking for it…", selected = false, busy = true, enabled = false) {}
                    return@forEach
                }
                val selected = if (forVideo) {
                    (video as? VideoCastState.Casting)?.device == device
                } else {
                    (session as? CastSession.Connected)?.device == device
                }
                val busy = if (forVideo) {
                    (video as? VideoCastState.Connecting)?.device == device
                } else {
                    (session as? CastSession.Connecting)?.device == device
                }
                DeviceRow(iconOf(device), device.name, describe(device), selected, busy, enabled = !blocked) {
                    if (selected || busy) return@DeviceRow
                    if (onPick != null) onPick(device) else casting.connect(device)
                }
            }
            if (blocked) {
                Text(
                    "A video is playing on ${videoDevice.name}. Stop it from the video player to cast music.",
                    style = AppTheme.type.caption, color = c.accentInk,
                )
            }
            if (devices.isEmpty() && missing.isEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = c.muted)
                    Text("Looking for devices on your network…", style = AppTheme.type.caption, color = c.muted)
                }
            }
            if (forVideo) {
                (video as? VideoCastState.Lost)?.let {
                    Text("Couldn't keep playing on ${it.device.name}: ${it.message}", style = AppTheme.type.caption, color = c.accentInk)
                }
            } else {
                (session as? CastSession.Lost)?.let {
                    Text("Couldn't keep playing on ${it.device.name}: ${it.message}", style = AppTheme.type.caption, color = c.accentInk)
                }
            }
            if (hint) {
                Text(
                    "Don't see your device? Check that it's on and on the same network as this device, then tap Refresh. " +
                        "Some TVs stop answering on standby until they're turned on.",
                    style = AppTheme.type.caption,
                    color = c.muted,
                )
            }
            val v = volume
            // The volume follows the music's device only; a video's is the TV remote's.
            if (!forVideo && session is CastSession.Connected && v != null) {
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
                if (forVideo) {
                    "While casting, this phone serves the video to the device you pick over your local network, so keep it on the same Wi-Fi."
                } else {
                    "While casting, this app serves your music to the device you pick over your local network."
                },
                style = AppTheme.type.caption,
                color = c.muted,
            )
        }
    }
}

@Composable
private fun DeviceRow(
    icon: ImageVector,
    name: String,
    detail: String?,
    selected: Boolean,
    busy: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val ink = when {
            selected -> c.accentInk
            enabled -> c.text
            else -> c.muted
        }
        Icon(icon, contentDescription = null, tint = ink)
        Column(Modifier.weight(1f).padding(horizontal = Space.m)) {
            Text(name, style = AppTheme.type.title, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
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

// Long enough for most devices to answer a search.
private const val HINT_DELAY_MS = 8_000L
