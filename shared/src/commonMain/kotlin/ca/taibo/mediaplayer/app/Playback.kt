package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.library.PlayContext
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.model.Source
import ca.taibo.mediaplayer.model.StreamCandidate
import ca.taibo.mediaplayer.plugin.TransportSession
import ca.taibo.mediaplayer.plugin.TransportStatus
import ca.taibo.mediaplayer.search.MergedSong
import ca.taibo.mediaplayer.search.SearchService
import ca.taibo.mediaplayer.runtime.PluginRegistry
import ca.taibo.mediaplayer.storage.StorageManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class RepeatMode { Off, All, One }

data class PlaybackState(
    val queue: List<Song> = emptyList(),
    val index: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0,
    /** How far the player has loaded ahead. */
    val bufferedMs: Long = 0,
    val durationMs: Long = 0,
    val shuffle: Boolean = false,
    val repeat: RepeatMode = RepeatMode.Off,
    val context: PlayContext? = null,
    val error: String? = null,
) {
    val current: Song? get() = queue.getOrNull(index)
}

/** The platform player. Items are identified by their song key and resolved lazily. */
interface Playback {
    val state: StateFlow<PlaybackState>
    fun play(queue: List<MergedSong>, start: Int, context: PlayContext? = null)
    fun togglePlay()
    fun next()
    fun previous()
    fun seekTo(positionMs: Long)
    fun setShuffle(enabled: Boolean)
    fun setRepeat(mode: RepeatMode)

    /** Plays the current song from another of its [SongSources.options], keeping the position. */
    fun switchSource(option: Int)
}

class UnsupportedPlayback(private val reason: String) : Playback {
    override val state = MutableStateFlow(PlaybackState())
    override fun play(queue: List<MergedSong>, start: Int, context: PlayContext?) {
        state.value = PlaybackState(queue.map { it.primary }, start, context = context, error = reason)
    }
    override fun togglePlay() = Unit
    override fun next() = Unit
    override fun previous() = Unit
    override fun seekTo(positionMs: Long) = Unit
    override fun setShuffle(enabled: Boolean) = state.update { it.copy(shuffle = enabled) }
    override fun setRepeat(mode: RepeatMode) = state.update { it.copy(repeat = mode) }
    override fun switchSource(option: Int) = Unit
}

/** What the player should read for a song. */
sealed interface ResolvedStream {
    data class Url(val url: String, val headers: Map<String, String>) : ResolvedStream
    data class File(val uri: String) : ResolvedStream
    data class Transport(val sessionId: String, val path: String, val sizeBytes: Long) : ResolvedStream
}

class NoStreamException(message: String) : Exception(message)

/** Every playable option found for a song, best first, and the one playing. */
data class SongSources(
    val options: List<StreamCandidate>,
    val active: Int,
    /** The open transport session, when [active] is a transported source. */
    val sessionId: String? = null,
    val sizeBytes: Long? = null,
)

/** Songs the player knows about, by key, so a resolver can find them from a media id. */
class QueueSongs {
    private val songs = mutableMapOf<String, MergedSong>()
    fun put(all: List<MergedSong>) = all.forEach { songs[it.key] = it }
    operator fun get(key: String): MergedSong? = songs[key]

    /** Where the current queue was started from, recorded with each play. */
    val context = MutableStateFlow<PlayContext?>(null)

    /** The media id of the last source switch, so the player doesn't count it as a new play. */
    val switchedTo = MutableStateFlow<String?>(null)
}

/**
 * Open transport sessions by id. When a session closes after its file is
 * complete, the file is kept in the download folder under the storage rule.
 */
class TransportSessions(private val storage: StorageManager, private val scope: CoroutineScope) {
    private class Open(val session: TransportSession, val song: Song, val pluginId: String)

    private val mutex = Mutex()
    private val open = mutableMapOf<String, Open>()
    private var next = 0

    private val _perPlugin = MutableStateFlow<Map<String, Int>>(emptyMap())
    /** How many sessions each transport plugin has open. */
    val perPlugin: StateFlow<Map<String, Int>> = _perPlugin.asStateFlow()

    suspend fun add(session: TransportSession, song: Song, pluginId: String): String = mutex.withLock {
        "t${next++}".also {
            open[it] = Open(session, song, pluginId)
            publish()
        }
    }

    suspend fun get(id: String): TransportSession? = mutex.withLock { open[id]?.session }

    fun close(id: String) {
        scope.launch {
            val entry = mutex.withLock { open.remove(id).also { publish() } } ?: return@launch
            val session = entry.session
            val complete = runCatching { session.available(0) >= session.sizeBytes }.getOrDefault(false)
            session.close()
            if (complete) {
                runCatching { storage.admit(session.path, entry.song, session.path.substringAfterLast('.', "mp3")) }
            }
        }
    }

    private fun publish() {
        _perPlugin.value = open.values.groupingBy { it.pluginId }.eachCount()
    }
}

class StreamResolver(
    private val search: SearchService,
    private val registry: PluginRegistry,
    private val sessions: TransportSessions,
) {
    private val _sources = MutableStateFlow<Map<String, SongSources>>(emptyMap())
    /** Options for recently resolved songs, by song key. */
    val sources: StateFlow<Map<String, SongSources>> = _sources.asStateFlow()

    private val preferred = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** The next [resolve] of this song tries [option] first, from the options already found. */
    fun prefer(songKey: String, option: Int) = preferred.update { it + (songKey to option) }

    /** Tries each candidate, best first, until one opens. */
    suspend fun resolve(song: MergedSong): ResolvedStream {
        val key = song.key
        var wanted: Int? = null
        preferred.update { wanted = it[key]; it - key }
        val known = _sources.value[key]?.options
        val options = if (wanted != null && known != null) known else search.candidates(song)
        val first = wanted?.takeIf { it in options.indices } ?: 0
        val order = listOf(first) + options.indices.filter { it != first }
        val failures = mutableListOf<String>()
        for (i in order) {
            when (val source = options[i].source) {
                is Source.File -> return ResolvedStream.File(source.uri).also { remember(key, SongSources(options, i)) }
                is Source.Url -> return ResolvedStream.Url(source.url, source.headers).also { remember(key, SongSources(options, i)) }
                is Source.Transported -> {
                    val transport = registry.transportFor(source.kind)
                    if (transport == null) {
                        failures += "no plugin plays ${source.kind} sources"
                        continue
                    }
                    try {
                        val session = transport.open(source)
                        val id = sessions.add(session, song.primary, transport.manifest.id)
                        remember(key, SongSources(options, i, id, session.sizeBytes))
                        return ResolvedStream.Transport(id, session.path, session.sizeBytes)
                    } catch (e: CancellationException) {
                        throw e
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

    /** The open session's transfer state, for a song playing from a transported source. */
    suspend fun transportStatus(songKey: String): TransportStatus? {
        val id = _sources.value[songKey]?.sessionId ?: return null
        return sessions.get(id)?.let { runCatching { it.status() }.getOrNull() }
    }

    private fun remember(key: String, sources: SongSources) = _sources.update { all ->
        val next = (all - key) + (key to sources)
        if (next.size > KEEP) next.entries.drop(next.size - KEEP).associate { it.toPair() } else next
    }

    private companion object {
        const val KEEP = 50
    }
}
