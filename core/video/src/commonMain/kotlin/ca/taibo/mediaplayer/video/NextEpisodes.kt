package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.streaming.StreamFollower
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.engine.EpisodeDetail
import ca.taibo.mediaplayer.engine.VideoCatalog
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.playback.episodeAfter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * The episode after the one playing: from the library for a show on the device, from TMDB's
 * seasons for a streamed one. A season's last episode leads to the next season's first. No call
 * throws: a failure reads as no next episode, or one that can't play.
 */
class NextEpisodes(
    private val library: MediaLibrary,
    /** Today as days since 1970-01-01 in the device's time zone, to skip episodes not aired yet. */
    private val today: () -> Long,
    /** Null while there is no TMDB key. */
    private val catalog: () -> VideoCatalog? = { null },
    /** Null where nothing streams: only the library's episodes follow then. */
    private val resolver: VideoResolver? = null,
    /** Fetches the start of a streamed next episode; null where nothing streams. */
    private val follower: StreamFollower? = null,
    private val log: (String) -> Unit = {},
) {
    /** Null after a show's last episode. Blocks on the database and TMDB, so call it off the main thread. */
    suspend fun after(current: Episode): Episode? = guard("find the episode after ${current.id}", null) {
        val onDevice = library.episodesOf(current.showId).first()
        val local = episodeAfter(onDevice, current)
        val t = TmdbIds.targetOf(current.id) ?: return@guard local
        val show = t.tmdbId
        val tmdb = catalog()
        if (resolver?.streams != true || show == null || tmdb == null) return@guard local
        // TMDB says which episode follows a streamed one; the library's file of it plays over a stream.
        val picked = try {
            fromCatalog(tmdb, show, t.season ?: return@guard local, t.episode ?: return@guard local, current.showTitle)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("TMDB didn't say what follows ${current.id}: ${e.message}")
            return@guard local
        } ?: return@guard null
        onDevice.firstOrNull { it.seasonNumber == picked.seasonNumber && it.episodeNumber == picked.episodeNumber } ?: picked
    }

    /** Finds [next] a source when it streams and has none yet, searching if needed. True when it can play. */
    suspend fun prepare(next: Episode): Boolean = guard("find a source for ${next.id}", false) {
        val target = TmdbIds.targetOf(next.id) ?: return@guard true
        val found = resolver?.resolve(target)
        found == VideoAvailability.ReadyToStream || found == VideoAvailability.Downloaded
    }

    /** Readies [next] while the current episode ends: finds its source, then fetches its start. False when it can't play. */
    suspend fun prefetch(next: Episode): Boolean {
        if (!prepare(next)) return false
        guard("prefetch ${next.id}", false) { follower?.prefetch(next.id) }
        return true
    }

    /** Ends a [prefetch] whose episode won't play, as when the player closes. */
    suspend fun release() {
        guard("end the prefetch", Unit) { follower?.releasePrefetch() }
    }

    private suspend fun <T> guard(what: String, failed: T, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Couldn't $what: ${e.message}")
        failed
    }

    private fun fromCatalog(tmdb: VideoCatalog, show: Long, season: Int, number: Int, showTitle: String?): Episode? {
        val day = today()
        // TMDB lists episodes before they air, with nothing to stream yet; one without a date counts as aired.
        fun aired(d: EpisodeDetail) = d.airDate?.let(::epochDay)?.let { it <= day } ?: true
        val detail by lazy { tmdb.show(show) }
        // Many episodes have no still on TMDB; the show's backdrop stands in.
        fun item(d: EpisodeDetail) = TmdbIds.episodeItem(
            show, showTitle ?: detail.title, d.season, d.number, d.title, d.runtimeMin, d.overview, d.stillUrl ?: detail.backdropUrl,
        )
        tmdb.season(show, season).episodes.filter { it.number > number && aired(it) }.minByOrNull { it.number }?.let { return item(it) }
        if (season == 0) return null
        val later = detail.seasons.filter { it.number > season && it.episodeCount > 0 }.minByOrNull { it.number } ?: return null
        return tmdb.season(show, later.number).episodes.filter(::aired).minByOrNull { it.number }?.let(::item)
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
