package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.MediaLibrary

/** Settings › Playback's "Autoplay next episode", on until the user turns it off. Blocks on the database. */
class AutoplayNext(private val library: MediaLibrary) {
    fun get(): Boolean = library.setting(KEY) != OFF

    fun set(on: Boolean) = library.saveSetting(KEY, if (on) null else OFF)

    private companion object {
        const val KEY = "autoplay_next_episode"
        const val OFF = "off"
    }
}
