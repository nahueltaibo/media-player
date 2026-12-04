package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.SettingsStore
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Playable

/**
 * The audio and subtitle languages the user picked, as codes such as `en`. [subtitlesOff] means
 * they turned subtitles off; a null [subtitle] without it means they never picked one.
 */
data class TrackPick(val audio: String? = null, val subtitle: String? = null, val subtitlesOff: Boolean = false) {
    fun encode(): String? =
        listOfNotNull(audio?.let { "audio=$it" }, (if (subtitlesOff) OFF else subtitle)?.let { "subtitle=$it" })
            .joinToString(";").ifEmpty { null }

    companion object {
        internal const val OFF = "off"

        fun decode(text: String?): TrackPick? {
            val fields = text?.split(';')?.mapNotNull { part ->
                part.split('=', limit = 2).takeIf { it.size == 2 && it[1].isNotBlank() }?.let { it[0].trim() to it[1].trim().lowercase() }
            }?.toMap() ?: return null
            val subtitle = fields["subtitle"]
            return TrackPick(fields["audio"], subtitle?.takeIf { it != OFF }, subtitle == OFF).takeIf { it != TrackPick() }
        }
    }
}

/**
 * The tracks a video starts with: its movie's or show's pick, gaps filled from the user's last
 * pick anywhere. A subtitle language from that last pick shows only when the audio is in another.
 */
data class TrackPreference(
    val audio: String? = null,
    val subtitle: String? = null,
    val subtitlesOff: Boolean = false,
    val subtitleWhenForeign: Boolean = false,
) {
    /** Whether it overrides the player's own subtitle choice, such as the torrent's preferred file. */
    val decidesSubtitles: Boolean get() = subtitlesOff || (subtitle != null && !subtitleWhenForeign)

    companion object {
        fun of(title: TrackPick?, last: TrackPick?): TrackPreference {
            val titleSubtitle = title != null && (title.subtitle != null || title.subtitlesOff)
            return TrackPreference(
                audio = title?.audio ?: last?.audio,
                subtitle = if (titleSubtitle) title?.subtitle else last?.subtitle,
                subtitlesOff = title?.subtitlesOff == true,
                subtitleWhenForeign = !titleSubtitle && last?.subtitle != null,
            )
        }
    }
}

sealed interface TrackChoice {
    /** Leave the player's selection as it is. */
    data object Keep : TrackChoice

    data object Off : TrackChoice

    data class Select(val id: String) : TrackChoice
}

/** The audio track in [pref]'s language, unless one is selected already or none is in it. */
fun chooseAudio(pref: TrackPreference, tracks: List<MediaTrackOption>): TrackChoice {
    val want = pref.audio ?: return TrackChoice.Keep
    if (tracks.any { it.selected && sameLanguage(it.language, want) }) return TrackChoice.Keep
    return tracks.firstOrNull { sameLanguage(it.language, want) }?.let { TrackChoice.Select(it.id) } ?: TrackChoice.Keep
}

/**
 * The subtitle track in [pref]'s language, a full one over a forced one, unless [shown] is it
 * already. [audio] is the language heard, for a subtitle language that shows only over another.
 */
fun chooseSubtitle(pref: TrackPreference, tracks: List<MediaTrackOption>, shown: MediaTrackOption?, audio: String?): TrackChoice {
    if (pref.subtitlesOff) return TrackChoice.Off
    val want = pref.subtitle ?: return TrackChoice.Keep
    if (pref.subtitleWhenForeign && sameLanguage(audio, want)) return TrackChoice.Keep
    if (shown != null && !shown.forced && sameLanguage(shown.language, want)) return TrackChoice.Keep
    val matching = tracks.filter { sameLanguage(it.language, want) }
    val best = matching.firstOrNull { !it.forced } ?: matching.firstOrNull() ?: return TrackChoice.Keep
    return if (best.id == shown?.id) TrackChoice.Keep else TrackChoice.Select(best.id)
}

/** Whether two language codes name the same language: `en`, `eng`, `en-US` and `EN` all do. Unknown never matches. */
fun sameLanguage(a: String?, b: String?): Boolean {
    val base = languageBase(a) ?: return false
    return base == languageBase(b)
}

/** [code]'s two-letter language where one exists, without region; null when unknown. */
fun languageBase(code: String?): String? {
    val base = code?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_')
        ?.takeIf { it.isNotEmpty() && it !in unknownLanguages } ?: return null
    val two = if (base.length == 3) iso639Two[base] ?: base else base
    return legacyCodes[two] ?: two
}

