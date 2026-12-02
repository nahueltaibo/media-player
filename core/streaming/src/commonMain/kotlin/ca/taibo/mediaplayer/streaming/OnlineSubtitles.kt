package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.SubtitleHit
import ca.taibo.mediaplayer.engine.SubtitleQuery
import ca.taibo.mediaplayer.engine.SubtitleQuotaException
import ca.taibo.mediaplayer.engine.SubtitleSearch
import ca.taibo.mediaplayer.engine.VideoCatalog
import ca.taibo.mediaplayer.engine.VideoKind
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Show
import kotlin.concurrent.Volatile
import kotlin.jvm.Synchronized

/** A file's size with its first and last 64 KiB, which the OpenSubtitles hash is made from. */
class FileSample(val size: Long, val head: ByteArray, val tail: ByteArray)

/** A subtitle saved for a video, and how many downloads today's quota has left. */
data class DownloadedSubtitle(val path: String, val language: String, val remaining: Int)

/**
 * "Search online…" in the player: subtitles from OpenSubtitles for a movie or an episode, saved
 * under [dir] and added to its sources, so they play again offline. Calls block on the network.
 */
class OnlineSubtitles(
    private val library: MediaLibrary,
    private val key: String,
    private val open: (String) -> SubtitleSearch,
    private val languages: SubtitleLanguages,
    /** The TMDB catalog, for IMDb ids; null without a key. */
    private val tmdb: () -> VideoCatalog?,
    /** Reads a video file's size and ends; null when it can't, as for a stream. */
    private val sample: (String) -> FileSample?,
    private val hash: (FileSample) -> String?,
    private val dir: String,
    private val now: () -> Long,
    /** Debug builds can make every download act as if the quota were out, for testing. */
    private val forceQuotaOut: () -> Boolean = { false },
) {
    private var client: SubtitleSearch? = null

    /** False without a key, which leaves "Search online…" out. */
    val available: Boolean get() = key.isNotBlank()

    /** What the last download said about the quota, once it ran out; null while there are downloads left. */
    @Volatile
    var quotaOut: String? = null
        private set

    /**
     * Subtitles for [item] in the preferred languages, those made for this very file first.
     * Throws [CatalogException] saying why when OpenSubtitles doesn't answer or refuses the key.
     */
    fun search(item: Playable): List<SubtitleHit> = client().search(queryFor(item))

    /**
     * Downloads [hit] for [item] and keeps it as one of its subtitles. Throws
     * [SubtitleQuotaException] when today's downloads are used up, [CatalogException] otherwise.
     */
    fun download(item: Playable, hit: SubtitleHit): DownloadedSubtitle {
        if (forceQuotaOut()) throw quota(SubtitleQuotaException(TESTING_QUOTA, null))
        // The language comes from OpenSubtitles, so it is checked before it names a file.
        val language = hit.language.takeIf(LANGUAGE::matches) ?: "und"
        val path = "$dir/${folderOf(item.id.value)}/${hit.fileId.coerceAtLeast(0)}.$language.srt"
        val done = try {
            client().download(hit.fileId, path)
        } catch (e: SubtitleQuotaException) {
            throw quota(e)
        }
        library.addSource(item.id, StoredSource(MediaSource.Subtitle(path, language, online = true), null, false, now()))
        quotaOut = if (done.remaining <= 0) {
            "That was today's last subtitle download." + (done.resetTime?.let { " More in $it." } ?: "")
        } else {
            null
        }
        return DownloadedSubtitle(path, language, done.remaining)
    }

    private fun quota(e: SubtitleQuotaException): SubtitleQuotaException = e.also { quotaOut = it.message }

    @Synchronized
    private fun client(): SubtitleSearch {
        client?.let { return it }
        if (!available) throw CatalogException("Online subtitles are off in this build.")
        return open(key).also { client = it }
    }

    private fun queryFor(item: Playable): SubtitleQuery {
        val file = library.sources(item.id).firstNotNullOfOrNull { it.source as? MediaSource.UserFile }
        val fileHash = file?.let { runCatching { sample(it.path) }.getOrNull() }?.let(hash)
        val wanted = languages.get()
        return when (item) {
            is Movie -> SubtitleQuery(
                fileHash, imdbOf(VideoKind.Movie, item.tmdbId), title = item.title, year = item.year, languages = wanted,
            )
            is Episode -> {
                val show = library.item(item.showId) as? Show
                SubtitleQuery(
                    fileHash, imdbOf(VideoKind.Show, show?.tmdbId), item.seasonNumber, item.episodeNumber,
                    title = item.showTitle ?: show?.title, languages = wanted,
                )
            }
            else -> SubtitleQuery(fileHash, title = item.title, languages = wanted)
        }
    }

    // TMDB keeps answers on disk, so this costs nothing the second time, and a miss only skips a step.
    private fun imdbOf(kind: VideoKind, tmdbId: Long?): String? {
        val id = tmdbId ?: return null
        return runCatching { tmdb()?.externalIds(kind, id)?.imdbId }.getOrNull()
    }

    private companion object {
        val LANGUAGE = Regex("[a-z]{2,3}(-[a-z]{2,4})?")
        const val TESTING_QUOTA = "Today's subtitle downloads are used up. Try again tomorrow."

        /** A stable folder name per video, since ids hold characters paths can't. */
        fun folderOf(id: String): String {
            var h = -0x340d631b7bdddcdbL
            id.encodeToByteArray().forEach { b ->
                h = (h xor (b.toLong() and 0xff)) * 0x100000001b3L
            }
            return h.toULong().toString(16).padStart(16, '0')
        }
    }
}
