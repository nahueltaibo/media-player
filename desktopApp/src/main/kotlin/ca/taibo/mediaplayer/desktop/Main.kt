package ca.taibo.mediaplayer.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import ca.taibo.mediaplayer.app.AppController
import ca.taibo.mediaplayer.app.AppGraph
import ca.taibo.mediaplayer.app.Platform
import ca.taibo.mediaplayer.app.UnsupportedPlayback
import ca.taibo.mediaplayer.host.JvmHostServices
import ca.taibo.mediaplayer.host.downloadToFile
import ca.taibo.mediaplayer.library.MediaScanner
import ca.taibo.mediaplayer.library.ScannedFile
import ca.taibo.mediaplayer.library.desktopLibraryDriver
import ca.taibo.mediaplayer.plugin.Connection
import ca.taibo.mediaplayer.plugin.ConnectionMonitor
import ca.taibo.mediaplayer.ui.App
import ca.taibo.mediaplayer.ui.PlatformUi
import ca.taibo.mediaplayer.ui.ProvideArtwork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.swing.JFileChooser

private val audioExtensions = setOf("mp3", "flac", "ogg", "opus", "m4a", "aac", "wav")

/** Reads tags from the Artist/Album/Track folder layout until a tag reader is added. */
private val folderScanner = MediaScanner { folders ->
    withContext(Dispatchers.IO) {
        folders.map(::File).filter { it.isDirectory }.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension.lowercase() in audioExtensions }.map { file ->
                val album = file.parentFile?.takeIf { it != root }
                val artist = album?.parentFile?.takeIf { it != root && it.startsWith(root) }
                ScannedFile(file.absolutePath, file.nameWithoutExtension, artist?.name, album?.name, null, null, file.length())
            }.toList()
        }
    }
}

fun main() {
    val home = File(System.getProperty("user.home"), ".media-player")
    val services = JvmHostServices(home, object : ConnectionMonitor {
        override fun current() = Connection.Wifi
        override fun allowSocketsOnMobile() = true
    })
    val graph = AppGraph(
        Platform(
            dataDir = home.absolutePath,
            defaultDownloadDir = File(System.getProperty("user.home"), "Music/Media Player").absolutePath,
            libraryDriver = desktopLibraryDriver(File(home, "library.db")),
            scanner = folderScanner,
            services = services,
            fileDownloader = { url, headers, path -> downloadToFile(url, headers, path) },
            now = System::currentTimeMillis,
        ),
    )
    val controller = AppController(graph, UnsupportedPlayback("Playback on Windows comes in a later version"))
    val pick: ((String) -> Unit) -> Unit = { onPicked ->
        val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) onPicked(chooser.selectedFile.absolutePath)
    }
    val platform = PlatformUi(
        pickFolder = pick,
        pluginLogs = services.logs,
        version = System.getenv("BUILD_NUMBER")?.let { "0.1.$it" } ?: "dev",
        hourOfDay = { java.time.LocalTime.now().hour },
        pickDownloadFolder = pick,
    )
    application {
        Window(onCloseRequest = ::exitApplication, title = "Media Player", state = rememberWindowState(width = 480.dp, height = 880.dp)) {
            ProvideArtwork(graph.artwork) { App(controller, platform) }
        }
    }
}
