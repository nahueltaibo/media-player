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
import ca.taibo.mediaplayer.ui.app.App
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "Media Player",
        state = rememberWindowState(width = 420.dp, height = 820.dp),
    ) {
        var about by remember { mutableStateOf(listOf("Checking the engine and library…")) }
        LaunchedEffect(Unit) {
            about = withContext(Dispatchers.IO) { checkBuild() }
        }
        App(about)
    }
}

// Loads the engine and runs one search so a broken native library or database shows in Settings.
private fun checkBuild(): List<String> {
    val engine = runCatching { "Streaming engine ${loadStreamingEngine().version}" }
        .getOrElse { "Streaming engine didn't load: ${it.cause?.message ?: it.message}" }
    val dataDir = File(System.getProperty("user.home"), ".media-player")
    val library = runCatching { openMediaLibrary(File(dataDir, "media.db")).search("test"); "Library ready" }
        .getOrElse { "Library didn't open: ${it.message}" }
    return listOf(engine, library)
}
