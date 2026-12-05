package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentHit
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.library.parseVideoName
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min

/** What a torrent holds for a show: a whole season, several seasons, or one episode. */
enum class ReleaseKind { Season, Seasons, Episode }

/**
 * Reads torrent search results for movies and episodes: which fit, in the order to try them,
 * and which file plays what. Quality prefers 1080p and takes 720p and 2160p; nothing lower.
 */
object VideoReleases {
    /** A result worth trying and how well it scored. */
    data class Ranked(val hit: TorrentHit, val kind: ReleaseKind?, val score: Double)

    /** The results that are [title] from [year], best first. */
    fun movies(hits: List<TorrentHit>, title: String, originalTitle: String?, year: Int?, runtimeMin: Int? = null): List<Ranked> =
        hits.filter { plausible(it.sizeBytes, minBytes(runtimeMin, MOVIE_FLOOR)) }.mapNotNull { hit ->
            val text = clean(hit.title)
            if (rejected(text)) return@mapNotNull null
            val name = parseVideoName(text)
            if (name.isEpisode) return@mapNotNull null
            val fit = listOfNotNull(title, originalTitle).maxOf { fit(it, name.title) }
            val found = name.year
            val yearScore = when {
                year == null || found == null -> -1.0
                found == year -> 2.0
                abs(found - year) == 1 -> 0.0
                else -> return@mapNotNull null
            }
            // A title only holding the other, as "Alien" in "Aliens", needs the exact year.
            if (fit == 0 || (fit == 1 && name.year != year)) return@mapNotNull null
            val quality = quality(name.resolution) ?: return@mapNotNull null
            Ranked(hit, null, quality + yearScore + seeds(hit) + size(hit.sizeBytes))
        }.let(::order)

    /** Results holding the episode: season packs, then multi-season packs, then the episode alone. */
    fun episodes(hits: List<TorrentHit>, show: String, showYear: Int?, season: Int, episode: Int): List<Ranked> =
        hits.mapNotNull { hit ->
            val text = clean(hit.title)
            if (rejected(text)) return@mapNotNull null
            val kind = kindOf(text, show, showYear, season, episode) ?: return@mapNotNull null
            if (kind == ReleaseKind.Episode && !plausible(hit.sizeBytes, EPISODE_FLOOR)) return@mapNotNull null
            val quality = quality(parseVideoName(text).resolution) ?: return@mapNotNull null
            Ranked(hit, kind, quality + seeds(hit) + size(hit.sizeBytes, kind))
        }.sortedWith(compareByDescending<Ranked> { alive(it.hit) }.thenBy { it.kind }.thenByDescending { it.score })

    /** What [title] holds of [show]'s [season], or null when it isn't that show or season. */
    fun kindOf(title: String, show: String, showYear: Int?, season: Int, episode: Int? = null): ReleaseKind? {
        val text = clean(title)
        val name = parseVideoName(text)
        if (name.isEpisode) {
            val first = name.episode
            val last = DOUBLE.find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { first != null && it in first + 1..first + 3 } ?: first
            val same = name.season == season && (episode == null || (first != null && last != null && episode in first..last))
            val sameYear = name.year.let { y -> y == null || showYear == null || abs(y - showYear) <= 1 }
            return ReleaseKind.Episode.takeIf { same && sameYear && showFits(name.title, show, showYear) }
        }
        RANGE.find(text)?.let { m ->
            val from = m.groupValues[1].ifEmpty { m.groupValues[3] }.toInt()
            val to = m.groupValues[2].ifEmpty { m.groupValues[4] }.toInt()
            val head = text.substring(0, m.range.first)
            return ReleaseKind.Seasons.takeIf { season in from..to && showFits(head, show, showYear) }
        }
        SEASON.find(text)?.let { m ->
            val number = m.groupValues[1].ifEmpty { m.groupValues[2] }.toInt()
            val head = text.substring(0, m.range.first)
            return ReleaseKind.Season.takeIf { number == season && showFits(head, show, showYear) }
        }
        COMPLETE.find(text)?.let { m ->
            return ReleaseKind.Seasons.takeIf { showFits(text.substring(0, m.range.first), show, showYear) }
        }
        return null
    }