// Old codes Media3 and some containers still use, and Norwegian's written forms as one language.
private val legacyCodes = mapOf("iw" to "he", "in" to "id", "ji" to "yi", "nb" to "no", "nn" to "no")

private val unknownLanguages = setOf("und", "mul", "zxx", "mis")

// ISO 639-2 codes, bibliographic and terminology, of languages with a two-letter code.
private val iso639Two: Map<String, String> = mapOf(
    "ara" to "ar", "bul" to "bg", "cat" to "ca", "ces" to "cs", "cze" to "cs", "chi" to "zh", "zho" to "zh",
    "dan" to "da", "deu" to "de", "ger" to "de", "ell" to "el", "gre" to "el", "eng" to "en", "est" to "et",
    "eus" to "eu", "baq" to "eu", "fas" to "fa", "per" to "fa", "fin" to "fi", "fil" to "tl", "tgl" to "tl",
    "fra" to "fr", "fre" to "fr", "glg" to "gl", "heb" to "he", "hin" to "hi", "hrv" to "hr", "hun" to "hu",
    "hye" to "hy", "arm" to "hy", "ind" to "id", "isl" to "is", "ice" to "is", "ita" to "it", "jpn" to "ja",
    "kat" to "ka", "geo" to "ka", "kor" to "ko", "lav" to "lv", "lit" to "lt", "mkd" to "mk", "mac" to "mk",
    "msa" to "ms", "may" to "ms", "nld" to "nl", "dut" to "nl", "nor" to "no", "nob" to "no", "nno" to "no", "yid" to "yi",
    "pol" to "pl", "por" to "pt", "ron" to "ro", "rum" to "ro", "rus" to "ru", "slk" to "sk", "slo" to "sk",
    "slv" to "sl", "spa" to "es", "sqi" to "sq", "alb" to "sq", "srp" to "sr", "swe" to "sv", "tam" to "ta",
    "tel" to "te", "tha" to "th", "tur" to "tr", "ukr" to "uk", "urd" to "ur", "vie" to "vi", "ben" to "bn",
    "bos" to "bs", "cym" to "cy", "wel" to "cy", "gle" to "ga", "kaz" to "kk", "mal" to "ml", "mar" to "mr",
    "mon" to "mn", "nep" to "ne", "pan" to "pa", "sin" to "si", "swa" to "sw", "uzb" to "uz", "afr" to "af",
    "amh" to "am", "aze" to "az", "bel" to "be", "khm" to "km", "lao" to "lo", "mya" to "my", "bur" to "my",
    "kan" to "kn", "guj" to "gu", "som" to "so", "yor" to "yo", "zul" to "zu", "lat" to "la", "epo" to "eo",
)

/**
 * The tracks each movie and show plays with, kept as the user picks them; an episode uses its
 * show's. Blocks on the database.
 */
class VideoTrackPicks(private val library: SettingsStore) {
    fun preferenceFor(item: Playable): TrackPreference = TrackPreference.of(read(titleKey(item)), read(LAST))

    /** The user picked audio in [language] while [item] played. One of unknown language changes nothing. */
    fun pickedAudio(item: Playable, language: String) {
        val code = clean(language) ?: return
        update(titleKey(item)) { it.copy(audio = code) }
        update(LAST) { it.copy(audio = code) }
    }

    /** The user picked a subtitle in [language]. One of unknown language changes nothing. */
    fun pickedSubtitle(item: Playable, language: String) {
        val code = clean(language) ?: return
        update(titleKey(item)) { it.copy(subtitle = code, subtitlesOff = false) }
        update(LAST) { it.copy(subtitle = code) }
    }

    /** The user turned subtitles off. Only this title keeps it, so others still get their subtitles. */
    fun pickedSubtitlesOff(item: Playable) = update(titleKey(item)) { it.copy(subtitle = null, subtitlesOff = true) }

    private fun read(key: String) = TrackPick.decode(library.setting(key))

    private fun update(key: String, change: (TrackPick) -> TrackPick) =
        library.saveSetting(key, change(read(key) ?: TrackPick()).encode())

    private fun clean(language: String): String? = language.trim().lowercase()
        .takeIf { languageBase(it) != null && it != TrackPick.OFF && ';' !in it && '=' !in it }

    companion object {
        const val PREFIX = "video.tracks:"
        const val LAST = "video.tracks"

        private fun titleKey(item: Playable) = PREFIX + titleOf(item).value

        /** What a video's pick is kept under: its show for an episode, else itself. */
        fun titleOf(item: Playable): MediaId = (item as? Episode)?.showId ?: item.id
    }
}
