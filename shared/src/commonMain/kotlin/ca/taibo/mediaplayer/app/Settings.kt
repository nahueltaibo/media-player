package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.plugin.PluginJson
import ca.taibo.mediaplayer.storage.StorageMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlinx.serialization.Serializable

@Serializable
enum class ThemeMode { System, Light, Dark }

@Serializable
data class AppSettings(
    /** System follows the phone's dark mode. */
    val theme: ThemeMode = ThemeMode.System,
    val storage: StorageMode = StorageMode.KeepAll,
    /** Plugins may use sockets (torrents) on mobile data. */
    val allowMobileData: Boolean = false,
    /** Where downloads are saved. Null means the app's default folder. */
    val downloadDir: String? = null,
    val syncEnabled: Boolean = false,
    /** When this device last synced. Kept local: it never travels in the synced document. */
    val lastSyncedAt: Long = 0,
)

class SettingsStore(private val path: String) {
    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state.asStateFlow()

    fun update(change: (AppSettings) -> AppSettings) {
        val next = change(_state.value)
        val file = Path(path)
        file.parent?.let { SystemFileSystem.createDirectories(it) }
        SystemFileSystem.sink(file).buffered().use { it.writeString(PluginJson.encodeToString(AppSettings.serializer(), next)) }
        _state.value = next
    }

    private fun load(): AppSettings {
        val file = Path(path)
        if (!SystemFileSystem.exists(file)) return AppSettings()
        return runCatching {
            PluginJson.decodeFromString(AppSettings.serializer(), SystemFileSystem.source(file).buffered().use { it.readString() })
        }.getOrDefault(AppSettings())
    }
}
