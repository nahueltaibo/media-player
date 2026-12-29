package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.streaming.PlaySource
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.db.SourceStore
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.engine.TorrentSubtitle
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.playback.StreamSubtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.random.Random

/**
 * Serves the subtitle files a video's torrent holds for it, such as `Subs/2_English.srt`, so the
 * player can list them. A video in the user's own folders keeps to the subtitles beside it.
 */
class TorrentSubtitles(
    private val library: SourceStore,
    private val streaming: Streaming,
    private val sources: SourceResolver,
    /** Subtitle language codes, preferred first, as [SubtitleLanguages] keeps them. */
    private val languages: () -> List<String>,
    private val log: (String) -> Unit = {},
) {
    /**
     * The video's torrent subtitles as they download: once with those in the preferred
     * languages and the forced ones, then again with the rest. Each file waits [timeoutSecs] at most.
     */
    fun forVideo(id: MediaId, timeoutSecs: Int = DOWNLOAD_TIMEOUT_SECS): Flow<List<StreamSubtitle>> = flow {
        val (hash, files) = listed(id) ?: return@flow
        val picked = pickSubtitles(files, languages())
        if (picked.isEmpty()) return@flow
        val request = Random.nextLong()
        val slots = Semaphore(PARALLEL_DOWNLOADS)
        val served = mutableListOf<StreamSubtitle>()
        coroutineScope {
            // The downloads block their threads, so the scope only ends once the engine lets them go.
            // It starts at once: cancelled before it ran, it would tell the engine nothing.
            val release = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    streaming.cancelSubtitles(request)
                }
            }
            for (batch in listOf(picked.filter { it.wanted }, picked.filter { !it.wanted })) {
                if (batch.isEmpty()) continue
                val got = coroutineScope {
                    batch.map { p -> async { slots.withPermit { serve(hash, p, timeoutSecs, request) } } }.awaitAll()
                }.filterNotNull()
                if (got.isEmpty()) continue
                served += got
                emit(served.toList())
            }
            release.cancel()
        }
    }.flowOn(Dispatchers.IO)

    /** The video's torrent and its subtitle files; null when it plays from no torrent here. */
    private fun listed(id: MediaId): Pair<String, List<TorrentSubtitle>>? {
        val stored = library.sources(id).map { it.source }
        if (stored.any { it is MediaSource.UserFile }) return null
        val torrent = stored.firstNotNullOfOrNull { it as? MediaSource.TorrentFile } ?: return null
        return try {
            // A cached video plays without its torrent; adding it back only for subtitles isn't worth the traffic.
            // The server's copy may be another release, which the torrent's subtitles don't fit.
            val plays = sources.playable(id)
            if (plays is PlaySource.Server || (streaming.added(torrent.infoHash) == null && plays !is PlaySource.Stream)) return null
            sources.ensureAdded(torrent.infoHash)
            torrent.infoHash to streaming.subtitles(torrent.infoHash, torrent.fileIndex)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("No subtitle list for $id: ${e.message}")
            null
        }
    }

    private fun serve(hash: String, p: PickedSubtitle, timeoutSecs: Int, request: Long): StreamSubtitle? = try {
        val served = streaming.subtitleUrl(hash, p.file.index, timeoutSecs, request)
        StreamSubtitle(served.url, "torrent:${p.file.path}", p.file.language, p.label, p.file.forced, served.vtt, p.preferred)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Subtitle ${p.file.path} didn't load: ${e.message}")
        null
    }

    companion object {
        /** Subtitle files are small, but they queue behind the playhead's pieces. */
        const val DOWNLOAD_TIMEOUT_SECS = 90

        /** The most subtitle files one video lists. */
        const val MAX_FILES = 8
        private const val PARALLEL_DOWNLOADS = 3
    }
}

/**
 * A torrent subtitle chosen for the player. [wanted] ones, in a preferred language or forced,
 * download first; the [preferred] one shows unless the user picks another.
 */
data class PickedSubtitle(val file: TorrentSubtitle, val label: String, val wanted: Boolean, val preferred: Boolean)

/**
 * Up to [TorrentSubtitles.MAX_FILES] of [files]: those in [languages] (codes, preferred first) in
 * that order, then forced ones, then the rest. Labels tell same-language files apart.
 */
fun pickSubtitles(files: List<TorrentSubtitle>, languages: List<String>): List<PickedSubtitle> {
    fun rank(s: TorrentSubtitle): Int {
        val code = s.language?.lowercase() ?: return Int.MAX_VALUE
        val i = languages.indexOfFirst { it.lowercase() == code || it.lowercase().substringBefore('-') == code.substringBefore('-') }
        return if (i < 0) Int.MAX_VALUE else i
    }
    val ordered = files.sortedWith(
        compareBy<TorrentSubtitle>({ rank(it) == Int.MAX_VALUE && !it.forced }, ::rank, { it.forced }, { it.sdh }),
    ).take(TorrentSubtitles.MAX_FILES)
    val best = ordered.firstOrNull { rank(it) != Int.MAX_VALUE && !it.forced }
    val labels = ordered.map(::torrentSubtitleLabel)
    val keys = ordered.map { it.language to torrentSubtitleLabel(it) }
    return ordered.mapIndexed { i, s ->
        val same = keys.withIndex().filter { it.value == keys[i] }.map { it.index }
        val label = if (same.size > 1) "${labels[i]} ${same.indexOf(i) + 1}" else labels[i]
        PickedSubtitle(s, label, wanted = rank(s) != Int.MAX_VALUE || s.forced, preferred = s == best)
    }
}

/**
 * How the track menu tells a torrent subtitle apart: "Forced" or "SDH" when marked, the file's
 * name when it names no language, else "Torrent".
 */
fun torrentSubtitleLabel(s: TorrentSubtitle): String {
    val flags = listOfNotNull("Forced".takeIf { s.forced }, "SDH".takeIf { s.sdh })
    return when {
        flags.isNotEmpty() -> flags.joinToString(", ")
        s.language == null -> s.path.substringAfterLast('/').substringBeforeLast('.')
        else -> "Torrent"
    }
}
