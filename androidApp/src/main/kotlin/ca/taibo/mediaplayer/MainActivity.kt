package ca.taibo.mediaplayer

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ca.taibo.mediaplayer.engine.loadStreamingEngine
import ca.taibo.mediaplayer.ui.app.App
import ca.taibo.mediaplayer.ui.app.AppServices
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var folderRequest: CompletableDeferred<String?>? = null

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        // Keep access across restarts; without this the folder is unreadable after a reboot.
        uri?.let { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        folderRequest?.complete(uri?.toString())
        folderRequest = null
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // The playback notification is the only way to control music from the lock screen.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val app = application as MediaPlayerApp
        val services = AppServices(
            library = app.library,
            scanner = app.scanner,
            player = app.player,
            pickFolder = ::pickFolder,
            folderLabel = app.folders::label,
            now = System::currentTimeMillis,
            streaming = app.streaming,
        )
        setContent {
            var about by remember { mutableStateOf(listOf("Checking the engine…")) }
            LaunchedEffect(Unit) { about = withContext(Dispatchers.IO) { aboutLines() } }
            App(services, about)
        }
    }

    private suspend fun pickFolder(): String? {
        val request = CompletableDeferred<String?>()
        folderRequest = request
        folderPicker.launch(null)
        return request.await()
    }

    private fun aboutLines(): List<String> {
        val engine = runCatching { "Streaming engine ${loadStreamingEngine().version}" }
            .getOrElse { "Streaming engine didn't load: ${it.cause?.message ?: it.message}" }
        val app = packageManager.getPackageInfo(packageName, 0).versionName
        val streaming = (application as MediaPlayerApp).streamingError?.let { "Streaming is off: $it" }
        return listOfNotNull(engine, "App $app", streaming)
    }
}
