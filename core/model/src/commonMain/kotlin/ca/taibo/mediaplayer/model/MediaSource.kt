package ca.taibo.mediaplayer.model

/** Where a playable item's bytes come from, in the order the player prefers them. */
sealed interface MediaSource {
    /** A file in a folder the user picked. Never evicted or moved by the app. */
    data class UserFile(val path: String) : MediaSource

    /** A complete file in the app's cache, subject to the size limit. */
    data class CachedFile(val path: String) : MediaSource

    /** One file of a torrent, streamed through the engine until it completes. */
    data class TorrentFile(val infoHash: String, val fileIndex: Int) : MediaSource

    /** A direct HTTP download, such as a podcast episode's enclosure. */
    data class Remote(val url: String) : MediaSource

    /**
     * A subtitle file beside a video, such as `clip.en.srt`, or one downloaded for it when
     * [online]. It isn't something to play on its own: players add it to the video. [language]
     * is a code like `en`, or null when unnamed.
     */
    data class Subtitle(
        val path: String,
        val language: String? = languageOf(path),
        val online: Boolean = false,
    ) : MediaSource {
        companion object {
            private val flags = setOf("forced", "sdh", "cc", "hi", "default")

            /** The language code in a subtitle's file name: `clip.en.srt` and `clip.pt-BR.forced.srt` have one, `clip.srt` doesn't. */
            fun languageOf(path: String): String? {
                val name = decodePercent(path).substringAfterLast('/').substringAfterLast(':')
                val parts = name.split('.').dropLast(1).drop(1).filter { it.lowercase() !in flags }
                val code = parts.lastOrNull() ?: return null
                return code.takeIf { Regex("[A-Za-z]{2,3}(-[A-Za-z]{2,4})?").matches(it) }
            }

            // Android document URIs escape the path, as in primary%3AVideos%2Fclip.en.srt.
            private fun decodePercent(s: String): String {
                if ('%' !in s) return s
                val bytes = ArrayList<Byte>(s.length)
                var i = 0
                while (i < s.length) {
                    val hex = if (s[i] == '%' && i + 2 < s.length) s.substring(i + 1, i + 3).toIntOrNull(16) else null
                    if (hex != null) {
                        bytes += hex.toByte()
                        i += 3
                    } else {
                        s[i].toString().encodeToByteArray().forEach { bytes += it }
                        i++
                    }
                }
                return bytes.toByteArray().decodeToString()
            }
        }
    }
}
