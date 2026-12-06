package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.SubtitleHit
import ca.taibo.mediaplayer.engine.SubtitleQuery
import ca.taibo.mediaplayer.engine.SubtitleQuotaException
import ca.taibo.mediaplayer.engine.SubtitleSearch
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.engine.VideoCatalog
import ca.taibo.mediaplayer.engine.VideoKind
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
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
    /**
     * Where the video plays from, for its hash: a path, or a loopback stream URL that [sample]
     * reads by range. Defaults to the user's own file.
     */
    private val locate: (MediaId) -> String? = { id ->
        library.sources(id).firstNotNullOfOrNull { (it.source as? MediaSource.UserFile)?.path }
    },
    /** The video's release name, such as a torrent's file path, to rank subtitles made for it first. */
    private val releaseName: (MediaId) -> String? = { null },
    /** Checks and fixes a download's timing against the video's speech; null where the platform can't decode audio. */
    private val timing: SubtitleTimingFixer? = null,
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
    fun search(item: Playable): List<SubtitleHit> {
        val query = queryFor(item)
        val found = client().search(query)
        val release = runCatching { releaseName(item.id) }.getOrNull() ?: return found
        return rankByRelease(found, release, query.languages)
    }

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

    /** Whether [fixTiming] can work here. */
    val checksTiming: Boolean get() = timing != null

    /**
     * Checks the timing of the subtitle at [path] against [item]'s speech, and re-times the file
     * when it's off by a constant shift or a frame-rate mistake. Null when it couldn't check.
     * Takes seconds: the video's audio is decoded the first time.
     */
    suspend fun fixTiming(item: Playable, path: String): TimingFix? = timing?.fix(item.id, path)

    private fun quota(e: SubtitleQuotaException): SubtitleQuotaException = e.also { quotaOut = it.message }

    @Synchronized
    private fun client(): SubtitleSearch {
        client?.let { return it }
        if (!available) throw CatalogException("Online subtitles are off in this build.")
        return open(key).also { client = it }
    }

    private fun queryFor(item: Playable): SubtitleQuery {
        val where = runCatching { locate(item.id) }.getOrNull()
        val fileHash = where?.let { runCatching { sample(it) }.getOrNull() }?.let(hash)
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

/**
 * The name of the release [id] plays from: its torrent's name and the file's path in it, or the
 * user's own file name. Null when it has none, as for an item with no source yet.
 */
fun releaseNameOf(library: MediaLibrary, streaming: Streaming?, id: MediaId): String? {
    val sources = library.sources(id).map { it.source }
    sources.firstNotNullOfOrNull { it as? MediaSource.UserFile }?.let { return it.path }
    val torrent = sources.firstNotNullOfOrNull { it as? MediaSource.TorrentFile } ?: return null
    val file = streaming?.added(torrent.infoHash)?.files?.firstOrNull { it.index == torrent.fileIndex }?.path
    val name = library.torrent(torrent.infoHash)?.name
    return listOfNotNull(name, file).joinToString(" / ").ifEmpty { null }
}

/**
 * [hits] with those made for the same release as [release] (a file or torrent name) ahead of the
 * rest in their language, marked [SubtitleHit.sameRelease]. Hash matches and the preferred
 * [languages] still come first; otherwise OpenSubtitles' order holds.
 */
fun rankByRelease(hits: List<SubtitleHit>, release: String, languages: List<String>): List<SubtitleHit> {
    val mine = releaseTags(release)
    if (mine.isEmpty()) return hits
    fun place(h: SubtitleHit) = languages.indexOf(h.language).let { if (it < 0) languages.size else it }
    val scored = hits.map { h ->
        val theirs = releaseTags(h.release)
        h.copy(sameRelease = sameRelease(mine, theirs)) to releaseScore(mine, theirs)
    }
    return scored.sortedWith(
        compareByDescending<Pair<SubtitleHit, Int>> { it.first.hashMatch }
            .thenBy { place(it.first) }
            .thenBy { it.first.machineTranslated }
            .thenByDescending { it.second },
    ).map { it.first }
}

/**
 * Whether two names look like the same encode: the same group, or, where one names no group, the
 * same source and resolution. Different groups cut differently, so they never count.
 */
internal fun sameRelease(a: Set<String>, b: Set<String>): Boolean {
    fun of(tags: Set<String>, kind: String) = tags.filter { it.startsWith("$kind:") }.toSet()
    val (ga, gb) = of(a, "group") to of(b, "group")
    if (ga.isNotEmpty() && gb.isNotEmpty()) return ga.intersect(gb).isNotEmpty()
    return listOf("source", "res").all { kind -> of(a, kind).let { it.isNotEmpty() && it.intersect(of(b, kind)).isNotEmpty() } }
}

/**
 * What tells one encode of a movie from another: the release group, the source, the resolution
 * and the codec. Titles and years are left out, since every subtitle for the movie shares them.
 */
internal fun releaseTags(name: String): Set<String> {
    val words = name.lowercase()
        .split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
    val tags = mutableSetOf<String>()
    var i = 0
    while (i < words.size) {
        val w = words[i]
        val next = words.getOrNull(i + 1)
        when {
            w == "web" && next == "dl" -> { tags += "source:web"; i++ }
            w in SOURCES -> tags += "source:" + SOURCES.getValue(w)
            RESOLUTION.matches(w) -> tags += "res:" + if (w == "4k") "2160" else w.dropLast(1)
            w in CODECS -> tags += "codec:" + CODECS.getValue(w)
            w in GROUPS -> tags += "group:" + GROUPS.getValue(w)
        }
        i++
    }
    // The last word of a scene name is its group, as in `Transcendence.2014.1080p.BluRay.x264-SPARKS`.
    val group = Regex("-([a-z0-9]{2,15})(?:\\.[a-z0-9]{2,4})?$").find(name.substringAfterLast('/').substringAfterLast('\\').lowercase().trim())
    group?.groupValues?.get(1)?.takeIf { it !in IGNORED_GROUPS && !RESOLUTION.matches(it) && it !in CODECS }?.let {
        tags += "group:" + (GROUPS[it] ?: it)
    }
    return tags
}

/** A group match counts 3, a source 2, a resolution and a codec 1 each. */
internal fun releaseScore(a: Set<String>, b: Set<String>): Int = a.intersect(b).sumOf {
    when (it.substringBefore(':')) {
        "group" -> 3
        "source" -> 2
        else -> 1
    }
}

private val RESOLUTION = Regex("(480|576|720|1080|2160)[pi]|4k")

private val SOURCES = mapOf(
    "bluray" to "bluray", "bdrip" to "bluray", "brrip" to "bluray", "bdremux" to "bluray", "remux" to "bluray",
    "webdl" to "web", "webrip" to "web", "web" to "web",
    "hdrip" to "hdrip", "dvdrip" to "dvd", "dvd" to "dvd", "dvdscr" to "dvd", "hdtv" to "hdtv",
    "cam" to "cam", "hdcam" to "cam", "telesync" to "cam",
)

private val CODECS = mapOf("x264" to "h264", "h264" to "h264", "avc" to "h264", "x265" to "h265", "h265" to "h265", "hevc" to "h265", "xvid" to "xvid")

/** Groups that sign their names in brackets or under more than one name. */
private val GROUPS = mapOf("yts" to "yts", "yify" to "yts", "rarbg" to "rarbg", "etrg" to "etrg", "evo" to "evo", "ganool" to "ganool")

/** Endings that aren't groups. */
private val IGNORED_GROUPS = setOf("dl", "rip", "eng", "en", "sub", "subs", "mp4", "mkv", "avi", "srt")
