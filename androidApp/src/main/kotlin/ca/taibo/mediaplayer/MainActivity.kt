package ca.taibo.mediaplayer

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.loadStreamingEngine
import ca.taibo.mediaplayer.ui.app.App
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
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
        val library = runCatching { openMediaLibrary(applicationContext).search("test"); "Library ready" }
            .getOrElse { "Library didn't open: ${it.message}" }
        val app = packageManager.getPackageInfo(packageName, 0).versionName
        return listOf(engine, library, "App $app")
    }
}
