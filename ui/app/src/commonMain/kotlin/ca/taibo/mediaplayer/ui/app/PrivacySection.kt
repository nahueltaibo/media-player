package ca.taibo.mediaplayer.ui.app

import ca.taibo.mediaplayer.app.StreamingServices
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.engine.NetworkHealth
import ca.taibo.mediaplayer.engine.PrivacyMode
import ca.taibo.mediaplayer.engine.checkWireGuard
import ca.taibo.mediaplayer.streaming.PrivacyKind
import ca.taibo.mediaplayer.streaming.SavedPrivacy
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.focusRing
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.textEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Direct, SOCKS5 or WireGuard for torrent traffic, and how the mode is doing. */
@Composable
internal fun PrivacySection(services: AppServices, streaming: StreamingServices) {
    val c = AppTheme.colors
    val privacy = streaming.privacy
    var saved by remember { mutableStateOf<SavedPrivacy?>(null) }
    var health by remember { mutableStateOf<NetworkHealth?>(null) }
    var kind by remember { mutableStateOf(PrivacyKind.Direct) }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("1080") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var wireGuard by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        val s = withContext(Dispatchers.IO) { privacy.saved() }
        saved = s
        kind = s.kind
        host = s.host
        port = s.port?.toString() ?: "1080"
        username = s.username
    }
    LaunchedEffect(Unit) {
        while (true) {
            health = withContext(Dispatchers.IO) { runCatching { streaming.engine.networkHealth() }.getOrNull() }
            delay(2_000)
        }
    }

    Text("Privacy", style = AppTheme.type.label, color = c.muted, modifier = Modifier.padding(top = Space.s))
    health?.let { Text(describe(it), style = AppTheme.type.body, color = if (it.trafficAllowed) c.text else c.accentInk) }
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        PrivacyKind.entries.forEachIndexed { index, option ->
            SegmentedButton(
                selected = option == kind,
                onClick = {
                    kind = option
                    message = null
                },
                enabled = option == PrivacyKind.Direct || privacy.secretsAvailable,
                shape = SegmentedButtonDefaults.itemShape(index, PrivacyKind.entries.size),
            ) {
                Text(
                    when (option) {
                        PrivacyKind.Direct -> "Direct"
                        PrivacyKind.Socks5 -> "SOCKS5"
                        PrivacyKind.WireGuard -> "WireGuard"
                    },
                )
            }
        }
    }
    if (!privacy.secretsAvailable) {
        Text("This system has no key store the app can use, so VPN and proxy settings can't be saved.", style = AppTheme.type.caption, color = c.muted)
    }
    when (kind) {
        PrivacyKind.Direct -> Text("No VPN or proxy. A VPN app on the device still applies.", style = AppTheme.type.caption, color = c.muted)
        PrivacyKind.Socks5 -> {
            OutlinedTextField(host, { host = it }, label = { Text("Proxy host") }, singleLine = true, modifier = Modifier.fillMaxWidth().textEntry())
            OutlinedTextField(
                port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth().textEntry(),
            )
            OutlinedTextField(username, { username = it }, label = { Text("Username (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth().textEntry())
            OutlinedTextField(
                password, { password = it }, label = { Text("Password") }, singleLine = true,
                placeholder = { if (saved?.hasPassword == true) Text("Saved; type to replace") },
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().textEntry(),
            )
        }
        PrivacyKind.WireGuard -> {
            OutlinedButton(modifier = Modifier.focusRing(), onClick = {
                scope.launch { services.pickers.textFile()?.let { wireGuard = it } ?: run { message = "That file couldn't be read." } }
            }) {
                Icon(Icons.Filled.FileOpen, contentDescription = null)
                Text("Import configuration", modifier = Modifier.padding(start = Space.xs))
            }
            OutlinedTextField(
                wireGuard, { wireGuard = it }, label = { Text("Or paste it here") }, minLines = 3, maxLines = 6,
                placeholder = { if (saved?.hasWireGuard == true) Text("A configuration is saved") },
                modifier = Modifier.fillMaxWidth().textEntry(singleLine = false),
            )
        }
    }
    if (kind != PrivacyKind.Direct) {
        Text(
            "Kill switch: nothing connects until the ${if (kind == PrivacyKind.Socks5) "proxy" else "tunnel"} works, nor while it is down.",
            style = AppTheme.type.caption,
            color = c.muted,
        )
    }
    message?.let { Text(it, style = AppTheme.type.body, color = c.accentInk) }
    // Direct already in use needs no button; picking it over a VPN or proxy does.
    if (kind != PrivacyKind.Direct || saved?.kind != PrivacyKind.Direct) Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        Button(modifier = Modifier.focusRing(), enabled = !busy, onClick = {
            scope.launch {
                busy = true
                message = withContext(Dispatchers.IO) {
                    runCatching {
                        val mode = when (kind) {
                            PrivacyKind.Direct -> PrivacyMode.Direct
                            PrivacyKind.Socks5 -> PrivacyMode.Socks5(
                                host.trim(), port.toIntOrNull() ?: 0, username.trim().ifEmpty { null },
                                password.ifEmpty { if (username.isBlank()) "" else null },
                            )
                            PrivacyKind.WireGuard -> {
                                val config = wireGuard.ifBlank { null } ?: privacy.mode().let { it as? PrivacyMode.WireGuard }?.config
                                    ?: error("Import or paste a WireGuard configuration first.")
                                checkWireGuard(config)
                                PrivacyMode.WireGuard(config)
                            }
                        }
                        privacy.save(mode)
                        // The engine gets the saved mode, with a kept password filled in.
                        health = streaming.engine.setPrivacy(privacy.mode())
                        saved = privacy.saved()
                        password = ""
                        wireGuard = ""
                        null
                    }.getOrElse { it.message ?: "That didn't work." }
                }
                busy = false
            }
        }) {
            if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = c.onAccent)
            Text(if (kind == PrivacyKind.Direct) "Use direct" else "Save and connect", modifier = Modifier.padding(start = Space.xs))
        }
    }
    Text(
        "Torrent peers, trackers, the DHT and torrent search go through this mode. The music catalog and cover art connect directly.",
        style = AppTheme.type.caption,
        color = c.muted,
    )
}

private fun describe(h: NetworkHealth): String {
    val name = when (h.mode) {
        "socks5" -> "SOCKS5"
        "wireguard" -> "WireGuard"
        else -> "Direct"
    }
    val via = h.endpoint?.let { " through $it" }.orEmpty()
    val why = h.reason?.let { ": $it" }.orEmpty()
    return when (h.state) {
        "direct" -> "Direct: no VPN or proxy."
        "connecting" -> "$name: connecting$via…"
        "connected" -> "$name: connected$via."
        "reconnecting" -> "$name: reconnecting$why. Nothing connects meanwhile."
        "blocked" -> "$name: kill switch engaged$why. Nothing connects until it's back."
        "error" -> "Blocked$why"
        else -> "$name: stopped."
    }
}
