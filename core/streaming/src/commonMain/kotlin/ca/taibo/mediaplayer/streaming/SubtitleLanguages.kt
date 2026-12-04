package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.SettingsStore

/**
 * The languages to look subtitles up in online, preferred first, as Settings › Playback keeps
 * them. Codes are OpenSubtitles', such as `en` or `pt-br`. Until the user picks, [defaults] apply.
 */
class SubtitleLanguages(private val library: SettingsStore, private val defaults: List<String>) {
    fun get(): List<String> =
        library.setting(KEY)?.split(',')?.mapNotNull(::clean)?.distinct()?.ifEmpty { null } ?: defaults

    /** Saves [codes] in order; an empty list goes back to the defaults. */
    fun set(codes: List<String>) {
        library.saveSetting(KEY, codes.mapNotNull(::clean).distinct().joinToString(",").ifEmpty { null })
    }

    companion object {
        private const val KEY = "subtitle_languages"
        private val code = Regex("[a-z]{2,3}(-[a-z]{2,4})?")

        private fun clean(raw: String): String? = raw.trim().lowercase().takeIf(code::matches)

        /**
         * The device's language, then English. OpenSubtitles splits Portuguese and Chinese by
         * region, so [country] picks which.
         */
        fun defaultsFor(language: String, country: String): List<String> {
            val lang = language.lowercase()
            val region = country.uppercase()
            val device = when (lang) {
                "pt" -> if (region == "PT") "pt-pt" else "pt-br"
                "zh" -> if (region in setOf("TW", "HK", "MO")) "zh-tw" else "zh-cn"
                else -> lang
            }
            return listOfNotNull(clean(device), "en").distinct()
        }
    }
}
