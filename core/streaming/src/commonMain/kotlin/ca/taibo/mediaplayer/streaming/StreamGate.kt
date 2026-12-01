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
 * Sets [MediaLibrary.streams]: off while downloads wait for Wi-Fi or privacy holds traffic, as
 * under `PrivacyMode.Hold` or a down kill switch. Without an engine the app turns it off itself.
 */
class StreamGate(
    private val library: MediaLibrary,
    private val streaming: Streaming,
    private val waitingForWifi: Flow<Boolean>,
) {
    // Both start closed: until the engine answers, nothing says traffic may flow.
    private val _held = MutableStateFlow(true)
    private val _trafficAllowed = MutableStateFlow(false)

    /** True while privacy lets no traffic through. A mode still connecting doesn't count. */
    val held: StateFlow<Boolean> = _held.asStateFlow()

    /** True only while traffic flows now, for background work that must not wait on a connection. */
    val trafficAllowed: StateFlow<Boolean> = _trafficAllowed.asStateFlow()

    fun follow(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            poll()
            launch(Dispatchers.Default) {
                combine(waitingForWifi, _held) { waiting, held -> !waiting && !held }
                    .distinctUntilChanged()
                    .collect(library::setStreams)
            }
            while (isActive) {
                delay(POLL_MS)
                poll()
            }
        }
    }

    internal fun poll() {
        val health = runCatching { streaming.networkHealth() }.getOrNull()
        _trafficAllowed.value = health?.trafficAllowed == true
        // One failed check keeps the lists as they were; before any answer they stay closed.
        if (health != null) {
            _held.value = held(health)
            answered = true
        } else if (!answered) {
            _held.value = true
        }
    }

    private var answered = false

    companion object {
        private const val POLL_MS = 5_000L

        // A mode connecting at start-up lets traffic through in seconds; hiding streams for
        // that moment would only make lists flicker.
        fun held(health: NetworkHealth) = !health.trafficAllowed && health.state != "connecting"
    }
}
