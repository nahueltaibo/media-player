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

private const val MAX_TEXT_FILE = 64 * 1024

class MainActivity : ComponentActivity() {
    private var folderRequest: CompletableDeferred<String?>? = null

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        // Keep access across restarts; without this the folder is unreadable after a reboot.
        uri?.let { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        folderRequest?.complete(uri?.toString())
        folderRequest = null
    }

    private var fileRequest: CompletableDeferred<String?>? = null

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val text = uri?.let { runCatching { readSmallText(it) }.getOrNull() }
        fileRequest?.complete(text)
        fileRequest = null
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
            pickTextFile = ::pickTextFile,
            folderLabel = app.folders::label,
            releaseFolder = ::releaseFolder,
            now = System::currentTimeMillis,
            streaming = app.streaming,
            casting = app.casting,
            video = app.video,
            castVideo = app.video::castTo,
            videoSurface = { VideoSurface(app.video) },
            licences = { withContext(Dispatchers.IO) { readLicences() } },
            tmdb = app.tmdb,
            subtitleLanguages = app.subtitleLanguages,
            subtitles = app.subtitles.takeIf { it.available },
            videoResolver = app.videoResolver,
            nextEpisodes = app.nextEpisodes,
            background = app.scope,
            podcasts = app.podcasts,
            podcastIndex = app.podcastIndex,
            downloads = app.downloads,
            sleepTimer = app.sleepTimer,
        )
        setContent {
            var about by remember { mutableStateOf(listOf("Checking the engine…")) }
            LaunchedEffect(Unit) { about = withContext(Dispatchers.IO) { aboutLines() } }
            App(services, about)
        }
    }

    // Leaving the app pauses a video, which saves where it was; one on a cast device plays on.
    override fun onStop() {
        super.onStop()
        val video = (application as MediaPlayerApp).video
        if (video.state.value.castingTo == null) video.pause()
    }

    private suspend fun pickFolder(): String? {
        val request = CompletableDeferred<String?>()
        folderRequest = request
        folderPicker.launch(null)
        return request.await()
    }

    // The picker took a persisted grant, which a refused folder mustn't keep.
    private fun releaseFolder(uri: String) {
        runCatching {
            contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private suspend fun pickTextFile(): String? {
        val request = CompletableDeferred<String?>()
        fileRequest = request
        filePicker.launch(arrayOf("*/*"))
        return request.await()
    }

    // Small text files only, such as a WireGuard configuration.
    private fun readSmallText(uri: Uri): String? = contentResolver.openInputStream(uri)?.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
            if (out.size() > MAX_TEXT_FILE) return null
        }
        out.toByteArray().decodeToString()
    }

    private fun readLicences(): String {
        val files = assets.list("licenses").orEmpty().sortedBy { it != "NOTICE.txt" }
        return files.joinToString("\n\n") { assets.open("licenses/$it").use { s -> s.readBytes().decodeToString() } }
    }

    private fun aboutLines(): List<String> {
        val engine = runCatching { "Streaming engine ${loadStreamingEngine().version}" }
            .getOrElse { "Streaming engine didn't load: ${it.cause?.message ?: it.message}" }
        val app = packageManager.getPackageInfo(packageName, 0).versionName
        val streaming = (application as MediaPlayerApp).streamingError?.let { "Streaming is off: $it" }
        return listOfNotNull(engine, "App $app", streaming)
    }
}
