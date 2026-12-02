package ca.taibo.mediaplayer.library

/**
 * What a video's path says about it. [season] and [episode] are set for an episode; [title] is
 * then the show's. [resolution] is a line count such as 1080, and [codec] a short name such as
 * `hevc`.
 */
data class VideoName(
    val title: String,
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val episodeTitle: String? = null,
    val resolution: Int? = null,
    val hdr: Boolean = false,
    val codec: String? = null,
) {
    val isEpisode: Boolean get() = season != null && episode != null
}

/**
 * Parses a video's [path], folders first and the file name last, separated by `/`. Folders
 * name the show when the file doesn't, as in `Show/Season 1/01.mkv`.
 */
fun parseVideoName(path: String): VideoName {
    val parts = path.split('/', '\\').filter { it.isNotBlank() }
    val file = parts.lastOrNull()?.let(::stripExtension).orEmpty()
    val folders = parts.dropLast(1)
    val name = normalize(file)
    val quality = (listOf(name) + folders.reversed().map(::normalize)).map(::qualityOf).reduce(Quality::orElse)

    episodeMarker(name)?.let { m ->
        val before = name.substring(0, m.start)
        val (showTitle, year) = titleAndYear(before)
        val after = name.substring(m.end)
        val folder = showFromFolders(folders)
        // Sonarr names the folder "Show (Year)"; a file naming the same show without a year takes the folder's.
        val show = when {
            showTitle == null -> folder
            year == null && folder?.year != null && sameTitle(folder.title, showTitle) -> TitleYear(showTitle, folder.year)
            else -> TitleYear(showTitle, year)
        }
        return VideoName(
            show?.title ?: UNKNOWN_SHOW, show?.year, m.season, m.episode, episodeTitle(after),
            quality.resolution, quality.hdr, quality.codec,
        )
    }

    val seasonFolder = folders.lastOrNull()?.let { seasonOf(normalize(it)) }
    val bareEpisode = BARE_EPISODE.find(name)
    if (seasonFolder != null && bareEpisode != null) {
        val show = showFromFolders(folders)
        val after = name.substring(bareEpisode.range.last + 1)
        return VideoName(
            show?.title ?: UNKNOWN_SHOW, show?.year, seasonFolder, bareEpisode.groupValues[1].toInt(), episodeTitle(after),
            quality.resolution, quality.hdr, quality.codec,
        )
    }

    val (title, year) = titleAndYear(name)
    // Radarr names the folder "Title (Year)"; a file without a year takes the folder's.
    val folder = folders.lastOrNull()?.let { titleAndYear(normalize(it)) }
    val movie = when {
        title == null -> folder?.first?.let { TitleYear(it, folder.second) }
        year == null && folder?.second != null && folder.first.equals(title, ignoreCase = true) -> TitleYear(title, folder.second)
        else -> TitleYear(title, year)
    }
    return VideoName(movie?.title ?: file, movie?.year, resolution = quality.resolution, hdr = quality.hdr, codec = quality.codec)
}

private const val UNKNOWN_SHOW = "Unknown show"

private fun stripExtension(name: String): String {
    val ext = name.substringAfterLast('.', "")
    return if (ext.lowercase() in videoExtensions) name.substringBeforeLast('.') else name
}

// Dots and underscores separate words in release names; a name with spaces keeps its dots, as in "Mr. Robot".
private fun normalize(name: String): String {
    val spaced = if (' ' in name) name.replace('_', ' ') else name.replace('.', ' ').replace('_', ' ')
    return spaced.replace(Regex("\\s+"), " ").trim()
}

private data class Marker(val start: Int, val end: Int, val season: Int, val episode: Int)

