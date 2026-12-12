package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.SettingsStore
import ca.taibo.mediaplayer.engine.NetworkRules
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.engine.UploadPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** What Settings chose for the network. Limits are bytes per second; null is unlimited. */
data class RuleSettings(
    val wifiOnly: Boolean = false,
    val upload: UploadPolicy = UploadPolicy.Always,
    val downloadLimitBps: Long? = null,
    val uploadLimitBps: Long? = null,
)

/**
 * Turns the network settings and the connection into the engine's rules. [unmetered] is false
 * on mobile data; where the platform can't tell, [detectsMobileData] is false and it stays true.
 * Downloads also wait while [storageLow] says the disk is nearly full.
 */
class StreamRules(
    private val library: SettingsStore,
    private val streaming: Streaming,
    private val unmetered: StateFlow<Boolean>,
    val detectsMobileData: Boolean,
    private val storageLow: StateFlow<Boolean> = MutableStateFlow(false),
) {
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<RuleSettings> = _settings.asStateFlow()

    /** Wi-Fi only is on and the device is on mobile data: streams wait, cached files still play. */
    val waitingForWifi: Flow<Boolean> = combine(_settings, unmetered) { s, free -> s.wifiOnly && !free }

    /** The device's storage is nearly full: streams wait until space is freed. */
    val waitingForSpace: StateFlow<Boolean> get() = storageLow

    fun update(settings: RuleSettings) {
        library.saveSetting(WIFI_ONLY, settings.wifiOnly.toString())
        library.saveSetting(UPLOAD, settings.upload.name)
        library.saveSetting(DOWNLOAD_LIMIT, settings.downloadLimitBps?.toString())
        library.saveSetting(UPLOAD_LIMIT, settings.uploadLimitBps?.toString())
        _settings.value = settings
    }

    /** The engine's rules for these settings on this connection. */
    fun rules(settings: RuleSettings, unmetered: Boolean, storageLow: Boolean = false) = NetworkRules(
        downloadsPaused = (settings.wifiOnly && !unmetered) || storageLow,
        upload = settings.upload,
        downloadLimitBps = settings.downloadLimitBps,
        uploadLimitBps = settings.uploadLimitBps,
    )

    /** Applies the rules now and whenever the settings or the connection change. */
    fun follow(scope: CoroutineScope) {
        scope.launch(Dispatchers.Default) {
            combine(_settings, unmetered, storageLow, ::rules).distinctUntilChanged().collect { runCatching { streaming.setRules(it) } }
        }
    }

    private fun load() = RuleSettings(
        wifiOnly = library.setting(WIFI_ONLY) == "true",
        upload = library.setting(UPLOAD)?.let { v -> UploadPolicy.entries.firstOrNull { it.name == v } } ?: UploadPolicy.Always,
        downloadLimitBps = library.setting(DOWNLOAD_LIMIT)?.toLongOrNull(),
        uploadLimitBps = library.setting(UPLOAD_LIMIT)?.toLongOrNull(),
    )

    companion object {
        private const val WIFI_ONLY = "network.wifi_only"
        private const val UPLOAD = "network.upload"
        private const val DOWNLOAD_LIMIT = "network.download_limit_bps"
        private const val UPLOAD_LIMIT = "network.upload_limit_bps"
        private const val MB = 1024L * 1024

        /** The limits Settings offers; null is unlimited. */
        val DOWNLOAD_LIMITS = listOf(null, 5 * MB, 2 * MB, MB)
        val UPLOAD_LIMITS = listOf(null, MB, MB / 4, MB / 16)
    }
}
