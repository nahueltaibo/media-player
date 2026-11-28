package ca.taibo.mediaplayer.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import ca.taibo.mediaplayer.app.AppGraph
import ca.taibo.mediaplayer.app.ResolvedStream
import ca.taibo.mediaplayer.plugin.TransportSession
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.io.RandomAccessFile

internal const val SONG_SCHEME = "song"

internal fun songUri(key: String): Uri = Uri.Builder().scheme(SONG_SCHEME).authority("s").appendQueryParameter("k", key).build()

internal fun Uri.songKey(): String? = if (scheme == SONG_SCHEME) getQueryParameter("k") else null

private const val PLAY_SUFFIX = "|play:"

/** Each play() gets fresh media ids, so replaying a song resolves its sources again. */
fun playId(songKey: String, generation: Int) = "$songKey$PLAY_SUFFIX$generation"

fun songKeyOf(mediaId: String) = mediaId.substringBeforeLast(PLAY_SUFFIX)

/**
 * Remembers how each queued song resolved, so seeking reopens the same stream
 * instead of asking the plugins again.
 */
internal class ResolvedCache(private val graph: AppGraph) {
    private val resolved = mutableMapOf<String, ResolvedStream>()

    @Synchronized
    fun get(key: String): ResolvedStream {
        resolved[key]?.let { return it }
        val song = graph.queueSongs[songKeyOf(key)] ?: throw IOException("Unknown song $key")
        val stream = runBlocking { graph.resolver.resolve(song) }
        resolved[key] = stream
        return stream
    }

    @Synchronized
    fun release(key: String) {
        val stream = resolved.remove(key)
        if (stream is ResolvedStream.Transport) graph.sessions.close(stream.sessionId)
    }

    @Synchronized
    fun releaseAllExcept(keep: Set<String>) = resolved.keys.filterNot { it in keep }.forEach(::release)
}

/** Opens `song://` items by resolving them through the plugins on first read. */
@OptIn(UnstableApi::class)
internal class SongDataSource(
    private val context: Context,
    private val graph: AppGraph,
    private val cache: ResolvedCache,
) : BaseDataSource(true) {

    private var delegate: DataSource? = null
    private var started = false

    override fun open(dataSpec: DataSpec): Long {
        val key = dataSpec.uri.songKey() ?: throw IOException("Not a song URI: ${dataSpec.uri}")
        val stream = try {
            cache.get(key)
        } catch (e: Exception) {
            throw IOException(e.message ?: "Couldn't find a source", e)
        }
        val (source, uri) = when (stream) {
            is ResolvedStream.Url -> DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setDefaultRequestProperties(stream.headers)
                .createDataSource() to Uri.parse(stream.url)
            is ResolvedStream.File -> DefaultDataSource(context, false) to fileUri(stream.uri)
            is ResolvedStream.Transport -> {
                val session = runBlocking { graph.sessions.get(stream.sessionId) } ?: throw IOException("The torrent session closed")
                TransportDataSource(session) to Uri.fromFile(java.io.File(stream.path))
            }
        }
        delegate = source
        transferInitializing(dataSpec)
        val length = source.open(dataSpec.buildUpon().setUri(uri).build())
        started = true
        transferStarted(dataSpec)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = delegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        if (n > 0) bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = delegate?.uri

    override fun close() {
        try {
            delegate?.close()
        } finally {
            delegate = null
            // Media3 crashes if a transfer ends that never started.
            if (started) transferEnded()
            started = false
        }
    }

    private fun fileUri(value: String): Uri = if (value.contains("://")) Uri.parse(value) else Uri.fromFile(java.io.File(value))

    class Factory(private val context: Context, private val graph: AppGraph, private val cache: ResolvedCache) : DataSource.Factory {
        override fun createDataSource(): DataSource = SongDataSource(context, graph, cache)
    }
}

/**
 * Reads a file a transport plugin is still filling. Each read waits until the
 * plugin reports bytes at the read position, which also tells it what to fetch next.
 */
@OptIn(UnstableApi::class)
internal class TransportDataSource(private val session: TransportSession) : BaseDataSource(true) {
    private var file: RandomAccessFile? = null
    private var position = 0L
    private var uri: Uri? = null

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        position = dataSpec.position
        transferInitializing(dataSpec)
        transferStarted(dataSpec)
        return session.sizeBytes - position
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position >= session.sizeBytes) return C.RESULT_END_OF_INPUT
        val ready = waitForBytes()
        val raf = file ?: RandomAccessFile(session.path, "r").also { file = it }
        raf.seek(position)
        val n = raf.read(buffer, offset, minOf(length.toLong(), ready).toInt())
        if (n <= 0) return C.RESULT_END_OF_INPUT
        position += n
        bytesTransferred(n)
        return n
    }

    private fun waitForBytes(): Long {
        val deadline = System.currentTimeMillis() + STALL_TIMEOUT_MS
        while (true) {
            val ready = runBlocking { session.available(position) }
            if (ready > 0) return ready
            if (System.currentTimeMillis() > deadline) throw IOException("No data from peers for ${STALL_TIMEOUT_MS / 1000}s")
            Thread.sleep(POLL_MS)
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        file?.close()
        file = null
        transferEnded()
    }

    private companion object {
        const val POLL_MS = 250L
        const val STALL_TIMEOUT_MS = 90_000L
    }
}
