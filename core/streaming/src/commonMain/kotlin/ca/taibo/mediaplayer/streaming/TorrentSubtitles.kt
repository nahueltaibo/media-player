package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.engine.TorrentSubtitle
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.playback.StreamSubtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * Serves the subtitle files a video's torrent holds for it, such as `Subs/2_English.srt`, so the
 * player can list them. A video in the user's own folders keeps to the subtitles beside it.
 */
class TorrentSubtitles(
    private val library: MediaLibrary,
    private val streaming: Streaming,
    private val sources: SourceResolver,
    private val log: (String) -> Unit = {},
) {
    /** The video's torrent subtitles that downloaded within [timeoutSecs] each; empty when it has none. */
    suspend fun forVideo(id: MediaId, timeoutSecs: Int = DOWNLOAD_TIMEOUT_SECS): List<StreamSubtitle> = withContext(Dispatchers.IO) {
        val stored = library.sources(id).map { it.source }
        if (stored.any { it is MediaSource.UserFile }) return@withContext emptyList()
        val torrent = stored.firstNotNullOfOrNull { it as? MediaSource.TorrentFile } ?: return@withContext emptyList()
        val files = try {
            // A cached video plays without its torrent; adding it back only for subtitles isn't worth the traffic.
            if (streaming.added(torrent.infoHash) == null && sources.playable(id) !is Playable.Stream) return@withContext emptyList()
            sources.ensureAdded(torrent.infoHash)
            streaming.subtitles(torrent.infoHash, torrent.fileIndex)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("No subtitle list for $id: ${e.message}")
            return@withContext emptyList()
        }
        val request = Random.nextLong()
        try {
            coroutineScope { fetch(torrent.infoHash, files, timeoutSecs, request) }
        } finally {
            streaming.cancelSubtitles(request)
        }
    }

    private suspend fun fetch(hash: String, files: List<TorrentSubtitle>, timeoutSecs: Int, request: Long) =
        coroutineScope {
            files.map { s ->
                async {
                    try {
                        val served = streaming.subtitleUrl(hash, s.index, timeoutSecs, request)
                        streamSubtitle(s, served.url, served.vtt)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("Subtitle ${s.path} didn't load: ${e.message}")
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }

    companion object {
        /** Subtitle files are small, but they queue behind the playhead's pieces. */
        const val DOWNLOAD_TIMEOUT_SECS = 90
    }
}

/** The player's view of torrent subtitle [s], served at [url]. */
fun streamSubtitle(s: TorrentSubtitle, url: String, vtt: Boolean) =
    StreamSubtitle(url, "torrent:${s.path}", s.language, torrentSubtitleLabel(s), s.forced, vtt)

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
