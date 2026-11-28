package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.model.Source
import ca.taibo.mediaplayer.plugin.TransportSession
import ca.taibo.mediaplayer.search.MergedSong
import ca.taibo.mediaplayer.search.SearchService
import ca.taibo.mediaplayer.runtime.PluginRegistry
import ca.taibo.mediaplayer.storage.StorageManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class PlaybackState(
    val queue: List<Song> = emptyList(),
    val index: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val error: String? = null,
) {
    val current: Song? get() = queue.getOrNull(index)
}

/** The platform player. Items are identified by their song key and resolved lazily. */
interface Playback {
    val state: StateFlow<PlaybackState>
    fun play(queue: List<MergedSong>, start: Int)
    fun togglePlay()
    fun next()
    fun previous()
    fun seekTo(positionMs: Long)
}

class UnsupportedPlayback(private val reason: String) : Playback {
    override val state = MutableStateFlow(PlaybackState())
    override fun play(queue: List<MergedSong>, start: Int) {
        state.value = PlaybackState(queue.map { it.primary }, start, error = reason)
    }
    override fun togglePlay() = Unit
    override fun next() = Unit
    override fun previous() = Unit
    override fun seekTo(positionMs: Long) = Unit
}

/** What the player should read for a song. */
sealed interface ResolvedStream {
    data class Url(val url: String, val headers: Map<String, String>) : ResolvedStream
    data class File(val uri: String) : ResolvedStream
    data class Transport(val sessionId: String, val path: String, val sizeBytes: Long) : ResolvedStream
}

class NoStreamException(message: String) : Exception(message)

/** Songs the player knows about, by key, so a resolver can find them from a media id. */
class QueueSongs {
    private val songs = mutableMapOf<String, MergedSong>()
    fun put(all: List<MergedSong>) = all.forEach { songs[it.key] = it }
    operator fun get(key: String): MergedSong? = songs[key]
}

/**
 * Open transport sessions by id. When a session closes after its file is
 * complete, the file is kept in the download folder under the storage rule.
 */
class TransportSessions(private val storage: StorageManager, private val scope: CoroutineScope) {
    private val mutex = Mutex()
    private val open = mutableMapOf<String, Pair<TransportSession, Song>>()
    private var next = 0

    suspend fun add(session: TransportSession, song: Song): String = mutex.withLock {
        "t${next++}".also { open[it] = session to song }
    }

    suspend fun get(id: String): TransportSession? = mutex.withLock { open[id]?.first }

    fun close(id: String) {
        scope.launch {
            val (session, song) = mutex.withLock { open.remove(id) } ?: return@launch
            val complete = runCatching { session.available(0) >= session.sizeBytes }.getOrDefault(false)
            session.close()
            if (complete) {
                runCatching { storage.admit(session.path, song, session.path.substringAfterLast('.', "mp3")) }
            }
        }
    }
}

class StreamResolver(
    private val search: SearchService,
    private val registry: PluginRegistry,
    private val sessions: TransportSessions,
) {
    /** Tries each candidate, best first, until one opens. */
    suspend fun resolve(song: MergedSong): ResolvedStream {
        val failures = mutableListOf<String>()
        for (candidate in search.candidates(song)) {
            when (val source = candidate.source) {
                is Source.File -> return ResolvedStream.File(source.uri)
                is Source.Url -> return ResolvedStream.Url(source.url, source.headers)
                is Source.Transported -> {
                    val transport = registry.transportFor(source.kind)
                    if (transport == null) {
                        failures += "no plugin plays ${source.kind} sources"
                        continue
                    }
                    try {
                        val session = transport.open(source)
                        val id = sessions.add(session, song.primary)
                        return ResolvedStream.Transport(id, session.path, session.sizeBytes)
                    } catch (e: Exception) {
                        failures += "${transport.manifest.name}: ${e.message}"
                    }
                }
            }
        }
        throw NoStreamException(
            if (failures.isEmpty()) "No source has '${song.primary.title}'" else failures.joinToString("; "),
        )
    }
}