    /** Each of [season]'s episodes in [info] by number, from `S01E02`, `1x02` or `Season 1/02.mkv` names. */
    fun episodeFiles(info: TorrentInfo, season: Int): Map<Int, Int> {
        val found = mutableMapOf<Int, TorrentFileInfo>()
        for (file in videoFiles(info)) {
            // The torrent's name is the top folder: a pack named "Show.S01" numbers bare files.
            val name = parseVideoName("${info.name}/${file.path}")
            val first = name.episode ?: continue
            if (name.season != season) continue
            // A double episode such as S01E01E02 plays both numbers from the start of one file.
            val second = DOUBLE.find(file.path.substringAfterLast('/'))?.groupValues?.get(1)?.toIntOrNull()
            val last = second?.takeIf { it in first + 1..first + 3 } ?: first
            for (number in first..last) {
                val have = found[number]
                if (have == null || file.sizeBytes > have.sizeBytes) found[number] = file
            }
        }
        return found.mapValues { it.value.index }
    }

    /** The largest file named as [title], else the largest if the rest are extras; null for an anthology. */
    fun movieFile(info: TorrentInfo, title: String? = null, year: Int? = null, runtimeMin: Int? = null): Int? {
        val floor = minBytes(runtimeMin, MOVIE_FLOOR)
        val files = videoFiles(info).filter { it.sizeBytes >= floor }.sortedByDescending { it.sizeBytes }
        if (files.size <= 1 || title == null) return files.firstOrNull()?.index
        val named = files.map { f ->
            val name = parseVideoName(clean(f.path.substringAfterLast('/').substringBeforeLast('.')))
            val found = name.year
            f to if (year == null || found == null || abs(found - year) <= 1) fit(title, name.title) else 0
        }.filter { it.second > 0 }.maxByOrNull { it.second }
        if (named != null) return named.first.index
        // Extras run far shorter than the feature; similar sizes mean an anthology.
        return files[0].index.takeIf { files[0].sizeBytes >= 2 * files[1].sizeBytes }
    }

    /** One episode in a torrent sold as that episode: by name, else a lone file named as no other episode. */
    fun episodeFile(info: TorrentInfo, season: Int, episode: Int): Int? {
        episodeFiles(info, season)[episode]?.let { return it }
        val lone = videoFiles(info).singleOrNull() ?: return null
        val name = parseVideoName(lone.path)
        return lone.index.takeIf { name.season == null && name.episode == null }
    }

    private fun videoFiles(info: TorrentInfo) = info.files.filter { f -> f.video && f.sizeBytes >= FILE_FLOOR && SAMPLE.find(f.path) == null }

    // A clip or trailer passes every name check; only its size gives it away.
    private fun plausible(bytes: Long?, floor: Long) = bytes == null || bytes >= floor

    // About 3 MB a minute is the least a 720p or 1080p encode takes.
    private fun minBytes(runtimeMin: Int?, fallback: Long) = runtimeMin?.takeIf { it > 0 }?.let { it * 3L * MB } ?: fallback

    private const val MB = 1_000_000L
    private const val MOVIE_FLOOR = 300 * MB
    private const val EPISODE_FLOOR = 100 * MB
    private const val FILE_FLOOR = 50 * MB

    private fun order(ranked: List<Ranked>): List<Ranked> =
        ranked.sortedWith(compareByDescending<Ranked> { alive(it.hit) }.thenByDescending { it.score })

    private fun alive(hit: TorrentHit) = (hit.seeders ?: 0) > 0 || hit.webSeed

    // Seeders matter more than a step of quality: 720p with 500 seeders starts sooner than 1080p with 2.
    private fun quality(resolution: Int?): Double? = when (resolution) {
        1080 -> 6.0
        720 -> 3.0
        2160 -> 2.0
        null -> 1.0
        else -> null
    }

    private fun seeds(hit: TorrentHit): Double = if (hit.webSeed) 6.0 else min(10.0, ln((hit.seeders ?: 0) + 1.0) / ln(2.0))

