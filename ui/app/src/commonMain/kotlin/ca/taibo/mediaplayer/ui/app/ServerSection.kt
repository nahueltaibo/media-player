package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import ca.taibo.mediaplayer.jellyfin.FoundServer
import ca.taibo.mediaplayer.jellyfin.MediaServer
import ca.taibo.mediaplayer.jellyfin.ServerAccount
import ca.taibo.mediaplayer.jellyfin.ServerNetwork
import ca.taibo.mediaplayer.jellyfin.ServerQuality
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.focusRing
import ca.taibo.mediaplayer.ui.design.textEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The user's Jellyfin server: signing in and out of it, and how much it may send. */
@Composable
internal fun ServerSection(server: MediaServer) {
    val c = AppTheme.colors
    val account by server.account.collectAsState()
    Text("Server", style = AppTheme.type.label, color = c.muted, modifier = Modifier.padding(top = Space.s))
    val signedIn = account
    if (signedIn != null && !signedIn.signInAgain) {
        Connected(server, signedIn)
    } else {
        SignIn(server, signedIn)
    }
}

@Composable
private fun Connected(server: MediaServer, account: ServerAccount) {
    val c = AppTheme.colors
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    Text("${account.name}, signed in as ${account.user}", style = AppTheme.type.body, color = c.text)
    Text(account.address, style = AppTheme.type.caption, color = c.muted)
    if (!account.answers && message == null) {
        Text("The server isn't answering, so its movies and shows play from torrents.", style = AppTheme.type.body, color = c.accentInk)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        OutlinedButton(
            modifier = Modifier.focusRing(), enabled = !busy,
            onClick = {
                scope.launch {
                    busy = true
                    message = "Asking the server…"
                    message = withContext(Dispatchers.IO) { server.refresh() } ?: "It works. Its list is up to date."
                    busy = false
                }
            },
        ) { Text("Test connection") }
        OutlinedButton(modifier = Modifier.focusRing(), enabled = !busy, onClick = { scope.launch(Dispatchers.IO) { server.signOut() } }) {
            Text("Sign out")
        }
    }
    message?.let { Text(it, style = AppTheme.type.body, color = c.accentInk) }
    Quality(server, ServerNetwork.Wifi, if (server.detectsMobileData) "Quality on Wi-Fi" else "Quality")
    if (server.detectsMobileData) Quality(server, ServerNetwork.Mobile, "Quality on mobile data")
    Text(
        "Original sends the file as it is when this device plays it. Lower ones use less data. A change counts from the next video.",
        style = AppTheme.type.caption, color = c.muted,
    )
}

@Composable
private fun Quality(server: MediaServer, network: ServerNetwork, title: String) {
    val scope = rememberCoroutineScope()
    var quality by remember { mutableStateOf(server.quality(network)) }
    Text(title, style = AppTheme.type.body, color = AppTheme.colors.text)
    Choice(ServerQuality.entries, quality, ServerQuality::label) {
        quality = it
        scope.launch(Dispatchers.IO) { server.setQuality(network, it) }
    }
}

@Composable
private fun SignIn(server: MediaServer, last: ServerAccount?) {
    val c = AppTheme.colors
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf(last?.address.orEmpty()) }
    var user by remember { mutableStateOf(last?.user.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var code by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    val busy = job != null

    fun run(call: suspend () -> String?) {
        message = null
        job = scope.launch {
            try {
                message = withContext(Dispatchers.IO) { call() }
            } finally {
                code = null
                job = null
            }
        }
    }

    if (!server.canSave) {
        Text("This system has no key store the app can use, so a server's sign-in can't be saved.", style = AppTheme.type.caption, color = c.muted)
        return
    }
    Text(
        if (last == null) {
            "Play the movies and shows on your Jellyfin server."
        } else {
            "${last.name} no longer accepts the saved sign-in. Sign in again to play from it."
        },
        style = AppTheme.type.body, color = if (last == null) c.text else c.accentInk,
    )
    OutlinedTextField(
        address, { address = it }, label = { Text("Server address") }, placeholder = { Text("http://192.168.1.10:8096") },
        singleLine = true, enabled = !busy, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth().textEntry(),
    )
    if (code == null) Search(server, enabled = !busy) { address = it }
    val shown = code
    if (shown != null) {
        Text("In Jellyfin, open your user menu, choose Quick Connect and type this code:", style = AppTheme.type.body, color = c.text)
        Text(shown, style = AppTheme.type.display, color = c.text)
        OutlinedButton(modifier = Modifier.focusRing(), onClick = { job?.cancel() }) { Text("Cancel") }
        return
    }
    OutlinedTextField(
        user, { user = it }, label = { Text("User name") }, singleLine = true, enabled = !busy,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), modifier = Modifier.fillMaxWidth().textEntry(),
    )
    OutlinedTextField(
        password, { password = it }, label = { Text("Password") }, singleLine = true, enabled = !busy,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().textEntry(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        Button(
            modifier = Modifier.focusRing(), enabled = !busy && address.isNotBlank() && user.isNotBlank(),
            onClick = { run { server.signIn(address, user, password) } },
        ) { Text(if (busy) "Connecting…" else "Sign in") }
        OutlinedButton(
            modifier = Modifier.focusRing(), enabled = !busy && address.isNotBlank(),
            onClick = { run { server.quickConnect(address) { code = it } } },
        ) { Text("Use Quick Connect") }
    }
    message?.let { Text(it, style = AppTheme.type.body, color = c.accentInk) }
}

/** Looks for servers on this network, so nobody has to know an address; [onPick] gets the one picked. */
@Composable
private fun Search(server: MediaServer, enabled: Boolean, onPick: (String) -> Unit) {
    val c = AppTheme.colors
    val scope = rememberCoroutineScope()
    var searching by remember { mutableStateOf(false) }
    // Null until the first search.
    var found by remember { mutableStateOf<List<FoundServer>?>(null) }
    OutlinedButton(
        modifier = Modifier.focusRing(), enabled = enabled && !searching,
        onClick = {
            searching = true
            found = emptyList()
            scope.launch {
                try {
                    server.search().collect { found = it }
                } finally {
                    searching = false
                }
            }
        },
    ) { Text(if (searching) "Looking on this network…" else "Find servers") }
    val servers = found ?: return
    servers.forEach { s ->
        Column(
            Modifier.fillMaxWidth().focusRing().clickable(enabled, role = Role.Button) { onPick(s.address) }.padding(vertical = Space.s),
        ) {
            Text(s.name, style = AppTheme.type.body, color = c.text)
            Text(s.address, style = AppTheme.type.caption, color = c.muted)
        }
    }
    if (servers.isEmpty() && !searching) {
        Text("No Jellyfin server answered on this network. Type its address instead.", style = AppTheme.type.body, color = c.accentInk)
    }
}
