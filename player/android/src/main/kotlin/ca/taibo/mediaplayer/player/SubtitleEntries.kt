package ca.taibo.mediaplayer.player

import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.playback.StreamSubtitle
import ca.taibo.mediaplayer.playback.subtitleTitle

/** One subtitle file as the player's item lists it. [shown] ones are selected by default. */
internal data class SubtitleEntry(
    val id: String,
    val uri: String,
    val vtt: Boolean,
    val language: String?,
    val label: String,
    val shown: Boolean,
    val forced: Boolean,
) {
    override fun toString() = "SubtitleEntry($id, $language, $label, shown=$shown, forced=$forced)"
}

/**
 * The video's subtitle files: [sidecars] beside it or downloaded, then [streamed] ones from its
 * torrent. The sidecar at [shown] is shown, else the preferred torrent one if [showPreferred].
 */
internal fun subtitleEntries(
    sidecars: List<MediaSource.Subtitle>,
    streamed: List<StreamSubtitle>,
    shown: String?,
    showPreferred: Boolean,
): List<SubtitleEntry> =
    sidecars.map { s ->
        SubtitleEntry(
            s.path, s.path, s.path.lowercase().endsWith(".vtt"), s.language, subtitleTitle(s.path, s.online),
            shown = s.path == shown, forced = false,
        )
    } + streamed.map { s ->
        SubtitleEntry(s.id, s.url, s.vtt, s.language, s.label, shown = shown == null && showPreferred && s.preferred, forced = s.forced)
    }

/**
 * Whether the preferred subtitle, in [subtitle]'s language, shows by itself: not when the audio
 * is already in that language. Audio of unknown language counts as another language.
 */
internal fun showsPreferred(audio: String?, subtitle: String?): Boolean {
    fun base(code: String?) = code?.lowercase()?.substringBefore('-')?.takeIf { it.isNotEmpty() && it != "und" }
    val heard = base(audio) ?: return true
    return heard != base(subtitle) && !(heard.length == 3 && sameLanguage(heard, base(subtitle)))
}

// Containers often tag audio with ISO 639-2 codes, while file names give two letters.
private fun sameLanguage(three: String, two: String?): Boolean =
    two != null && runCatching { java.util.Locale.forLanguageTag(two).isO3Language == three }.getOrDefault(false)

/**
 * Which of a player's text track format [ids] is [want]: the one with that id, else the one read
 * from a file whose id ends with it, as Media3 prefixes the ids of added files.
 */
internal fun matchTrack(ids: List<String?>, want: String): Int? =
    ids.indexOf(want).takeIf { it >= 0 } ?: ids.indexOfFirst { it?.endsWith(want) == true }.takeIf { it >= 0 }
