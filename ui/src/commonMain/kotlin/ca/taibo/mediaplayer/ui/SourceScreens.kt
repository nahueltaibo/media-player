package ca.taibo.mediaplayer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.app.AppController
import ca.taibo.mediaplayer.app.InstallReview
import ca.taibo.mediaplayer.app.ThemeMode
import ca.taibo.mediaplayer.app.bundledPlugins
import ca.taibo.mediaplayer.plugin.PluginKind
import ca.taibo.mediaplayer.plugin.PluginManifest
import ca.taibo.mediaplayer.plugin.SettingType
import ca.taibo.mediaplayer.runtime.PendingUpdate
import ca.taibo.mediaplayer.runtime.PluginEntry
import ca.taibo.mediaplayer.storage.StorageMode

private val PluginKind.label get() = when (this) {
    PluginKind.Catalog -> "Search"
    PluginKind.Stream -> "Streams"
    PluginKind.Metadata -> "Tags"
    PluginKind.Transport -> "Plays sources"
    PluginKind.Artwork -> "Artwork"
}

private val PluginKind.detail get() = when (this) {
    PluginKind.Catalog -> "search results"
    PluginKind.Stream -> "streams"
    PluginKind.Metadata -> "song details"
    PluginKind.Transport -> "playback of new kinds of sources"
    PluginKind.Artwork -> "artwork"
}

/** "Transport · sockets, downloads" or "Catalog, stream · archive.org". */
private fun PluginManifest.kindsLine(): String {
    val kinds = provides.sortedBy { it.ordinal }.joinToString(", ") { it.name.lowercase() }.replaceFirstChar { it.uppercase() }
    val reach = permissions.joinToString(", ") { it.name.lowercase() }.ifEmpty { hosts.joinToString(", ") }
    return listOf(kinds, reach).filter { it.isNotEmpty() }.joinToString(" · ")
}

@Composable
private fun PluginIcon(m: PluginManifest) {
    val c = AppTheme.colors
    val (bg, fg) = when {
        PluginKind.Transport in m.provides -> c.accent to c.onAccent
        m.id == ca.taibo.mediaplayer.library.LOCAL_PLUGIN_ID -> PhoneBadge to OnPhoneBadge
        else -> WebBadge to OnWebBadge
    }
    val initials = m.name.split(' ').filter { it.isNotEmpty() }.take(2).joinToString("") { it.take(1).uppercase() }
    Box(Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)).background(bg), contentAlignment = Alignment.Center) {
        Text(initials, style = AppTheme.type.heading, color = fg)
    }
}

@Composable
fun SourcesScreen(controller: AppController) {
    val entries by controller.registry.entries.collectAsState()
    val updates by controller.updates.collectAsState()
    val open by controller.openTransports.collectAsState()
    val settings by controller.settings.state.collectAsState()
    val localSongs by controller.library.songs.collectAsState(emptyList())
    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val c = AppTheme.colors

    fun status(entry: PluginEntry): String {
        val m = entry.manifest
        return when {
            !entry.enabled -> "Turned off"
            updates.any { it.current.manifest.id == m.id } -> "Update waiting for approval"
            entry.builtIn -> "${localSongs.size} songs on this phone"
            PluginKind.Transport in m.provides -> {
                val n = open[m.id] ?: 0
                val streams = if (n == 0) "Idle" else "$n ${if (n == 1) "stream" else "streams"}"
                if (settings.allowMobileData) "$streams · mobile data on" else "$streams · Wi-Fi only · mobile data off"
            }
            else -> "Ready"
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Sources", style = AppTheme.type.display)
                Text("Plugins that find and play music. Each one only does what you allowed.", style = AppTheme.type.small, color = c.muted)
            }
        }
        item {
            Row(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp)).background(c.surface)
                        .border(1.dp, c.line, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (url.isEmpty()) Text("Paste a plugin URL", style = AppTheme.type.small.copy(fontSize = AppTheme.type.label.fontSize), color = c.hint)
                    BasicTextField(
                        url,
                        { url = it },
                        enabled = !busy,
                        singleLine = true,
                        textStyle = AppTheme.type.small.copy(fontSize = AppTheme.type.label.fontSize, color = c.text),
                        cursorBrush = SolidColor(c.text),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                PillButton(
                    if (busy) "Checking…" else "Add",
                    {
                        busy = true
                        controller.startInstall(url) { ok ->
                            busy = false
                            if (ok) url = ""
                        }
                    },
                    look = ButtonLook.Accent,
                    enabled = url.isNotBlank() && !busy,
                    height = 44.dp,
                    shape = RoundedCornerShape(10.dp),
                )
            }
        }
        items(updates, key = { "u" + it.current.manifest.id }) { update ->
            Box(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp)) { ApprovalCard(update, controller) }
        }
        item { Text("Installed", style = AppTheme.type.heading, modifier = Modifier.padding(start = 20.dp, top = 20.dp, bottom = 10.dp)) }
        items(entries, key = { it.manifest.id }) { entry ->
            val m = entry.manifest
            PluginRow(m, version = if (entry.builtIn) "built in" else m.version, status = status(entry), onClick = { controller.openPlugin(m.id) })
        }
        val available = bundledPlugins.filter { b -> entries.none { it.manifest.id == b.manifest.id } }
        if (available.isNotEmpty()) {
            item { Text("Available to install", style = AppTheme.type.heading, modifier = Modifier.padding(start = 20.dp, top = 20.dp, bottom = 10.dp)) }
            items(available, key = { "b" + it.manifest.id }) { b ->
                PluginRow(b.manifest, b.manifest.version, b.manifest.description, onClick = { controller.installBundled(b.manifest.id) }) {
                    PillButton("Install", { controller.installBundled(b.manifest.id) })
                }
            }
        }
    }
}

