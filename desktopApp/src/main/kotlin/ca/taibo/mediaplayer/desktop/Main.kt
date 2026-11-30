package ca.taibo.mediaplayer.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.loadStreamingEngine
import ca.taibo.mediaplayer.library.FileArtworkStore
import ca.taibo.mediaplayer.library.FileFolderReader
import ca.taibo.mediaplayer.library.JaudiotaggerTagReader
import ca.taibo.mediaplayer.library.LibraryScanner
import ca.taibo.mediaplayer.engine.ffi.AudioOutput
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.playback.PlayHistory
import ca.taibo.mediaplayer.playback.QueueSaver
import ca.taibo.mediaplayer.playback.UnavailablePlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import ca.taibo.mediaplayer.ui.app.App
import ca.taibo.mediaplayer.ui.app.AppServices
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.swing.JFileChooser

fun main() {
    val dataDir = File(System.getProperty("user.home"), ".media-player")
    val library = openMediaLibrary(File(dataDir, "media.db"))
    val folders = FileFolderReader()
    val scanner = LibraryScanner(
        library, folders, JaudiotaggerTagReader(), FileArtworkStore(File(dataDir, "artwork")),
        now = System::currentTimeMillis,
    )
    // Without an audio device the library still browses; Settings says why nothing plays.
    val output = runCatching { AudioOutput() }
    val player = output.map { out ->
        DesktopPlayer(out) { track ->
            library.sources(track.id).firstNotNullOfOrNull { (it.source as? MediaSource.UserFile)?.path }
        }
    }.getOrElse { UnavailablePlayer() }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    PlayHistory(library, System::currentTimeMillis).follow(player, scope)
    QueueSaver(library, System::currentTimeMillis).follow(player, scope)
    val services = AppServices(
        library = library,
        scanner = scanner,
        player = player,
        pickFolder = ::pickFolder,
        folderLabel = folders::label,
        now = System::currentTimeMillis,
    )
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "Media Player",
            state = rememberWindowState(width = 420.dp, height = 820.dp),
        ) {
            var about by remember { mutableStateOf(listOf("Checking the engine…")) }
            LaunchedEffect(Unit) {
                about = withContext(Dispatchers.IO) {
                    scanner.scan()
                    listOf(
                        runCatching { "Streaming engine ${loadStreamingEngine().version}" }
                            .getOrElse { "Streaming engine didn't load: ${it.cause?.message ?: it.message}" },
                    ) + listOfNotNull(output.exceptionOrNull()?.let { "No audio output: ${it.message}" })
                }
            }
            App(services, about)
        }
    }
}

// Runs on Compose's main dispatcher, which is the Swing thread, as JFileChooser requires.
private suspend fun pickFolder(): String? = withContext(Dispatchers.Main) {
    val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }
    if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile.absolutePath else null
}
