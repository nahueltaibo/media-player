package ca.taibo.mediaplayer

import android.app.Application
import android.os.Environment
import ca.taibo.mediaplayer.app.AppController
import ca.taibo.mediaplayer.app.AppGraph
import ca.taibo.mediaplayer.app.Platform
import ca.taibo.mediaplayer.host.JvmHostServices
import ca.taibo.mediaplayer.host.downloadToFile
import ca.taibo.mediaplayer.library.androidLibraryDriver
import ca.taibo.mediaplayer.player.AndroidPlayback
import ca.taibo.mediaplayer.player.GraphOwner

class MediaPlayerApp : Application(), GraphOwner {
    override lateinit var graph: AppGraph
        private set

    lateinit var services: JvmHostServices
        private set

    val drive by lazy { DriveSyncBackend(this) }

    val controller: AppController by lazy { AppController(graph, AndroidPlayback(this, graph)) }

    override fun onCreate() {
        super.onCreate()
        services = JvmHostServices(
            dataDir = filesDir,
            connection = AndroidConnectionMonitor(this) { graph.settings.state.value.allowMobileData },
        )
        val downloads = getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: filesDir.resolve("downloads")
        graph = AppGraph(
            Platform(
                dataDir = filesDir.absolutePath,
                defaultDownloadDir = downloads.absolutePath,
                libraryDriver = androidLibraryDriver(this),
                scanner = SafScanner(this),
                services = services,
                fileDownloader = { url, headers, path -> downloadToFile(url, headers, path) },
                now = System::currentTimeMillis,
                sync = drive,
                embeddedArtwork = RetrieverArtwork(this),
            ),
        )
    }
}
