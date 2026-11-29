package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.library.LOCAL_PLUGIN_ID
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.plugin.ArtworkProvider
import ca.taibo.mediaplayer.plugin.ArtworkRequest
import ca.taibo.mediaplayer.plugin.ArtworkType
import ca.taibo.mediaplayer.plugin.HttpGateway
import ca.taibo.mediaplayer.plugin.HttpRequest
import ca.taibo.mediaplayer.plugin.PluginManifest
import ca.taibo.mediaplayer.runtime.mayFetch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Something to show a picture for. Build one with [of], [album] or [artist]. */
data class ArtworkRef(
    val type: ArtworkType,
    val artist: String? = null,
    val album: String? = null,
    val title: String? = null,
    val mbid: String? = null,
    /** An image URL the item's own plugin gave. */
    val url: String? = null,
    val pluginId: String? = null,
    /** A local file whose tags may hold a picture. */
    val localUri: String? = null,
) {
    /** Songs of one album share its cover, so their key is the album's. */
    val key: String = when {
        type == ArtworkType.Artist -> "artist:${norm(artist)}"
        album != null -> "album:${norm(artist)}|${norm(album)}"
        else -> "song:${norm(artist)}|${norm(title)}"
    }

    companion object {
        fun of(song: Song) = ArtworkRef(
            ArtworkType.Song, song.artist, song.album, song.title, song.mbid, song.artworkUrl, song.pluginId,
            localUri = song.id.takeIf { song.pluginId == LOCAL_PLUGIN_ID },
        )

        fun of(album: Album) = ArtworkRef(ArtworkType.Album, album.artist, album.title, url = album.artworkUrl, pluginId = album.pluginId)
        fun of(artist: Artist) = ArtworkRef(ArtworkType.Artist, artist.name, url = artist.artworkUrl, pluginId = artist.pluginId)
        fun album(title: String, artist: String?) = ArtworkRef(ArtworkType.Album, artist, title)
        fun artist(name: String) = ArtworkRef(ArtworkType.Artist, name)

        private fun norm(s: String?) = s.orEmpty().trim().lowercase()
    }
}

/**
 * Finds and caches artwork. A local file's own picture wins, then the URL its catalog
 * gave, then artwork plugins in order. Results and misses both land in [cache].
 */
class ArtworkService(
    private val cache: ArtworkCache,
    private val http: HttpGateway,
    private val embedded: EmbeddedArtwork,
    private val providers: () -> List<ArtworkProvider>,
    private val manifestOf: (pluginId: String) -> PluginManifest?,
    /** A local file of that album, for album rows that carry no file of their own. */
    private val localFileOf: suspend (album: String, artist: String?) -> String?,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    /** MusicBrainz allows one request a second; artwork plugins get the same spacing. */
    private val pluginIntervalMs: Long = 1_000,
    private val retryAfterFailureMs: Long = 10 * 60 * 1000,
) {
    private val inFlight = mutableMapOf<String, Deferred<ByteArray?>>()
    private val failedAt = mutableMapOf<String, Long>()
    private val lock = Mutex()
    private val pluginGate = Mutex()
    private var lastPluginCall = Long.MIN_VALUE / 2

    /** Encoded image bytes, or null when there's no artwork. */
    suspend fun load(ref: ArtworkRef): ByteArray? {
        localStep(ref)?.let { (key, uri) -> step(key) { embedded.read(uri)?.takeIf(::isImage) }?.let { return it } }
        ref.url?.let { url ->
            val owner = ref.pluginId?.let(manifestOf)
            if (owner != null && owner.mayFetch(url)) step("url:$url") { download(url) }?.let { return it }
        }
        return step(ref.key) { fromPlugins(ref) }
    }

    /** Cache key and file for the embedded picture: one per album, so every track doesn't repeat it. */
    private suspend fun localStep(ref: ArtworkRef): Pair<String, String>? {
        if (ref.type == ArtworkType.Artist) return null
        val uri = ref.localUri ?: ref.album?.takeIf { ref.pluginId == LOCAL_PLUGIN_ID }?.let { localFileOf(it, ref.artist) } ?: return null
        val key = "embedded:" + (if (ref.album != null) ref.key else uri)
        return key to uri
    }

    /**
     * Cached bytes for [key], or runs [fetch] and caches what it finds. Concurrent callers, such as
     * every row of one album, share a single fetch. A thrown fetch is retried later, not cached.
     */
    private suspend fun step(key: String, fetch: suspend () -> ByteArray?): ByteArray? {
        cached(key)?.let { return it.getOrNull() }
        val job = lock.withLock {
            // Lazy, so it can only finish and remove itself after it is in the map.
            inFlight.getOrPut(key) {
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        val known = cached(key)
                        if (known != null) known.getOrNull() else fetchAndStore(key, fetch)
                    } finally {
                        withContext(NonCancellable) { lock.withLock { inFlight.remove(key) } }
                    }
                }
            }
        }
        return job.await()
    }

    /** Success with bytes or null for a known answer, null when the cache doesn't know. */
    private suspend fun cached(key: String): Result<ByteArray?>? = when (val c = cache.get(key)) {
        is CachedArt.Hit -> Result.success(c.bytes)
        CachedArt.Missing -> Result.success(null)
        CachedArt.Unknown -> null
    }

    private suspend fun fetchAndStore(key: String, fetch: suspend () -> ByteArray?): ByteArray? {
        if (lock.withLock { failedAt[key] }?.let { now() - it < retryAfterFailureMs } == true) return null
        val bytes = try {
            fetch()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lock.withLock { failedAt[key] = now() }
            return null
        }
        if (bytes == null) cache.putMissing(key) else cache.put(key, bytes)
        return bytes
    }

    private suspend fun fromPlugins(ref: ArtworkRef): ByteArray? {
        var failure: Exception? = null
        for (plugin in providers()) {
            try {
                val image = paced { plugin.artwork(ArtworkRequest(ref.type, ref.artist, ref.album, ref.title, ref.mbid)) } ?: continue
                download(image.url)?.let { return it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
            }
        }
        // Without this, one plugin's outage would be cached as "no artwork" for a week.
        failure?.let { throw it }
        return null
    }

    private suspend fun <T> paced(block: suspend () -> T): T = pluginGate.withLock {
        val wait = lastPluginCall + pluginIntervalMs - now()
        if (wait > 0) delay(wait)
        try {
            block()
        } finally {
            lastPluginCall = now()
        }
    }

    private suspend fun download(url: String): ByteArray? {
        val response = http.send(HttpRequest(url))
        if (response.status == 404) return null
        if (response.status !in 200..299) error("HTTP ${response.status} from $url")
        return response.bytes.takeIf { it.size <= MAX_IMAGE_BYTES && isImage(it) }
    }

    private companion object {
        const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

        fun isImage(b: ByteArray): Boolean = b.size > 12 && (
            (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()) ||
                (b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()) ||
                b.decodeToString(0, 3) == "GIF" ||
                (b.decodeToString(0, 4) == "RIFF" && b.decodeToString(8, 12) == "WEBP")
            )
    }
}
