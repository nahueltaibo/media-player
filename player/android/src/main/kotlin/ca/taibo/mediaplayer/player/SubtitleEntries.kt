package ca.taibo.mediaplayer.player

import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.playback.StreamSubtitle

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
 * torrent. The sidecar at [shown] is shown, else the preferred torrent one.
 */
internal fun subtitleEntries(sidecars: List<MediaSource.Subtitle>, streamed: List<StreamSubtitle>, shown: String?): List<SubtitleEntry> =
    sidecars.map { s ->
        SubtitleEntry(
            s.path, s.path, s.path.lowercase().endsWith(".vtt"), s.language, if (s.online) "Online" else "File",
            shown = s.path == shown, forced = false,
        )
    } + streamed.map { s ->
        SubtitleEntry(s.id, s.url, s.vtt, s.language, s.label, shown = shown == null && s.preferred, forced = s.forced)
    }

/**
 * Which of a player's text track format [ids] is [want]: the one with that id, else the one read
 * from a file whose id ends with it, as Media3 prefixes the ids of added files.
 */
internal fun matchTrack(ids: List<String?>, want: String): Int? =
    ids.indexOf(want).takeIf { it >= 0 } ?: ids.indexOfFirst { it?.endsWith(want) == true }.takeIf { it >= 0 }