private fun episodeMarker(name: String): Marker? {
    SXXEXX.find(name)?.let { return Marker(it.range.first, it.range.last + 1, it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
    NXNN.find(name)?.let { return Marker(it.range.first, it.range.last + 1, it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
    SEASON_EPISODE.find(name)?.let { return Marker(it.range.first, it.range.last + 1, it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
    // Fansub releases: "[Group] Show - 05 [1080p]" is the first season's fifth episode.
    ANIME.find(name)?.let { val g = it.groups[2]!!; return Marker(g.range.first, it.range.last + 1, 1, g.value.toInt()) }
    return null
}

private val SXXEXX = Regex("(?i)(?<![a-z0-9])s(\\d{1,2})[ ._-]?e(\\d{1,3})(?![0-9])")
private val NXNN = Regex("(?<![0-9a-zA-Z])(\\d{1,2})x(\\d{2,3})(?![0-9])")
private val SEASON_EPISODE = Regex("(?i)\\bseason ?(\\d{1,2})[ ,._-]*episode ?(\\d{1,3})\\b")
private val ANIME = Regex("^\\[[^\\]]+\\] ?(.+?) - (\\d{1,3})(?:v\\d)?(?![0-9])")
private val BARE_EPISODE = Regex("(?i)^(?:e|ep|episode ?)?(\\d{1,3})(?![0-9])")
private val SEASON_FOLDER = Regex("(?i)^(?:season|series|staffel|temporada|saison) ?(\\d{1,2})$")
private val SEASON_IN_NAME = Regex("(?i)(?<![a-z0-9])(?:s(\\d{1,2})|season ?(\\d{1,2}))(?![a-z0-9])")
private val SPECIALS = Regex("(?i)^specials?$")

private fun seasonOf(folder: String): Int? {
    if (SPECIALS.matches(folder)) return 0
    SEASON_FOLDER.find(folder)?.let { return it.groupValues[1].toInt() }
    return SEASON_IN_NAME.find(folder)?.let { (it.groupValues[1].ifEmpty { it.groupValues[2] }).toInt() }
}

private data class TitleYear(val title: String, val year: Int?)

private fun sameTitle(a: String, b: String) = a.lowercase().filter(Char::isLetterOrDigit) == b.lowercase().filter(Char::isLetterOrDigit)

// The nearest folder that isn't a bare season folder names the show; a season pack's folder
// such as "Show.S01.1080p" names it before its season tag.
private fun showFromFolders(folders: List<String>): TitleYear? {
    for (raw in folders.reversed()) {
        val folder = normalize(raw)
        if (SPECIALS.matches(folder) || SEASON_FOLDER.matches(folder)) continue
        val cut = SEASON_IN_NAME.find(folder)?.range?.first ?: folder.length
        val (title, year) = titleAndYear(folder.substring(0, cut))
        if (title != null) return TitleYear(title, year)
    }
    return null
}

// Up to 2039, so "Blade Runner 2049" keeps its number.
private val YEAR = Regex("(?<![0-9])(19\\d{2}|20[0-3]\\d)(?![0-9])")

private fun tagRegex(tags: List<String>) = Regex("(?i)(?<![a-z0-9])(" + tags.joinToString("|") + ")(?![a-z0-9])")

// Tags that end a title. Words that also appear in titles, such as "web" or "cam", only count
// toward quality.
private val strongTags = listOf(
    "2160p", "1080p", "1080i", "720p", "576p", "480p", "360p", "4k", "uhd",
    "blu-?ray", "bdrip", "brrip", "bdremux", "remux", "web-?dl", "web-?rip", "hdtv", "dvdrip", "dvd-?r", "hdrip",
    "x ?26[45]", "h ?\\.?26[45]", "hevc", "av1", "xvid", "divx", "10-?bit", "hdr10\\+?", "hdr",
)
private val TAG = tagRegex(strongTags)
private val ANY_TAG = tagRegex(
    strongTags + listOf("web", "dvd", "avc", "vp9", "mpeg-?2", "dv", "dovi", "dolby vision", "hlg", "ac3", "dts", "truehd", "atmos"),
)

// The title runs to the first release tag; a year just before it is the year, not the title.
private fun titleAndYear(text: String): Pair<String?, Int?> {
    val clean = text.replace(Regex("^\\[[^\\]]*\\]\\s*"), "")
    val tagAt = TAG.find(clean)?.range?.first ?: clean.length
    val head = clean.substring(0, tagAt)
    val year = YEAR.findAll(head).lastOrNull { it.range.first > 0 && head.substring(0, it.range.first).any(Char::isLetterOrDigit) }
    val titleEnd = year?.range?.first ?: head.length
    val title = tidy(head.substring(0, titleEnd))
    return (title.ifEmpty { null }) to year?.value?.toInt()
}

private fun episodeTitle(after: String): String? {
    val rest = after.replace(Regex("^(?i)(?:[ ._-]*e\\d{1,3})+"), "")
    val tagAt = TAG.find(rest)?.range?.first ?: rest.length
    return tidy(rest.substring(0, tagAt).replace(Regex("[\\[(][^\\])]*[\\])]"), "")).ifEmpty { null }
}

private fun tidy(text: String) = text.replace(Regex("[\\[\\](){}]"), " ").replace(Regex("\\s+"), " ")
    .trim { it.isWhitespace() || it == '-' || it == '.' || it == ',' || it == ':' }

private data class Quality(val resolution: Int?, val hdr: Boolean, val codec: String?) {
    fun orElse(other: Quality) = Quality(resolution ?: other.resolution, hdr || other.hdr, codec ?: other.codec)
}

private fun qualityOf(name: String): Quality {
    val tags = ANY_TAG.findAll(name).map { it.value.lowercase().replace(" ", "").replace(".", "") }.toList()
    val resolution = tags.firstNotNullOfOrNull {
        when (it) {
            "2160p", "4k", "uhd" -> 2160
            "1080p", "1080i" -> 1080
            "720p" -> 720
            "576p" -> 576
            "480p" -> 480
            "360p" -> 360
            else -> null
        }
    }
    val hdr = tags.any { it.startsWith("hdr") || it == "dv" || it == "dovi" || it == "dolbyvision" || it == "hlg" }
    val codec = tags.firstNotNullOfOrNull {
        when {
            it == "x265" || it == "h265" || it == "hevc" -> "hevc"
            it == "x264" || it == "h264" || it == "avc" -> "h264"
            it == "av1" -> "av1"
            it == "vp9" -> "vp9"
            it == "xvid" -> "xvid"
            it == "divx" -> "divx"
            it.startsWith("mpeg") -> "mpeg2"
            else -> null
        }
    }
    return Quality(resolution, hdr, codec)
}
