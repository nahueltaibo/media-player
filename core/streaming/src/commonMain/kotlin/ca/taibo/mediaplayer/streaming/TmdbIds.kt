package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.engine.MovieDetail
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Playable

/** A movie, or an episode of a show, by TMDB id where known and by library item where there is one. */
data class VideoTarget(
    val tmdbId: Long?,
    val local: Playable?,
    /** For an episode: its season and number. */
    val season: Int? = null,
    val episode: Int? = null,
)

/**
 * Library ids for TMDB movies and episodes that stream with no file in the library. Their
 * sources, progress and cached files key on these, so they need no library item.
 */
object TmdbIds {
    fun movie(id: Long) = MediaId("tmdb:movie:$id")

    fun show(id: Long) = MediaId("tmdb:show:$id")

    /** Holds the season pack found for a season. */
    fun season(show: Long, season: Int) = MediaId("tmdb:season:$show:$season")

    fun episode(show: Long, season: Int, episode: Int) = MediaId("tmdb:episode:$show:$season:$episode")

    fun isVideo(id: MediaId) = targetOf(id) != null

    /** The id a TMDB movie or episode streams under; null without a TMDB id. */
    fun idOf(target: VideoTarget): MediaId? {
        val tmdb = target.tmdbId ?: return null
        val season = target.season
        val episode = target.episode
        return if (season != null && episode != null) episode(tmdb, season, episode) else movie(tmdb)
    }

    /** The movie or episode an id from [movie] or [episode] stands for. */
    fun targetOf(id: MediaId): VideoTarget? {
        val p = id.value.split(':')
        if (p.firstOrNull() != "tmdb") return null
        return when {
            p.size == 3 && p[1] == "movie" -> p[2].toLongOrNull()?.let { VideoTarget(it, null) }
            p.size == 5 && p[1] == "episode" -> {
                val show = p[2].toLongOrNull() ?: return null
                VideoTarget(show, null, p[3].toIntOrNull() ?: return null, p[4].toIntOrNull() ?: return null)
            }
            else -> null
        }
    }

    /** The episode after [id] in its season, for an id from [episode]. */
    fun nextEpisode(id: MediaId): MediaId? {
        val t = targetOf(id) ?: return null
        return episode(t.tmdbId ?: return null, t.season ?: return null, (t.episode ?: return null) + 1)
    }

    fun movieItem(d: MovieDetail) = Movie(
        movie(d.id), d.title, d.year, d.overview, d.runtimeMin?.let { it * 60_000L },
        tmdbId = d.id, posterUrl = d.posterUrl, backdropUrl = d.backdropUrl, cast = d.cast.map { it.name },
    )

    fun episodeItem(show: Long, showTitle: String, season: Int, number: Int, title: String, runtimeMin: Int?, overview: String?, stillUrl: String?) =
        Episode(
            episode(show, season, number), title, show(show), season, number,
            durationMs = runtimeMin?.let { it * 60_000L }, showTitle = showTitle, overview = overview, backdropUrl = stillUrl,
        )
}
