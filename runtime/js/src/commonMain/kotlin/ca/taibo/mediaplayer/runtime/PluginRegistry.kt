package ca.taibo.mediaplayer.runtime

import ca.taibo.mediaplayer.plugin.ArtworkProvider
import ca.taibo.mediaplayer.plugin.CatalogProvider
import ca.taibo.mediaplayer.plugin.HostServices
import ca.taibo.mediaplayer.plugin.HttpGateway
import ca.taibo.mediaplayer.plugin.HttpRequest
import ca.taibo.mediaplayer.plugin.ManifestChanges
import ca.taibo.mediaplayer.plugin.MetadataProvider
import ca.taibo.mediaplayer.plugin.Plugin
import ca.taibo.mediaplayer.plugin.PluginException
import ca.taibo.mediaplayer.plugin.PluginJson
import ca.taibo.mediaplayer.plugin.PluginKind
import ca.taibo.mediaplayer.plugin.PluginManifest
import ca.taibo.mediaplayer.plugin.SettingType
import ca.taibo.mediaplayer.plugin.StreamProvider
import ca.taibo.mediaplayer.plugin.TransportProvider
import ca.taibo.mediaplayer.plugin.changesTo
import ca.taibo.mediaplayer.plugin.validate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlinx.serialization.Serializable

@Serializable
data class InstalledPlugin(val manifestUrl: String, val manifest: PluginManifest, val source: String)

@Serializable
data class PluginState(
    val installed: List<InstalledPlugin> = emptyList(),
    val disabled: Set<String> = emptySet(),
    val settings: Map<String, Map<String, String>> = emptyMap(),
)

/** The parts of [PluginState] that sync between devices: no secrets. */
fun PluginState.withoutSecrets(): PluginState = copy(
    settings = settings.mapValues { (id, values) ->
        val secrets = installed.firstOrNull { it.manifest.id == id }?.manifest?.settings
            ?.filter { it.type == SettingType.Secret }?.map { it.key }?.toSet().orEmpty()
        values - secrets
    },
)

interface PluginStateStore {
    fun load(): PluginState
    fun save(state: PluginState)
}

class InMemoryPluginStateStore(private var state: PluginState = PluginState()) : PluginStateStore {
    override fun load() = state
    override fun save(state: PluginState) {
        this.state = state
    }
}

class FilePluginStateStore(private val path: String) : PluginStateStore {
    override fun load(): PluginState {
        val file = Path(path)
        if (!SystemFileSystem.exists(file)) return PluginState()
        return PluginJson.decodeFromString(PluginState.serializer(), SystemFileSystem.source(file).buffered().use { it.readString() })
    }

    override fun save(state: PluginState) {
        val file = Path(path)
        file.parent?.let { SystemFileSystem.createDirectories(it) }
        val tmp = Path("$path.tmp")
        SystemFileSystem.sink(tmp).buffered().use { it.writeString(PluginJson.encodeToString(PluginState.serializer(), state)) }
        SystemFileSystem.atomicMove(tmp, file)
    }
}

/** Fetches a plugin package: the manifest, then the entry script next to it. */
class PluginDownloader(private val http: HttpGateway) {
    suspend fun download(manifestUrl: String): InstalledPlugin {
        val url = manifestUrl.trim()
        if (hostOf(url) == null) throw PluginException("Plugin URLs must start with https:// or http://")
        val manifest = try {
            PluginJson.decodeFromString(PluginManifest.serializer(), fetch(url))
        } catch (e: PluginException) {
            throw e
        } catch (e: Exception) {
            throw PluginException("That URL isn't a plugin manifest: ${e.message}", e)
        }
        manifest.validate()
        return InstalledPlugin(url, manifest, fetch(resolveRelative(url, manifest.entry)))
    }

    private suspend fun fetch(url: String): String {
        val response = try {
            http.send(HttpRequest(url))
        } catch (e: Exception) {
            throw PluginException("Couldn't reach $url: ${e.message}", e)
        }
        if (response.status !in 200..299) throw PluginException("HTTP ${response.status} from $url")
        return response.body
    }
}

fun resolveRelative(base: String, target: String): String = when {
    target.contains("://") -> target
    target.startsWith("/") -> base.substringBefore("://") + "://" + base.substringAfter("://").substringBefore("/") + target
    else -> base.substringBefore("?").substringBeforeLast("/") + "/" + target.removePrefix("./")
}

data class PluginEntry(
    val plugin: Plugin,
    val enabled: Boolean,
    val builtIn: Boolean,
    val installedFrom: String? = null,
) {
    val manifest get() = plugin.manifest
}

