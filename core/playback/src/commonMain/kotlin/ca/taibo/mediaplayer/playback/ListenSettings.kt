package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.PodcastEpisode

/**
 * Spoken-word settings: each podcast's and each book's speed, which all its episodes or parts
 * start at, and one skip silence switch for everything spoken.
 */
class ListenSettings(private val library: MediaLibrary) {
    /** The speed [key]'s items play at, a podcast or a book; 1 until the user picks another. */
    fun speed(key: MediaId): Float = library.setting(SPEED_PREFIX + key.value)?.toFloatOrNull()?.takeIf { it > 0f } ?: 1f

    fun setSpeed(key: MediaId, speed: Float) = library.saveSetting(SPEED_PREFIX + key.value, speed.takeIf { it != 1f }?.toString())

    /** The speed [item] starts at: its podcast's or book's, or 1 for anything else. */
    fun speedFor(item: Playable): Float = speedKey(item)?.let(::speed) ?: 1f

    var skipSilence: Boolean
        get() = library.setting(SKIP_SILENCE) == "1"
        set(on) = library.saveSetting(SKIP_SILENCE, if (on) "1" else null)

    companion object {
        const val SPEED_PREFIX = "listen.speed:"
        const val SKIP_SILENCE = "listen.skip_silence"
    }
}

/** What [item]'s speed is kept under: its podcast, or its book. Null for music and video. */
fun speedKey(item: Playable): MediaId? = when (item) {
    is PodcastEpisode -> item.podcastId
    is BookPart -> item.bookId
    is Book -> item.id
    else -> null
}

/** Podcasts and books: items played one at a time, with speed and skip controls. */
val Playable.isSpoken: Boolean get() = kind == MediaKind.Podcast || kind == MediaKind.Audiobook

/** An episode's date as a row shows it: "Jun 3" this year, "Jun 3, 2024" before. UTC, as feeds date episodes. */
fun episodeDate(atMs: Long, nowMs: Long): String {
    fun civil(ms: Long): Triple<Long, Int, Int> {
        val days = ms.floorDiv(86_400_000L)
        val z = days + 719_468
        val era = z.floorDiv(146_097L)
        val doe = z - era * 146_097
        val yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val day = (doy - (153 * mp + 2) / 5 + 1).toInt()
        val month = (if (mp < 10) mp + 3 else mp - 9).toInt()
        return Triple(yoe + era * 400 + if (month <= 2) 1 else 0, month, day)
    }
    val (year, month, day) = civil(atMs)
    val name = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")[month - 1]
    return if (year == civil(nowMs).first) "$name $day" else "$name $day, $year"
}

/** What a player reports when it can't decode a spoken item, such as Opus on desktop. */
const val UNSUPPORTED_FORMAT_MESSAGE = "This episode's format isn't supported here"
