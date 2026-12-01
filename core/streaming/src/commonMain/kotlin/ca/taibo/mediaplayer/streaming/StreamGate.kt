package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.engine.NetworkHealth
import ca.taibo.mediaplayer.engine.Streaming
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Whether torrents can play now, for [MediaLibrary.streams]: not while downloads wait for
 * Wi-Fi, nor while privacy holds traffic, as under `PrivacyMode.Hold` or a down kill switch.
 * Without an engine the app sets the library's flag off itself.
 */
class StreamGate(
    private val library: MediaLibrary,
    private val streaming: Streaming,
    private val waitingForWifi: Flow<Boolean>,
) {
    private val _held = MutableStateFlow(false)

    /** True while the privacy mode lets no traffic through. */
    val held: StateFlow<Boolean> = _held.asStateFlow()

    fun follow(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                _held.value = runCatching { held(streaming.networkHealth()) }.getOrDefault(false)
                delay(POLL_MS)
            }
        }
        scope.launch(Dispatchers.Default) {
            combine(waitingForWifi, _held) { waiting, held -> !waiting && !held }
                .distinctUntilChanged()
                .collect(library::setStreams)
        }
    }

    companion object {
        private const val POLL_MS = 5_000L

        // A mode still connecting at start-up lets traffic through in seconds; hiding streams
        // for that moment would only make lists flicker.
        fun held(health: NetworkHealth) = !health.trafficAllowed && health.state != "connecting"
    }
}
