package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ca.taibo.mediaplayer.streaming.SubtitleLanguages
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings › Playback: the languages "Search online…" looks subtitles up in, in order. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlaybackSection(languages: SubtitleLanguages) {
    val c = AppTheme.colors
    var chosen by remember { mutableStateOf<List<String>?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { chosen = withContext(Dispatchers.Default) { languages.get() } }

    Text("Playback", style = AppTheme.type.label, color = c.muted, modifier = Modifier.padding(top = Space.s))
    val list = chosen ?: return
    Text(
        "Subtitles found online are in " + list.joinToString(", ") { languageName(it) } + ", first ones first.",
        style = AppTheme.type.body,
        color = c.text,
    )
    // Picked languages lead, numbered, so the order shows.
    val shown = list + SUBTITLE_LANGUAGES.map { it.first }.filter { it !in list }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        shown.forEach { code ->
            val place = list.indexOf(code)
            FilterChip(
                selected = place >= 0,
                // One language at least stays, or searches would bring every language.
                enabled = place < 0 || list.size > 1,
                onClick = {
                    val next = if (place >= 0) list - code else list + code
                    chosen = next
                    scope.launch(Dispatchers.Default) { languages.set(next) }
                },
                label = { Text(if (place >= 0) "${place + 1}. ${languageName(code)}" else languageName(code)) },
            )
        }
    }
}

/** The English name of an OpenSubtitles language code, or the code itself. */
internal fun languageName(code: String): String = SUBTITLE_LANGUAGES.firstOrNull { it.first == code }?.second ?: code

internal val SUBTITLE_LANGUAGES = listOf(
    "en" to "English", "es" to "Spanish", "fr" to "French", "de" to "German", "it" to "Italian",
    "pt-br" to "Portuguese (Brazil)", "pt-pt" to "Portuguese", "nl" to "Dutch", "sv" to "Swedish",
    "no" to "Norwegian", "da" to "Danish", "fi" to "Finnish", "pl" to "Polish", "cs" to "Czech",
    "hu" to "Hungarian", "ro" to "Romanian", "el" to "Greek", "tr" to "Turkish", "ru" to "Russian",
    "uk" to "Ukrainian", "ar" to "Arabic", "he" to "Hebrew", "hi" to "Hindi", "ja" to "Japanese",
    "ko" to "Korean", "zh-cn" to "Chinese (simplified)", "zh-tw" to "Chinese (traditional)",
    "id" to "Indonesian", "vi" to "Vietnamese", "th" to "Thai",
)
