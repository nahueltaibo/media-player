package ca.taibo.mediaplayer.search

import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.SearchQuery
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.model.Source
import ca.taibo.mediaplayer.model.StreamCandidate
import ca.taibo.mediaplayer.model.isSameRecordingAs
import ca.taibo.mediaplayer.model.normalizeName
import ca.taibo.mediaplayer.plugin.CatalogProvider
import ca.taibo.mediaplayer.plugin.MetadataProvider
import ca.taibo.mediaplayer.plugin.StreamProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/** One song that may have come from several plugins. [variants] keeps every plugin's copy. */
data class MergedSong(val variants: List<Song>) {
    val primary: Song get() = variants.first()
    val key: String get() = "${primary.pluginId}:${primary.id}"
}

sealed interface TopResult {
    data class SongResult(val song: MergedSong) : TopResult
    data class ArtistResult(val artist: Artist) : TopResult
}

data class SearchOutcome(
    val top: TopResult?,
    val songs: List<MergedSong>,
    val artists: List<Artist>,
    val albums: List<Album>,
    /** Plugin name to error, for plugins that failed this search. */
    val failures: Map<String, String>,
)

/** Where each plugin kind comes from, read fresh on every call so toggles apply at once. */
interface ProviderSource {
    val catalogs: List<CatalogProvider>
    val streams: List<StreamProvider>
    val metadata: List<MetadataProvider>
}

class SearchService(
    private val providers: ProviderSource,
    /** Plugin id whose songs are files on this device, played before anything else. */
    private val localPluginId: String,
) {
    suspend fun search(query: SearchQuery): SearchOutcome = coroutineScope {
        val results = providers.catalogs.map { catalog ->
            async { catalog.manifest.name to catchAll { catalog.search(query) } }
        }.awaitAll()

        val ok = results.mapNotNull { it.second.getOrNull() }
        // Local results first, so a merged song's primary copy is the local one.
        val songs = mergeSongs(ok.flatMap { it.songs }.sortedByDescending { it.pluginId == localPluginId })
        val artists = ok.flatMap { it.artists }.distinctBy { normalizeName(it.name) }
        val albums = ok.flatMap { it.albums }.distinctBy { normalizeName(it.title) + "|" + normalizeName(it.artist.orEmpty()) }

        SearchOutcome(
            top = topResult(query, songs, artists),
            songs = songs,
            artists = artists,
            albums = albums,
            failures = results.mapNotNull { (name, r) -> r.exceptionOrNull()?.let { name to (it.message ?: "failed") } }.toMap(),
        )
    }

    /**
     * Every playable option for a song, best first: files on this device, then
     * HTTP, then transported sources such as torrents. Stream plugins are asked
     * with the song's best-known identity.
     */
    suspend fun candidates(song: MergedSong): List<StreamCandidate> = coroutineScope {
        val local = song.variants.filter { it.pluginId == localPluginId }
            .map { StreamCandidate(Source.File(it.id), pluginId = localPluginId) }
        val found = providers.streams.map { provider ->
            async {
                val variant = song.variants.firstOrNull { it.pluginId == provider.manifest.id } ?: song.primary
                catchAll { withTimeoutOrNull(STREAM_TIMEOUT_MS) { provider.streams(variant) }.orEmpty() }.getOrDefault(emptyList())
            }
        }.awaitAll().flatten()
        (local + found).sortedBy { rank(it.source) }
    }

    /** Fills in what metadata plugins know. A plugin that fails is skipped. */
    suspend fun enrich(song: Song): Song = providers.metadata.fold(song) { current, plugin ->
        catchAll { plugin.enrich(current) }.getOrDefault(current)
    }

    private fun topResult(query: SearchQuery, songs: List<MergedSong>, artists: List<Artist>): TopResult? {
        val wanted = normalizeName(query.text)
        artists.firstOrNull { normalizeName(it.name) == wanted }?.let { return TopResult.ArtistResult(it) }
        songs.firstOrNull { normalizeName(it.primary.title) == wanted }?.let { return TopResult.SongResult(it) }
        return songs.firstOrNull()?.let(TopResult::SongResult) ?: artists.firstOrNull()?.let(TopResult::ArtistResult)
    }

    companion object {
        const val STREAM_TIMEOUT_MS = 30_000L

        fun rank(source: Source) = when (source) {
            is Source.File -> 0
            is Source.Url -> 1
            is Source.Transported -> 2
        }
    }
}

/** Groups songs that are the same recording, keeping their first-seen order. */
fun mergeSongs(songs: List<Song>): List<MergedSong> {
    val groups = mutableListOf<MutableList<Song>>()
    for (song in songs) {
        val group = groups.firstOrNull { g -> g.any { it.isSameRecordingAs(song) } }
        if (group != null) group += song else groups += mutableListOf(song)
    }
    return groups.map { MergedSong(it) }
}

private inline fun <T> catchAll(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}
