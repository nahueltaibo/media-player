package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.engine.EpisodeDetail
import ca.taibo.mediaplayer.engine.VideoCatalog
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.playback.episodeAfter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * The episode after the one playing: from the library for a show on the device, from TMDB's
 * seasons for a streamed one. A season's last episode leads to the next season's first.
 */
class NextEpisodes(
    private val library: MediaLibrary,
    /** Null while there is no TMDB key. */
    private val catalog: () -> VideoCatalog? = { null },
    /** Null where nothing streams: only the library's episodes follow then. */
    private val resolver: VideoResolver? = null,
    private val now: () -> Long = { 0 },
    /** Fetches the start of a streamed next episode; null where nothing streams. */
    private val follower: StreamFollower? = null,
) {
    /** Null after a show's last episode. Blocks on the database and TMDB, so call it off the main thread. */
    suspend fun after(current: Episode): Episode? {
        episodeAfter(library.episodesOf(current.showId).first(), current)?.let { return it }
        val t = TmdbIds.targetOf(current.id) ?: return null
        if (resolver?.streams != true) return null
        val show = t.tmdbId ?: return null
        val tmdb = catalog() ?: return null
        return try {
            fromCatalog(tmdb, show, t.season ?: return null, t.episode ?: return null, current.showTitle)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** Finds [next] a source when it streams and has none yet, searching if needed. True when it can play. */
    suspend fun prepare(next: Episode): Boolean {
        val target = TmdbIds.targetOf(next.id) ?: return true
        val found = resolver?.resolve(target)
        return found == VideoAvailability.ReadyToStream || found == VideoAvailability.Downloaded
    }

    /** Readies [next] while the current episode ends: finds its source, then fetches its start. False when it can't play. */
    suspend fun prefetch(next: Episode): Boolean {
        if (!prepare(next)) return false
        follower?.prefetch(next.id)
        return true
    }

    private fun fromCatalog(tmdb: VideoCatalog, show: Long, season: Int, number: Int, showTitle: String?): Episode? {
        val today = now() / DAY_MS
        // TMDB lists episodes before they air; those have nothing to stream yet.
        fun aired(d: EpisodeDetail) = d.airDate?.let(::epochDay)?.let { it <= today } == true
        fun item(d: EpisodeDetail) = TmdbIds.episodeItem(
            show, showTitle ?: tmdb.show(show).title, d.season, d.number, d.title, d.runtimeMin, d.overview, d.stillUrl,
        )
        tmdb.season(show, season).episodes.filter { it.number > number && aired(it) }.minByOrNull { it.number }?.let { return item(it) }
        if (season == 0) return null
        val later = tmdb.show(show).seasons.filter { it.number > season && it.episodeCount > 0 }.minByOrNull { it.number } ?: return null
        return tmdb.season(show, later.number).episodes.filter(::aired).minByOrNull { it.number }?.let(::item)
    }

    private companion object {
        const val DAY_MS = 86_400_000L
    }
}

/** Days since 1970-01-01 for a `YYYY-MM-DD` date, as TMDB gives air dates; null for anything else. */
internal fun epochDay(date: String): Long? {
    val p = date.split('-')
    if (p.size != 3) return null
    val y = p[0].toIntOrNull() ?: return null
    val m = p[1].toIntOrNull()?.takeIf { it in 1..12 } ?: return null
    val d = p[2].toIntOrNull()?.takeIf { it in 1..31 } ?: return null
    // Howard Hinnant's days-from-civil, for years from 0 on.
    val yy = if (m <= 2) y - 1 else y
    if (yy < 0) return null
    val era = yy / 400
    val yoe = yy - era * 400
    val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + d - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146_097L + doe - 719_468
}
