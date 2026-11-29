package ca.taibo.mediaplayer.plugin

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Plugin contract version this app speaks. Manifests asking for another are refused. */
const val PLUGIN_API_VERSION = 1

@Serializable
enum class PluginKind {
    @SerialName("catalog") Catalog,
    @SerialName("stream") Stream,
    @SerialName("metadata") Metadata,
    @SerialName("transport") Transport,
    @SerialName("artwork") Artwork,
}

/** Capabilities beyond HTTP. Each one is shown to the user before install or update. */
@Serializable
enum class Permission(val description: String) {
    @SerialName("sockets") Sockets("Connect directly to any computer on the internet"),
    @SerialName("downloads") Downloads("Save files in its own download folder"),
}

@Serializable
enum class SettingType {
    @SerialName("text") Text,
    @SerialName("secret") Secret,
    @SerialName("number") Number,
    @SerialName("toggle") Toggle,
    @SerialName("choice") Choice,
}

@Serializable
data class SettingField(
    val key: String,
    val label: String,
    val type: SettingType = SettingType.Text,
    val required: Boolean = false,
    val options: List<String> = emptyList(),
    val default: String? = null,
    val help: String? = null,
)

@Serializable
data class PluginManifest(
    val id: String,
    val name: String,
    val version: String,
    val apiVersion: Int,
    val provides: Set<PluginKind>,
    val description: String = "",
    val entry: String = "plugin.js",
    /** Hosts reachable through `host.fetch`. Subdomains are included. */
    val hosts: List<String> = emptyList(),
    val permissions: Set<Permission> = emptySet(),
    /** Source kinds a transport plugin opens, such as `torrent`. */
    val transports: Set<String> = emptySet(),
    val settings: List<SettingField> = emptyList(),
)

private val idPattern = Regex("^[a-z0-9][a-z0-9.-]{1,63}$")
private val reservedKinds = setOf("url", "file")

fun PluginManifest.validate() {
    fun fail(reason: String): Nothing = throw PluginException("Plugin '$id': $reason")
    if (!idPattern.matches(id)) fail("invalid id")
    if (name.isBlank()) fail("no name")
    if (apiVersion != PLUGIN_API_VERSION) fail("needs API v$apiVersion, this app speaks v$PLUGIN_API_VERSION")
    if (provides.isEmpty()) fail("provides nothing")
    if (entry.isBlank()) fail("no entry script")
    if (PluginKind.Transport in provides && transports.isEmpty()) fail("is a transport but lists no source kinds")
    if (transports.any { it in reservedKinds }) fail("can't take over the built-in url or file sources")
    if (settings.map { it.key }.toSet().size != settings.size) fail("repeats a setting key")
}

/** A plugin with the sockets permission can already reach any host, so HTTP isn't limited either. */
fun PluginManifest.allowsHost(host: String): Boolean = Permission.Sockets in permissions ||
    hosts.any { host.equals(it, ignoreCase = true) || host.endsWith(".$it", ignoreCase = true) }

/** What an update would add. Anything here needs the user's approval. */
data class ManifestChanges(
    val newHosts: List<String>,
    val newPermissions: Set<Permission>,
    val newKinds: Set<PluginKind>,
    val newTransports: Set<String>,
) {
    val needsApproval get() = newHosts.isNotEmpty() || newPermissions.isNotEmpty() || newKinds.isNotEmpty() || newTransports.isNotEmpty()
}

fun PluginManifest.changesTo(next: PluginManifest) = ManifestChanges(
    newHosts = next.hosts.filterNot { allowsHost(it) },
    newPermissions = next.permissions - permissions,
    newKinds = next.provides - provides,
    newTransports = next.transports - transports,
)

class PluginException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** One JSON setup for everything that crosses the plugin boundary. */
val PluginJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}
