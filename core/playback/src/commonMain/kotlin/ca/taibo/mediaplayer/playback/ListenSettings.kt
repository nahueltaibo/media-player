package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.SettingsStore
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.model.Playable

/**
 * Spoken-word settings: each book's speed, which all its parts start at, and one skip silence
 * switch for every book.
 */
class ListenSettings(private val library: SettingsStore) {
    /** The speed [key], a book, plays at; 1 until the user picks another. */
    fun speed(key: MediaId): Float = library.setting(SPEED_PREFIX + key.value)?.toFloatOrNull()?.takeIf { it > 0f } ?: 1f

    fun setSpeed(key: MediaId, speed: Float) = library.saveSetting(SPEED_PREFIX + key.value, speed.takeIf { it != 1f }?.toString())

    /** The speed [item] starts at: its book's, or 1 for anything else. */
    fun speedFor(item: Playable): Float = speedKey(item)?.let(::speed) ?: 1f

    var skipSilence: Boolean
        get() = library.setting(SKIP_SILENCE) == "1"
        set(on) = library.saveSetting(SKIP_SILENCE, if (on) "1" else null)

    companion object {
        const val SPEED_PREFIX = "listen.speed:"
        const val SKIP_SILENCE = "listen.skip_silence"
    }
}

/** What [item]'s speed is kept under: its book. Null for music and video. */
fun speedKey(item: Playable): MediaId? = when (item) {
    is BookPart -> item.bookId
    is Book -> item.id
    else -> null
}

/** Books: played with speed and skip controls rather than as music. */
val Playable.isSpoken: Boolean get() = kind == MediaKind.Audiobook

/** What a player reports when it can't decode a spoken item, such as Opus on desktop. */
const val UNSUPPORTED_FORMAT_MESSAGE = "This book's format isn't supported here"
