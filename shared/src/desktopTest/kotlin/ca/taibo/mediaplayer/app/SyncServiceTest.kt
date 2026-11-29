package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.plugin.ConnectionMonitor
import ca.taibo.mediaplayer.plugin.FileAccess
import ca.taibo.mediaplayer.plugin.HostServices
import ca.taibo.mediaplayer.plugin.HttpGateway
import ca.taibo.mediaplayer.plugin.KeyValueStore
import ca.taibo.mediaplayer.plugin.PLUGIN_API_VERSION
import ca.taibo.mediaplayer.plugin.PluginKind
import ca.taibo.mediaplayer.plugin.PluginManifest
import ca.taibo.mediaplayer.plugin.SettingField
import ca.taibo.mediaplayer.plugin.SettingType
import ca.taibo.mediaplayer.plugin.SocketFactory
import ca.taibo.mediaplayer.runtime.InMemoryPluginStateStore
import ca.taibo.mediaplayer.runtime.InstalledPlugin
import ca.taibo.mediaplayer.runtime.PluginDownloader
import ca.taibo.mediaplayer.runtime.PluginRegistry
import ca.taibo.mediaplayer.storage.StorageMode
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

private object NoServices : HostServices {
    override val http: HttpGateway get() = error("unused")
    override val sockets: SocketFactory get() = error("unused")
    override val connection: ConnectionMonitor get() = error("unused")
    override val files: FileAccess get() = error("unused")
    override fun downloadDir(pluginId: String) = "/tmp/$pluginId"
    override fun storage(pluginId: String): KeyValueStore = error("unused")
    override fun settings(pluginId: String) = emptyMap<String, String>()
    override fun log(pluginId: String, line: String) = Unit
    override fun sha1(bytes: ByteArray) = ByteArray(20)
}

private class MemoryBackend : SyncBackend {
    var document: String? = null
    override suspend fun pull() = document
    override suspend fun push(document: String) {
        this.document = document
    }
}

class SyncServiceTest {
    private val manifest = PluginManifest(
        "radio", "Radio", "1", PLUGIN_API_VERSION, setOf(PluginKind.Catalog),
        settings = listOf(SettingField("key", "Key", SettingType.Secret), SettingField("region", "Region")),
    )

    private inner class Device(backend: SyncBackend) {
        val registry = PluginRegistry(emptyList(), InMemoryPluginStateStore(), NoServices, PluginDownloader { error("offline") })
        val settings = SettingsStore(Files.createTempDirectory("sync").resolve("settings.json").toString())
        val sync = SyncService(backend, registry, settings)
    }

    @Test
    fun pluginsAndSettingsFollowYouButSecretsStay() = runBlocking {
        val backend = MemoryBackend()
        val phone = Device(backend)
        val laptop = Device(backend)

        phone.registry.install(InstalledPlugin("https://x/manifest.json", manifest, "export default {};"))
        phone.registry.setSettings("radio", mapOf("key" to "s3cret", "region" to "CA"))
        phone.settings.update { it.copy(storage = StorageMode.FitCap(5_000_000_000), downloadDir = "/phone/music", theme = ThemeMode.Light) }
        phone.sync.sync(now = 100)

        laptop.settings.update { it.copy(downloadDir = "/laptop/music") }
        laptop.sync.sync(now = 200)

        assertEquals(listOf("radio"), laptop.registry.entries.value.map { it.manifest.id })
        assertEquals(mapOf("region" to "CA"), laptop.registry.settings("radio"))
        assertEquals(StorageMode.FitCap(5_000_000_000), laptop.settings.state.value.storage)
        assertEquals("/laptop/music", laptop.settings.state.value.downloadDir)
        assertEquals(ThemeMode.Light, laptop.settings.state.value.theme)
        assertFalse("s3cret" in backend.document.orEmpty())
    }

    @Test
    fun aDeviceDoesntReapplyItsOwnPush() = runBlocking {
        val backend = MemoryBackend()
        val phone = Device(backend)
        phone.sync.sync(now = 100)
        phone.registry.install(InstalledPlugin("https://x/manifest.json", manifest, "export default {};"))
        phone.sync.sync(now = 200)
        assertEquals(listOf("radio"), phone.registry.entries.value.map { it.manifest.id })
    }
}
