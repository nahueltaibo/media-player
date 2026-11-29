package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.plugin.PluginJson
import ca.taibo.mediaplayer.runtime.PluginRegistry
import ca.taibo.mediaplayer.runtime.PluginState
import ca.taibo.mediaplayer.runtime.withoutSecrets
import kotlinx.serialization.Serializable

/** What follows you between devices: installed plugins, their settings minus secrets, and app settings. */
@Serializable
data class SyncedDocument(
    val updatedAt: Long,
    val plugins: PluginState,
    val settings: AppSettings,
)

class SyncService(
    private val backend: SyncBackend,
    private val registry: PluginRegistry,
    private val settings: SettingsStore,
) {
    /** Pulls the remote copy if another device pushed since this one last synced, then pushes this device's state. */
    suspend fun sync(now: Long) {
        val lastSyncedAt = settings.state.value.lastSyncedAt
        val remote = backend.pull()?.let { runCatching { PluginJson.decodeFromString(SyncedDocument.serializer(), it) }.getOrNull() }
        if (remote != null && remote.updatedAt > lastSyncedAt) {
            registry.applySynced(remote.plugins)
            // Download folders differ per device, so that one setting stays local.
            settings.update { local ->
                remote.settings.copy(downloadDir = local.downloadDir, syncEnabled = local.syncEnabled, lastSyncedAt = local.lastSyncedAt)
            }
        }
        val document = SyncedDocument(now, registry.currentState().withoutSecrets(), settings.state.value.copy(downloadDir = null, lastSyncedAt = 0))
        backend.push(PluginJson.encodeToString(SyncedDocument.serializer(), document))
        settings.update { it.copy(lastSyncedAt = now) }
    }
}
