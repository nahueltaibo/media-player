package ca.taibo.mediaplayer.ui.app

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.library.LibraryScanner
import ca.taibo.mediaplayer.playback.Player

/** What the screens need from the platform. Each app builds one at start-up. */
class AppServices(
    val library: MediaLibrary,
    val scanner: LibraryScanner,
    val player: Player,
    /** Shows the system folder picker; null when the user cancels. */
    val pickFolder: suspend () -> String?,
    /** A short name for a folder, for Settings. */
    val folderLabel: (String) -> String,
    val now: () -> Long,
)
