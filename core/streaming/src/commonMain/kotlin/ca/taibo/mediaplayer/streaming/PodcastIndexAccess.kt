package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.engine.PodcastCatalog
import kotlin.jvm.Synchronized

/**
 * The podcast catalog, opened with the Podcast Index key and secret saved in Settings, else the
 * ones built into the app. Search and feeds work without them; only Trending needs them.
 */
class PodcastIndexAccess(
    private val secrets: SecretStore,
    private val builtInKey: String,
    private val builtInSecret: String,
    /** Opens the catalog with a key and secret, or none; throws when the engine is missing. */
    private val open: (String?, String?) -> PodcastCatalog,
) {
    private var opened: Pair<Pair<String, String>?, PodcastCatalog>? = null

    val canSave get() = secrets.available

    fun source(): TmdbKeySource = when {
        saved() != null -> TmdbKeySource.Saved
        builtIn() != null -> TmdbKeySource.BuiltIn
        else -> TmdbKeySource.None
    }

    /** The catalog for the keys in use, opened once per pair. */
    @Synchronized
    fun catalog(): PodcastCatalog {
        val keys = saved() ?: builtIn()
        opened?.let { (k, catalog) -> if (k == keys) return catalog }
        return open(keys?.first, keys?.second).also { opened = keys to it }
    }

    /**
     * Saves [key] and [secret] over the built-in ones once Podcast Index takes them; both blank
     * goes back to the built-in pair. Throws, saving nothing, when it refuses them or can't be
     * reached, or the key store can't keep them. Blocks on the network.
     */
    @Synchronized
    fun save(key: String?, secret: String?) {
        check(secrets.available) { "This system has no secure key store for the app, so the keys can't be saved." }
        val pair = key?.trim()?.ifEmpty { null }?.let { k -> secret?.trim()?.ifEmpty { null }?.let { k to it } }
        if (pair == null && (!key.isNullOrBlank() || !secret.isNullOrBlank())) {
            throw IllegalArgumentException("Enter both the key and the secret.")
        }
        val checked = pair?.let { (k, s) -> open(k, s).also { it.trending(1) } }
        secrets.write(KEY, pair?.first)
        secrets.write(SECRET, pair?.second)
        opened = checked?.let { pair to it }
    }

    private fun builtIn(): Pair<String, String>? =
        builtInKey.trim().ifEmpty { null }?.let { k -> builtInSecret.trim().ifEmpty { null }?.let { k to it } }

    private fun saved(): Pair<String, String>? {
        if (!secrets.available) return null
        val key = runCatching { secrets.read(KEY) }.getOrNull()?.trim()?.ifEmpty { null } ?: return null
        val secret = runCatching { secrets.read(SECRET) }.getOrNull()?.trim()?.ifEmpty { null } ?: return null
        return key to secret
    }

    private companion object {
        const val KEY = "podcastindex_api_key"
        const val SECRET = "podcastindex_api_secret"
    }
}
