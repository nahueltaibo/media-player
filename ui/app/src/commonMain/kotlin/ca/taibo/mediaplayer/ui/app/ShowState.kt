package ca.taibo.mediaplayer.ui.app

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.engine.SeasonDetail
import ca.taibo.mediaplayer.engine.SeasonSummary
import ca.taibo.mediaplayer.engine.ShowDetail
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.playback.NextEpisode
import ca.taibo.mediaplayer.playback.missingEpisodes
import ca.taibo.mediaplayer.playback.nextToWatch
import ca.taibo.mediaplayer.video.EpisodeEntry
import ca.taibo.mediaplayer.video.WatchBrowse
import kotlinx.coroutines.CancellationException

/** What a show's page shows: the library's episodes merged with TMDB's, for the season picked. */
internal class ShowView(
    seasons: List<Int>,
    private val episodes: List<Episode>,
    private val progress: Map<MediaId, PlaybackProgress>,
    private val detail: ShowDetail?,
    picked: Int?,
) {
    /** What Play starts. */
    val next: NextEpisode? = nextToWatch(episodes, progress)

    val numbers: List<Int> = WatchBrowse.seasonNumbers(seasons + episodes.map { it.seasonNumber }, detail)

    /** The season shown: the one picked, else the one Play would start in, else the first regular one. */
    val season: Int? = picked ?: next?.episode?.seasonNumber ?: (numbers.firstOrNull { it > 0 } ?: numbers.firstOrNull())

    val inSeason: List<Episode> = episodes.filter { it.seasonNumber == season }

    /** TMDB's entry for [season]; null when TMDB has none or hasn't answered. */
    val listed: SeasonSummary? = detail?.seasons?.firstOrNull { it.number == season }

    val allWatched: Boolean = inSeason.isNotEmpty() && inSeason.all { progress[it.id]?.played == true }

    /** "2 seasons · 16 episodes · 3 on this device". */
    val counts: String = listOfNotNull(
        plural(numbers.count { it > 0 }.takeIf { it > 0 } ?: numbers.size, "season"),
        plural(detail?.seasons?.filter { it.number > 0 }?.sumOf { it.episodeCount } ?: episodes.size, "episode"),
        "${episodes.size} on this device".takeIf { detail != null && episodes.isNotEmpty() },
    ).joinToString(" · ")

    fun rows(loaded: SeasonDetail?): List<EpisodeEntry> = WatchBrowse.seasonEntries(inSeason, loaded)

    /** How many episodes the season has: TMDB's count until its list loads, then the rows. */
    fun episodeCount(loaded: SeasonDetail?): Int =
        rows(loaded).size.let { if (loaded == null) maxOf(it, listed?.episodeCount ?: 0) else it }

    /** Gaps in the files' numbering, such as "E3"; none once TMDB's list fills them in. */
    fun gaps(loaded: SeasonDetail?): List<String> =
        if (loaded == null) missingEpisodes(inSeason.map { it.episodeNumber }) else emptyList()
}

internal fun plural(n: Int, word: String) = "$n $word${if (n == 1) "" else "s"}"

/** TMDB's season lists for one show. Loaded seasons stay, so going back to one doesn't reload it. */
@Stable
internal class SeasonLoads(private val fetch: suspend (showId: Long, season: Int) -> SeasonDetail) {
    private val loads = mutableStateMapOf<Int, Load<SeasonDetail>>()

    operator fun get(season: Int): Load<SeasonDetail> = loads[season] ?: Load.Loading

    suspend fun load(showId: Long, season: Int) {
        if (loads[season] is Load.Done) return
        loads[season] = Load.Loading
        loads[season] = try {
            Load.Done(fetch(showId, season))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Load.Failed(e.message ?: "TMDB can't be reached.")
        }
    }
}