    // Remuxes stream slowly and fill the cache; a pack is allowed more for its many files.
    private fun size(bytes: Long?, kind: ReleaseKind? = null): Double {
        val gb = (bytes ?: return 0.0) / 1e9
        val limit = when (kind) {
            ReleaseKind.Season -> 60.0
            ReleaseKind.Seasons -> 200.0
            else -> 20.0
        }
        if (gb > limit) return -6.0
        // One file must fit the 5 GB default cache to play offline later; a 2 GB 1080p also starts sooner.
        val roomy = if (kind == ReleaseKind.Episode) 3.0 else 4.0
        return when {
            kind == ReleaseKind.Season || kind == ReleaseKind.Seasons -> 0.0
            gb > 2 * roomy -> -4.0
            gb > roomy -> -2.0
            else -> 0.0
        }
    }

    /** 2 when the titles are the same, ignoring case and punctuation; 1 when one holds the other; else 0. */
    private fun fit(wanted: String, found: String): Int {
        val a = norm(wanted)
        val b = norm(found)
        return when {
            a.isEmpty() || b.isEmpty() -> 0
            a == b -> 2
            a.length >= 4 && b.length >= 4 && (a in b || b in a) -> 1
            else -> 0
        }
    }

    // A show's name may carry its year, as "Doctor Who 2005", to tell remakes apart.
    private fun showFits(head: String, show: String, year: Int?): Boolean {
        val found = norm(head.replace(BRACKETED, " "))
        val wanted = norm(show)
        if (found.isEmpty() || wanted.isEmpty()) return false
        val withoutYear = YEAR_AT_END.replace(found, "")
        return found == wanted || withoutYear == wanted || (year != null && found == wanted + year)
    }

    private fun rejected(text: String) = BAD.find(text) != null

    // Release names drop accents: "Amélie" is released as "Amelie".
    private fun norm(text: String) = VideoMatcher.normalized(text.lowercase().map { c -> FOLD[c] ?: c }.joinToString(""))

    private val FOLD: Map<Char, Char> = listOf(
        "àáâãäåāăą" to 'a', "çćč" to 'c', "èéêëēėęě" to 'e', "ìíîïī" to 'i', "ñń" to 'n',
        "òóôõöøō" to 'o', "ùúûüūů" to 'u', "ýÿ" to 'y', "śš" to 's', "źżž" to 'z', "ł" to 'l', "ř" to 'r',
    ).flatMap { (from, to) -> from.map { it to to } }.toMap()

    // Release names separate words with dots or underscores; a slash would read as a folder.
    private fun clean(title: String) = title.replace('/', ' ').replace('_', ' ')
        .replace(Regex("(?<=[a-zA-Z0-9])\\.(?=[a-zA-Z0-9])"), " ")
        .replace(Regex("\\s+"), " ").trim()

    private val RANGE = Regex("(?i)(?<![a-z0-9])(?:s(\\d{1,2}) ?(?:-|to) ?s?(\\d{1,2})|seasons? ?(\\d{1,2}) ?(?:-|to) ?(\\d{1,2}))(?![0-9])")
    private val SEASON = Regex("(?i)(?<![a-z0-9])(?:s(\\d{1,2})|season ?(\\d{1,2}))(?![0-9]|e\\d)")
    private val COMPLETE = Regex("(?i)(?<![a-z0-9])complete(?: series)?(?![a-z0-9])")
    private val BAD = Regex("(?i)(?<![a-z0-9])(cam|camrip|hdcam|ts|hdts|telesync|tc|telecine|scr|screener|dvdscr|trailers?|teasers?|promo|featurettes?)(?![a-z0-9])")
    private val DOUBLE = Regex("(?i)s\\d{1,2}[ ._-]?e\\d{1,3}[ ._-]?-?[ ._-]?e(\\d{1,3})(?![0-9])")
    private val SAMPLE = Regex("(?i)(?<![a-z0-9])sample(?![a-z0-9])")
    private val BRACKETED = Regex("[\\[(][^\\])]*[\\])]")
    private val YEAR_AT_END = Regex("(19|20)\\d\\d$")
}