/** An update that is downloaded but not applied. [changes] lists what needs approval. */
data class PendingUpdate(val current: InstalledPlugin, val next: InstalledPlugin, val changes: ManifestChanges)

class PluginRegistry(
    private val builtIns: List<Plugin>,
    private val store: PluginStateStore,
    private val services: HostServices,
    private val downloader: PluginDownloader,
    private val load: (InstalledPlugin, HostServices) -> Plugin = { p, s -> JsPlugin(p.manifest, p.source, s) },
) {
    private val mutex = Mutex()
    private var state = store.load()
    private val loaded = mutableMapOf<String, Plugin>()
    private val _entries = MutableStateFlow(buildEntries())
    val entries: StateFlow<List<PluginEntry>> = _entries.asStateFlow()

    val catalogs get() = enabled<CatalogProvider>(PluginKind.Catalog)
    val streams get() = enabled<StreamProvider>(PluginKind.Stream)
    val metadata get() = enabled<MetadataProvider>(PluginKind.Metadata)
    val artwork get() = enabled<ArtworkProvider>(PluginKind.Artwork)

    fun catalog(id: String) = catalogs.firstOrNull { it.manifest.id == id }

    fun transportFor(kind: String): TransportProvider? =
        enabled<TransportProvider>(PluginKind.Transport).firstOrNull { kind in it.manifest.transports }

    fun settings(id: String): Map<String, String> {
        val defaults = _entries.value.firstOrNull { it.manifest.id == id }?.manifest?.settings
            ?.mapNotNull { f -> f.default?.let { f.key to it } }?.toMap().orEmpty()
        return defaults + state.settings[id].orEmpty()
    }

    suspend fun setSettings(id: String, values: Map<String, String>) = update {
        it.copy(settings = it.settings + (id to values))
    }.also { reload(id) }

    /** Installs a downloaded package. Replaces any older version with the same id. */
    suspend fun install(plugin: InstalledPlugin) {
        val id = plugin.manifest.id
        if (builtIns.any { it.manifest.id == id }) throw PluginException("'$id' is a built-in plugin")
        update { s -> s.copy(installed = s.installed.filterNot { it.manifest.id == id } + plugin) }
        reload(id)
    }

    suspend fun uninstall(id: String) {
        update { s -> s.copy(installed = s.installed.filterNot { it.manifest.id == id }, disabled = s.disabled - id, settings = s.settings - id) }
        reload(id)
    }

    suspend fun setEnabled(id: String, enabled: Boolean) {
        update { s -> s.copy(disabled = if (enabled) s.disabled - id else s.disabled + id) }
    }

    /** Downloads the latest version. Null when the version didn't change. */
    suspend fun checkUpdate(id: String): PendingUpdate? {
        val current = state.installed.firstOrNull { it.manifest.id == id } ?: return null
        if (hostOf(current.manifestUrl) == null) return null
        val next = downloader.download(current.manifestUrl)
        if (next.manifest.id != id) throw PluginException("The plugin at that URL is now '${next.manifest.id}', not '$id'")
        if (next.manifest.version == current.manifest.version && next.source == current.source) return null
        return PendingUpdate(current, next, current.manifest.changesTo(next.manifest))
    }

    fun currentState(): PluginState = state

    /** Replaces installed plugins and settings with synced ones, keeping local secrets. */
    suspend fun applySynced(synced: PluginState) {
        update { local ->
            synced.copy(settings = synced.settings.mapValues { (id, values) -> local.settings[id].orEmpty() + values })
        }
        loaded.keys.toList().forEach { reload(it) }
    }

    private suspend fun update(change: (PluginState) -> PluginState) = mutex.withLock {
        state = change(state)
        store.save(state)
        _entries.value = buildEntries()
    }

    private suspend fun reload(id: String) {
        mutex.withLock { loaded.remove(id) }?.close()
        _entries.value = buildEntries()
    }

    private inline fun <reified T : Plugin> enabled(kind: PluginKind): List<T> =
        _entries.value.filter { it.enabled && kind in it.manifest.provides }.mapNotNull { it.plugin as? T }

    private fun buildEntries(): List<PluginEntry> =
        builtIns.map { PluginEntry(it, it.manifest.id !in state.disabled, builtIn = true) } +
            state.installed.map { pkg ->
                val plugin = loaded.getOrPut(pkg.manifest.id) { load(pkg, scopedServices()) }
                PluginEntry(plugin, pkg.manifest.id !in state.disabled, builtIn = false, installedFrom = pkg.manifestUrl)
            }

    private fun scopedServices(): HostServices = object : HostServices by services {
        override fun settings(pluginId: String) = this@PluginRegistry.settings(pluginId)
    }
}