@Composable
private fun PluginRow(m: PluginManifest, version: String, status: String, onClick: () -> Unit, trailing: @Composable () -> Unit = {}) {
    val c = AppTheme.colors
    Row(
        Modifier.padding(horizontal = 20.dp, vertical = 5.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.surface)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PluginIcon(m)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                buildAnnotatedString {
                    append(m.name)
                    append("  ")
                    withStyle(SpanStyle(fontWeight = FontWeight.Normal, color = c.muted, fontSize = AppTheme.type.caption.fontSize)) { append(version) }
                },
                style = AppTheme.type.body.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(m.kindsLine(), style = AppTheme.type.caption, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(status, style = AppTheme.type.caption, color = c.soft, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

/** An update that adds sites, permissions or kinds, held at the current version until approved. */
@Composable
private fun ApprovalCard(update: PendingUpdate, controller: AppController) {
    val c = AppTheme.colors
    val ch = update.changes
    val wants = buildList {
        if (ch.newKinds.isNotEmpty()) add("provide " + ch.newKinds.joinToString(" and ") { it.detail })
        if (ch.newHosts.isNotEmpty()) add("contact " + ch.newHosts.joinToString(", "))
        if (ch.newPermissions.isNotEmpty()) add(ch.newPermissions.joinToString(" and ") { it.description.replaceFirstChar(Char::lowercase) })
        if (ch.newTransports.isNotEmpty()) add("play " + ch.newTransports.joinToString(", ") + " sources")
    }
    val current = update.current.manifest.version
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.warnBg).border(1.dp, c.warnLine, RoundedCornerShape(12.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("${update.next.manifest.name} ${update.next.manifest.version} needs your OK", style = AppTheme.type.label)
        Text(
            buildAnnotatedString {
                append("This update also wants to ")
                withStyle(SpanStyle(color = c.text, fontWeight = FontWeight.SemiBold)) { append(wants.joinToString("; ")) }
                append(". Until you approve, the plugin stays on $current.")
            },
            style = AppTheme.type.small,
            color = c.warnText,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton("Approve", { controller.approveUpdate(update.current.manifest.id) }, look = ButtonLook.Inverse)
            PillButton("Keep $current", { controller.keepCurrentVersion(update.current.manifest.id) }, outline = c.warnLine)
        }
    }
}

/** Shows what a plugin may do before the user installs it. */
@Composable
fun ReviewDialog(review: InstallReview, controller: AppController) {
    val m = review.plugin.manifest
    AlertDialog(
        onDismissRequest = controller::dismissReview,
        title = { Text("Install ${m.name}?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (m.description.isNotBlank()) Text(m.description, modifier = Modifier.padding(bottom = 12.dp))
                Text("Version ${m.version} from ${review.plugin.manifestUrl}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                ReviewSection("It adds", m.provides.map { it.label })
                ReviewSection("It can contact", m.hosts)
                ReviewSection("It can", m.permissions.map { it.description })
                ReviewSection("It plays", m.transports.map { "$it sources" })
            }
        },
        confirmButton = { Button(onClick = controller::acceptReview) { Text("Install") } },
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
            Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (m.description.isNotBlank()) Text(m.description, style = AppTheme.type.small)
                Text(
                    listOfNotNull("Version ${m.version}", entry.installedFrom).joinToString(" · "),
                    style = AppTheme.type.caption,
                    color = AppTheme.colors.muted,
                )
                ReviewSection("Provides", m.provides.map { it.label })
                ReviewSection("Contacts", m.hosts)
                ReviewSection("Permissions", m.permissions.map { it.description })
            }
        }
        item {
            Box(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp)) {
                Panel(padding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
                    SettingRow("Turned on", "Off: it isn't asked for songs or sources.") {
                        Toggle(entry.enabled, { controller.setPluginEnabled(m.id, it) }, "Turned on")
                    }
                }
            }
        }
        if (m.settings.isNotEmpty()) {
            item { SectionTitle("Settings") }
            items(m.settings, key = { it.key }) { field ->
                Column(Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
                    when (field.type) {
                        SettingType.Toggle -> Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(field.label, modifier = Modifier.weight(1f))
                            Toggle(values[field.key] == "true", { values[field.key] = it.toString() }, field.label)
                        }
                        SettingType.Choice -> {
                            Text(field.label)
                            ChipRow(Modifier.padding(top = 8.dp)) {
                                field.options.forEach { option -> Chip(option, values[field.key] == option, { values[field.key] = option }, small = true) }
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
                    field.help?.let { Text(it, style = AppTheme.type.caption, color = AppTheme.colors.muted) }
                }
            }
            item {
                Box(Modifier.padding(20.dp)) {
                    PillButton("Save settings", { controller.savePluginSettings(pluginId, values.toMap()) }, look = ButtonLook.Accent)
                }
            }
        }
        if (!entry.builtIn) {
            item {
                Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton("Check for update", { controller.checkUpdate(pluginId) })
                    PillButton("Uninstall", { confirmRemove = true }, look = ButtonLook.Ghost)
                }
            }
        }
        val lines = logs[pluginId].orEmpty()
        if (lines.isNotEmpty()) {
            item { SectionTitle("Log") }
            items(lines.asReversed().take(100)) { line ->
                Text(line, fontFamily = FontFamily.Monospace, style = AppTheme.type.caption,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 1.dp))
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
private fun SettingsSection(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Overline(title)
        content()
    }
}

@Composable
private fun SettingRow(title: String, subtitle: String?, first: Boolean = true, trailing: @Composable () -> Unit) {
    Column {
        if (!first) Divider()
        Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = AppTheme.type.small.copy(fontSize = AppTheme.type.label.fontSize, fontWeight = FontWeight.Medium))
                subtitle?.let { Text(it, style = AppTheme.type.caption, color = AppTheme.colors.muted) }
            }
            trailing()
        }
    }
}

@Composable
fun SettingsScreen(controller: AppController, platform: PlatformUi, onBack: () -> Unit) {
    val settings by controller.settings.state.collectAsState()
    val folders by controller.library.folders.collectAsState(emptyList())
    val songs by controller.library.songs.collectAsState(emptyList())
    val scanning by controller.scanning.collectAsState()
    val c = AppTheme.colors
    val capGb = (settings.storage as? StorageMode.FitCap)?.capBytes?.div(1_000_000_000)
    var capText by remember(capGb) { mutableStateOf((capGb ?: 20).toString()) }
    var typingFolder by remember { mutableStateOf(false) }
    val labelStyle = AppTheme.type.small.copy(fontSize = AppTheme.type.label.fontSize, fontWeight = FontWeight.Medium)

    Column(Modifier.fillMaxSize()) {
        Header("Settings", onBack = onBack)
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            SettingsSection("Appearance") {
                Segmented(listOf(ThemeMode.System to "System", ThemeMode.Light to "Light", ThemeMode.Dark to "Dark"), settings.theme, controller::setTheme)
                Text("System follows your phone's dark mode.", style = AppTheme.type.caption, color = c.muted)
            }

            SettingsSection("Storage") {
                Panel {
                    ChipRow {
                        Chip("Keep everything", capGb == null, { controller.setStorageMode(StorageMode.KeepAll) }, small = true)
                        Chip("Fit a size limit", capGb != null, {
                            controller.setStorageMode(StorageMode.FitCap((capText.toLongOrNull() ?: 20) * 1_000_000_000))
                        }, small = true)
                    }
                    if (capGb != null) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("Limit in GB", style = labelStyle, modifier = Modifier.weight(1f))
                            BasicTextField(
                                capText,
                                { text ->
                                    capText = text.filter(Char::isDigit).take(5)
                                    capText.toLongOrNull()?.takeIf { it > 0 }?.let { controller.setStorageMode(StorageMode.FitCap(it * 1_000_000_000)) }
                                },
                                singleLine = true,
                                textStyle = AppTheme.type.body.copy(color = c.text, textAlign = TextAlign.End),
                                cursorBrush = SolidColor(c.text),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.width(72.dp).height(40.dp).clip(RoundedCornerShape(8.dp)).background(c.bg)
                                    .border(1.dp, c.line, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 10.dp),
                            )
                        }
                    }
                    Text(
                        "When full, the downloads you've played least are removed first. Music you added yourself is never removed.",
                        style = AppTheme.type.caption,
                        color = c.muted,
                    )
                    Divider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("Download folder", style = labelStyle)
                            Text(platform.folderLabel(settings.downloadDir ?: controller.graph.platform.defaultDownloadDir), style = AppTheme.type.caption, color = c.muted)
                        }
                        val pick = platform.pickDownloadFolder
                        if (pick != null) PillButton("Change", { pick { controller.setDownloadDir(it) } })
                    }
                }
            }

            SettingsSection("Music folders") {
                Panel(padding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
                    Column {
                        folders.forEach { f ->
                            val label = platform.folderLabel(f)
                            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(label.substringAfterLast('/'), style = labelStyle)
                                    Text("${songCount(songs.count { it.id.startsWith(f) })} · $label", style = AppTheme.type.caption, color = c.muted,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                RoundIconButton(Icons.Rounded.Close, "Remove the ${label.substringAfterLast('/')} folder", { controller.removeFolder(f) },
                                    tint = c.muted, iconSize = 20.dp)
                            }
                            Divider()
                        }
                        Row(Modifier.heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PillButton("Add a folder", {
                                val pick = platform.pickFolder
                                if (pick != null) pick { controller.addFolder(it) } else typingFolder = true
                            })
                            Box(Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).clickable(enabled = !scanning, role = Role.Button, onClick = controller::rescan)
                                .padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                                Text(if (scanning) "Scanning…" else "Rescan now", style = AppTheme.type.small.copy(fontWeight = FontWeight.Medium, textDecoration = TextDecoration.Underline))
                            }
                        }
                    }
                }
            }

            SettingsSection("Network and sync") {
                Panel(padding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
                    Column {
                        SettingRow("Torrents on mobile data", "Off: torrents only connect on Wi-Fi. Seeding never runs on mobile data.") {
                            Toggle(settings.allowMobileData, controller::setAllowMobileData, "Torrents on mobile data")
                        }
                        val canSync = controller.graph.sync != null
                        SettingRow(
                            "Sync with Google Drive",
                            if (canSync) "Plugins and settings. Secrets stay on this phone." else "Not available on this device yet",
                            first = false,
                        ) { Toggle(settings.syncEnabled, controller::setSyncEnabled, "Sync with Google Drive", enabled = canSync) }
                    }
                }
            }

            SettingsSection("About") {
                Panel(padding = PaddingValues(horizontal = 14.dp, vertical = 14.dp)) {
                    Row(Modifier.fillMaxWidth()) {
                        Text("Version", style = labelStyle, modifier = Modifier.weight(1f))
                        Text(platform.version, style = AppTheme.type.small, color = c.muted)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
    if (typingFolder) TextPrompt("Add a music folder", "Folder path", "Add", { controller.addFolder(it) }) { typingFolder = false }
}
