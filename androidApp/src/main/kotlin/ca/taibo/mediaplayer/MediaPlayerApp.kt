package ca.taibo.mediaplayer

import android.app.Application
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.library.FileArtworkStore
import ca.taibo.mediaplayer.library.LibraryScanner
import ca.taibo.mediaplayer.library.RetrieverTagReader
import ca.taibo.mediaplayer.library.SafFolderReader
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.playback.PlayHistory
import ca.taibo.mediaplayer.playback.QueueSaver
import ca.taibo.mediaplayer.player.Media3Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/** Holds what outlives an activity: the library, the scanner and the player. */
class MediaPlayerApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    lateinit var library: MediaLibrary
        private set
    lateinit var scanner: LibraryScanner
        private set
    lateinit var folders: SafFolderReader
        private set
    lateinit var player: Media3Player
        private set

    override fun onCreate() {
        super.onCreate()
        library = openMediaLibrary(this)
        folders = SafFolderReader(this)
        scanner = LibraryScanner(
            library, folders, RetrieverTagReader(this), FileArtworkStore(File(filesDir, "artwork")),
            now = System::currentTimeMillis,
        )
        player = Media3Player(this) { track ->
            library.sources(track.id).firstNotNullOfOrNull { (it.source as? MediaSource.UserFile)?.path }
        }
        PlayHistory(library, System::currentTimeMillis).follow(player, scope)
        QueueSaver(library, System::currentTimeMillis).follow(player, scope)
        // Catches files added or changed while the app was closed; only those get read.
        scope.launch(Dispatchers.Default) { scanner.scan() }
    }
}
