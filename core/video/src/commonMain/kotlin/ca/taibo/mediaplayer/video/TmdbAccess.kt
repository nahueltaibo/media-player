package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.streaming.SecretStore
import ca.taibo.mediaplayer.engine.VideoCatalog
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlin.concurrent.Volatile
import kotlin.jvm.Synchronized

/** Where the TMDB key comes from, for Settings. Never the key itself. */
enum class TmdbKeySource { Saved, BuiltIn, None }

/**
 * The key to use when none is saved in Settings: [fromEnvironment] (the `TMDB_API_KEY`
 * environment variable, read when the app starts) when set, else the one built into the app.
 * Lets a desktop install find its key again after a reinstall without typing it.
 */
fun fallbackTmdbKey(fromEnvironment: String?, builtIn: String): String =
    fromEnvironment?.trim()?.ifEmpty { null } ?: builtIn.trim()

/**
 * The TMDB catalog, opened with the key typed in Settings, else the one built into the app.
 * A saved key lives in [secrets]. Without either, videos keep their file names and frames.
 */
class TmdbAccess(
    private val secrets: SecretStore,
    private val builtIn: String,
    /** Opens the catalog for a key; throws when the key is malformed or the engine is missing. */
    private val open: (String) -> VideoCatalog,
) {
    private var opened: Pair<String, VideoCatalog?>? = null
    private val _changed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Emits after the saved key changes. */
    val changed: SharedFlow<Unit> = _changed.asSharedFlow()

    /** True once TMDB refused the key in use, until it takes one again. */
    @Volatile
    var keyRefused: Boolean = false
        private set

    /** What the last lookups learned of the key in use. */
    fun reportKey(accepted: Boolean) {
        keyRefused = !accepted
    }

    val canSave get() = secrets.available

    fun source(): TmdbKeySource = when {
        saved() != null -> TmdbKeySource.Saved
        builtIn.isNotBlank() -> TmdbKeySource.BuiltIn
        else -> TmdbKeySource.None
    }

    /** The catalog for the current key, opened once per key; null without a usable key. */
    @Synchronized
    fun catalog(): VideoCatalog? {
        val key = saved() ?: builtIn.trim().ifEmpty { null } ?: return null
        opened?.let { (k, catalog) -> if (k == key) return catalog }
        return runCatching { open(key) }.getOrNull().also { opened = key to it }
    }

    /**
     * Saves [key], a v3 API key or a v4 read token, over the built-in one, once TMDB takes it;
     * blank goes back to the built-in key. Throws, saving nothing, when TMDB refuses the key or
     * can't be reached, or the key store can't keep it. Blocks on the network.
     */
    @Synchronized
    fun save(key: String?) {
        check(secrets.available) { "This system has no secure key store for the app, so a TMDB key can't be saved." }
        val clean = key?.trim()?.ifEmpty { null }
        val checked = clean?.let { k -> open(k).also { it.checkKey() } }
        secrets.write(NAME, clean)
        if (clean != null) opened = clean to checked
        keyRefused = false
        _changed.tryEmit(Unit)
    }

    private fun saved(): String? =
        if (secrets.available) runCatching { secrets.read(NAME) }.getOrNull()?.trim()?.ifEmpty { null } else null

    private companion object {
        const val NAME = "tmdb_api_key"
    }
}
