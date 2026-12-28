package ca.taibo.mediaplayer.ui.app

import androidx.compose.runtime.Composable
import ca.taibo.mediaplayer.app.AppCore
import ca.taibo.mediaplayer.app.update.Updater
import ca.taibo.mediaplayer.cast.CastDevice
import ca.taibo.mediaplayer.playback.VideoPlayback
import ca.taibo.mediaplayer.streaming.BookPlayer
import androidx.compose.ui.input.pointer.PointerIcon
import kotlinx.coroutines.flow.StateFlow

/** How the user hands the app folders and files. */
class Pickers(
    /** Shows the system folder picker; null when the user cancels. */
    val folder: suspend () -> String?,
    /** A short name for a folder, for Settings. */
    val folderLabel: (String) -> String,
    /** Gives up the access [folder] took to a folder that was then refused. */
    val releaseFolder: (String) -> Unit = {},
    /** Shows the system file picker and returns the small text file chosen; null when cancelled. */
    val textFile: suspend () -> String? = { null },
    /**
     * Asks the user to let the app delete files in [folder], an added one; true once it may.
     * Android shows the folder picker on it; elsewhere access is never missing.
     */
    val grantDelete: suspend (folder: String) -> Boolean = { true },
    /** True where [grantDelete] opens a picker the user must work through, so the app explains it first. */
    val grantShowsPicker: Boolean = false,
    /** Shows a file in the system's file manager, selected; null where there is none to open. */
    val reveal: ((path: String) -> Unit)? = null,
)

/** What the video screen needs from the platform's player. */
class VideoUi(
    /** Draws the video's picture full screen. */
    val surface: @Composable (VideoPlayback) -> Unit,
    /** Plays the open video on a cast device; null where video can't be cast yet, as on desktop. */
    val castTo: ((CastDevice) -> Unit)? = null,
    /** Full screen for a window: a button in the controls, and double-click toggles it. Null on a phone. */
    val fullscreen: FullscreenControl? = null,
    /** The pointer shown over the video while its controls are hidden, as a blank one; null leaves it. */
    val hiddenPointer: PointerIcon? = null,
    /** Fit or fill the screen with the picture: a button in the controls. Null where it can't. */
    val zoom: ZoomControl? = null,
)

/** Shows the whole picture, with black bars where its shape differs from the screen's, or fills the screen. */
interface ZoomControl {
    /** True when the picture covers the screen and its edges are cut off. */
    val fill: StateFlow<Boolean>

    fun toggle()
}

/** Puts the app's window in full screen, without its title bar, and back. */
interface FullscreenControl {
    val on: StateFlow<Boolean>

    fun toggle()

    /** Leaves full screen; nothing when not in it. */
    fun exit()
}

/** What the screens need: the shared services and the platform's own pieces. */
class AppServices(
    val core: AppCore,
    val pickers: Pickers,
    /** Null where video can't play. */
    val videoUi: VideoUi? = null,
    /** Reads the open-source notices the app ships; null where it ships none. */
    val licences: (suspend () -> String)? = null,
    /** Finds and installs new versions; null where the app can't update itself. */
    val updater: Updater? = null,
) {
    val library get() = core.library
    val scanner get() = core.scanner
    val player get() = core.player
    val now get() = core.now
    val streaming get() = core.streaming
    val casting get() = core.casting
    val tmdb get() = core.tmdb
    /** The user's media server; null where the app can't use one. */
    val server get() = core.server
    val sleepTimer get() = core.sleepTimer
    /** Lives as long as the app, for work a closing screen leaves behind. */
    val background get() = core.scope
    val video get() = core.video

    /** Open Library; null where the engine didn't load. */
    val openLibrary get() = core.books()

    val actions = LibraryActions(library, background, now)

    /** Starts books from where they stopped, at their own speed. */
    val books = BookPlayer(library, player)
}
