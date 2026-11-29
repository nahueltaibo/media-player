package ca.taibo.mediaplayer.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.app.AppController
import ca.taibo.mediaplayer.app.InstallReview
import ca.taibo.mediaplayer.app.bundledPlugins
import ca.taibo.mediaplayer.plugin.PluginKind
import ca.taibo.mediaplayer.plugin.SettingType
import ca.taibo.mediaplayer.storage.StorageMode

private val PluginKind.label get() = when (this) {
    PluginKind.Catalog -> "Search"
    PluginKind.Stream -> "Streams"
    PluginKind.Metadata -> "Tags"
    PluginKind.Transport -> "Plays sources"
    PluginKind.Artwork -> "Artwork"
}

@Composable
fun SourcesScreen(controller: AppController) {
    val entries by controller.registry.entries.collectAsState()
    var installing by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize()) {
            item { Header("Sources") }
            items(entries, key = { it.manifest.id }) { entry ->
                val m = entry.manifest
                ListItem(
                    modifier = Modifier.clickable { controller.openPlugin(m.id) },
                    headlineContent = { Text(m.name) },
                    supportingContent = {
                        Text(
                            listOf(if (entry.builtIn) "Built in" else "v${m.version}", m.provides.joinToString { it.label }).joinToString(" · "),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    trailingContent = { Switch(entry.enabled, { controller.setPluginEnabled(m.id, it) }) },
                    colors = listColors(),
                )
            }
            val available = bundledPlugins.filter { b -> entries.none { it.manifest.id == b.manifest.id } }
            if (available.isNotEmpty()) {
                item { SectionTitle("Available to install") }
                items(available, key = { "b" + it.manifest.id }) { b ->
                    ListItem(
                        modifier = Modifier.clickable { controller.installBundled(b.manifest.id) },
                        headlineContent = { Text(b.manifest.name) },
                        supportingContent = { Text(b.manifest.description, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        trailingContent = { TextButton(onClick = { controller.installBundled(b.manifest.id) }) { Text("Install") } },
                        colors = listColors(),
                    )
                }
            }
            item { androidx.compose.foundation.layout.Spacer(Modifier.padding(40.dp)) }
        }
        ExtendedFloatingActionButton(
            onClick = { installing = true },
            icon = { Icon(Icons.Filled.Add, null) },
            text = { Text("Install from URL") },
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
        )
    }
    if (installing) InstallDialog(controller) { installing = false }
}

@Composable
private fun InstallDialog(controller: AppController, onDismiss: () -> Unit) {
    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Install a source plugin") },
        text = {
            Column {
                Text("Paste the link to the plugin's manifest.json. You'll see what it can do before it's installed.")
                OutlinedTextField(url, { url = it }, placeholder = { Text("https://example.com/manifest.json") }, singleLine = true,
                    enabled = !busy, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
            }
        },
        confirmButton = {
            TextButton(enabled = url.isNotBlank() && !busy, onClick = {
                busy = true
                controller.startInstall(url) { ok -> busy = false; if (ok) onDismiss() }
            }) { Text(if (busy) "Checking…" else "Continue") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") } },
    )
}

/** Shows what a plugin, or an update, may do before the user accepts it. */
@Composable
fun ReviewDialog(review: InstallReview, controller: AppController) {
    val m = review.plugin.manifest
    val changes = review.update?.changes
    AlertDialog(
        onDismissRequest = controller::dismissReview,
        title = { Text(if (review.update == null) "Install ${m.name}?" else "Update ${m.name} to ${m.version}?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (m.description.isNotBlank()) Text(m.description, modifier = Modifier.padding(bottom = 12.dp))
                Text("Version ${m.version} from ${review.plugin.manifestUrl}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                ReviewSection("It adds", (changes?.newKinds ?: m.provides).map { it.label })
                ReviewSection("It can contact", changes?.newHosts ?: m.hosts)
                ReviewSection("It can", (changes?.newPermissions ?: m.permissions).map { it.description })
                ReviewSection("It plays", (changes?.newTransports ?: m.transports).map { "$it sources" })
                if (changes != null) Text("Only what's new in this update is listed.", style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 12.dp))
            }
        },
        confirmButton = { Button(onClick = controller::acceptReview) { Text(if (review.update == null) "Install" else "Update") } },
        dismissButton = { TextButton(onClick = controller::dismissReview) { Text("Cancel") } },
    )
}

@Composable
private fun ReviewSection(title: String, items: Collection<String>) {
    if (items.isEmpty()) return
    Text(title, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
    items.forEach { Text("• $it") }
}

@Composable
fun PluginScreen(pluginId: String, controller: AppController, platform: PlatformUi) {
    val entries by controller.registry.entries.collectAsState()
    val logs by platform.pluginLogs.collectAsState()
    val entry = entries.firstOrNull { it.manifest.id == pluginId } ?: return
    val m = entry.manifest
    val values = remember(pluginId) { mutableStateMapOf<String, String>().apply { putAll(controller.registry.settings(pluginId)) } }
    var confirmRemove by remember { mutableStateOf(false) }

    LazyColumn(Modifier.fillMaxSize()) {
        item { Header(m.name, onBack = controller::back) }
        item {
            Column(Modifier.padding(horizontal = 16.dp)) {
                if (m.description.isNotBlank()) Text(m.description)
                Text(
                    listOfNotNull("Version ${m.version}", entry.installedFrom).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                ReviewSection("Provides", m.provides.map { it.label })
                ReviewSection("Contacts", m.hosts)
                ReviewSection("Permissions", m.permissions.map { it.description })
            }
        }
        if (m.settings.isNotEmpty()) {
            item { SectionTitle("Settings") }
            items(m.settings, key = { it.key }) { field ->
                Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    when (field.type) {
                        SettingType.Toggle -> Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(field.label, modifier = Modifier.weight(1f))
                            Switch(values[field.key] == "true", { values[field.key] = it.toString() })
                        }
                        SettingType.Choice -> {
                            Text(field.label)
                            Row {
                                field.options.forEach { option ->
                                    FilterChip(values[field.key] == option, { values[field.key] = option }, label = { Text(option) },
                                        modifier = Modifier.padding(end = 8.dp))
                                }
                            }
                        }
                        else -> OutlinedTextField(
                            value = values[field.key].orEmpty(),
                            onValueChange = { values[field.key] = it },
                            label = { Text(field.label + if (field.required) " *" else "") },
                            singleLine = true,
                            visualTransformation = if (field.type == SettingType.Secret) PasswordVisualTransformation()
                            else androidx.compose.ui.text.input.VisualTransformation.None,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    field.help?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
            item {
                Button(onClick = { controller.savePluginSettings(pluginId, values.toMap()) }, modifier = Modifier.padding(16.dp)) {
                    Text("Save settings")
                }
            }
        }
        if (!entry.builtIn) {
            item {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    OutlinedButton(onClick = { controller.checkUpdate(pluginId) }) { Text("Check for update") }
                    TextButton(onClick = { confirmRemove = true }, modifier = Modifier.padding(start = 8.dp)) { Text("Uninstall") }
                }
            }
        }
        val lines = logs[pluginId].orEmpty()
        if (lines.isNotEmpty()) {
            item { SectionTitle("Log") }
            items(lines.asReversed().take(100)) { line ->
                Text(line, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 1.dp))
            }
        }
    }
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Uninstall ${m.name}?") },
            text = { Text("Its settings are removed too. Songs you downloaded through it stay.") },
            confirmButton = { TextButton(onClick = { confirmRemove = false; controller.uninstall(pluginId) }) { Text("Uninstall") } },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Cancel") } },
        )
    }
}

@Composable
fun SettingsScreen(controller: AppController, platform: PlatformUi, onBack: () -> Unit) {
    val settings by controller.settings.state.collectAsState()
    val capGb = (settings.storage as? StorageMode.FitCap)?.capBytes?.div(1_000_000_000)
    var capText by remember(capGb) { mutableStateOf((capGb ?: 20).toString()) }

    LazyColumn(Modifier.fillMaxSize()) {
        item { Header("Settings", onBack = onBack) }
        item { SectionTitle("Downloads") }
        item {
            Column(Modifier.padding(horizontal = 16.dp)) {
                Row {
                    FilterChip(capGb == null, { controller.setStorageMode(StorageMode.KeepAll) }, label = { Text("Keep everything") })
                    FilterChip(capGb != null, {
                        controller.setStorageMode(StorageMode.FitCap((capText.toLongOrNull() ?: 20) * 1_000_000_000))
                    }, label = { Text("Fit a size limit") }, modifier = Modifier.padding(start = 8.dp))
                }
                if (capGb != null) {
                    OutlinedTextField(
                        value = capText,
                        onValueChange = { text ->
                            capText = text.filter(Char::isDigit)
                            capText.toLongOrNull()?.takeIf { it > 0 }?.let { controller.setStorageMode(StorageMode.FitCap(it * 1_000_000_000)) }
                        },
                        label = { Text("Limit in GB") },
                        singleLine = true,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    Text("When full, the downloads you've played least are removed first. Music you added yourself is never removed.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp))
                }
                Text("Saved to ${platform.folderLabel(settings.downloadDir ?: controller.graph.platform.defaultDownloadDir)}",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            }
        }
        item { HorizontalDivider(Modifier.padding(vertical = 12.dp)) }
        item {
            ListItem(
                headlineContent = { Text("Torrents on mobile data") },
                supportingContent = { Text("Off: torrent plugins only connect on Wi-Fi. Seeding never runs on mobile data.") },
                trailingContent = { Switch(settings.allowMobileData, controller::setAllowMobileData) },
                colors = listColors(),
            )
        }
        item {
            ListItem(
                headlineContent = { Text("Sync with Google Drive") },
                supportingContent = {
                    Text(if (controller.graph.sync == null) "Not available on this device yet"
                    else "Installed plugins and settings follow you. Secrets stay on this device.")
                },
                trailingContent = {
                    Switch(settings.syncEnabled, controller::setSyncEnabled, enabled = controller.graph.sync != null)
                },
                colors = listColors(),
            )
        }
    }
}
