package ca.taibo.mediaplayer.streaming

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Watches the free space where the engine keeps its torrents. [low] turns on below [lowBytes]
 * and off again only above [okBytes], so downloads don't flap at the edge. A full disk takes the
 * app's own database with it, so downloads stop while there is still room to save.
 */
class StorageGuard(
    /** Free bytes on the engine's volume; null where the platform can't tell. */
    private val freeBytes: () -> Long?,
    private val lowBytes: Long = LOW_BYTES,
    private val okBytes: Long = OK_BYTES,
) {
    private val _low = MutableStateFlow(false)
    val low: StateFlow<Boolean> = _low.asStateFlow()

    fun follow(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                check()
                delay(POLL_MS)
            }
        }
    }

    internal fun check() {
        val free = runCatching { freeBytes() }.getOrNull() ?: return
        _low.value = if (_low.value) free < okBytes else free < lowBytes
    }

    companion object {
        private const val MB = 1024L * 1024
        const val LOW_BYTES = 64 * MB
        const val OK_BYTES = 128 * MB

        // A stream fills a few MB a second, so a slower check could run the disk out between two.
        private const val POLL_MS = 1_000L
    }
}
