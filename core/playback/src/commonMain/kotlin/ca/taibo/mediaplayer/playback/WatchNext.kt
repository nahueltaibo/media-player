package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId

/** What a show's Play button starts: [episode] from [startMs], which is above zero when resuming. */
data class NextEpisode(val episode: Episode, val startMs: Long) {
    val resumes: Boolean get() = startMs > 0

    /** "Resume S1:E3" or "Play S1:E4". */
    val label: String get() = "${if (resumes) "Resume" else "Play"} ${episode.code()}"
}

/**
 * The episode to play next, as Netflix picks it: the unfinished one watched last, else the first
 * unwatched one after the last watched, else the first unwatched, else the first.
 */
fun nextToWatch(episodes: List<Episode>, progress: Map<MediaId, PlaybackProgress>): NextEpisode? {
    if (episodes.isEmpty()) return null
    // Specials (season 0) go last, so they play only once no regular episode is left unwatched.
    val ordered = episodes.sortedWith(compareBy({ if (it.seasonNumber == 0) Int.MAX_VALUE else it.seasonNumber }, { it.episodeNumber }))
    ordered.filter { VideoProgress.resumePoint(progress[it.id]) != null }
        .maxByOrNull { progress.getValue(it.id).updatedAtMs }
        ?.let { return NextEpisode(it, progress.getValue(it.id).positionMs) }
    fun watched(e: Episode) = progress[e.id]?.played == true
    val lastWatched = ordered.indices.filter { watched(ordered[it]) }.maxByOrNull { progress.getValue(ordered[it].id).updatedAtMs }
    val unwatched = ordered.filter { !watched(it) }
    val candidates = unwatched.filter { it.seasonNumber > 0 }.ifEmpty { unwatched }.toSet()
    val after = lastWatched?.let { i -> ordered.drop(i + 1).firstOrNull { it in candidates } }
    return NextEpisode(after ?: ordered.firstOrNull { it in candidates } ?: ordered.first(), 0)
}

/**
 * The episode after [current] in [episodes], crossing into the next season. Specials (season 0)
 * lead only to other specials, and regular seasons never lead into them.
 */
fun episodeAfter(episodes: List<Episode>, current: Episode): Episode? =
    episodes.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
        .filter { (it.seasonNumber == 0) == (current.seasonNumber == 0) }
        .firstOrNull { it.seasonNumber > current.seasonNumber || (it.seasonNumber == current.seasonNumber && it.episodeNumber > current.episodeNumber) }

/** Episode numbers missing from 1 to the highest in [numbers], as "E3" or "E5–E7" ranges. */
fun missingEpisodes(numbers: Collection<Int>): List<String> {
    val have = numbers.toSet()
    val max = have.maxOrNull() ?: return emptyList()
    val gaps = (1..max).filter { it !in have }
    val ranges = mutableListOf<IntRange>()
    for (n in gaps) {
        val last = ranges.lastOrNull()
        if (last != null && last.last == n - 1) ranges[ranges.size - 1] = last.first..n else ranges += n..n
    }
    return ranges.map { if (it.first == it.last) "E${it.first}" else "E${it.first}–E${it.last}" }
}

/** "S1:E3". */
fun Episode.code(): String = "S$seasonNumber:E$episodeNumber"

/** "12 min left", or null without a known length. */
fun timeLeft(positionMs: Long, durationMs: Long?): String? {
    if (durationMs == null || durationMs <= 0) return null
    val minutes = ((durationMs - positionMs).coerceAtLeast(0) + 59_999) / 60_000
    return if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min left" else "$minutes min left"
}

/** "2 h 16 min", "48 min", or "40 s" under a minute. */
fun runtime(ms: Long): String {
    if (ms < 60_000) return "${(ms + 500) / 1000} s"
    val minutes = (ms + 30_000) / 60_000
    return if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min" else "$minutes min"
}
