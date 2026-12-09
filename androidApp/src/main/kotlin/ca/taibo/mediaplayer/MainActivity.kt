package ca.taibo.mediaplayer

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast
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
import ca.taibo.mediaplayer.library.sameFolder
import ca.taibo.mediaplayer.ui.app.App
import ca.taibo.mediaplayer.ui.app.AppServices
import ca.taibo.mediaplayer.ui.app.Pickers
import ca.taibo.mediaplayer.ui.app.VideoUi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_TEXT_FILE = 64 * 1024
private const val TREE = Intent.ACTION_OPEN_DOCUMENT_TREE
private const val DOCUMENT = Intent.ACTION_OPEN_DOCUMENT
// Android TV's com.android.tv.frameworkpackagestubs, which answers intents it can't serve.
private const val PICKER_STUBS = "frameworkpackagestubs"

class MainActivity : ComponentActivity() {
    private var folderRequest: CompletableDeferred<String?>? = null

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        // Keep access across restarts; without this the folder is unreadable after a reboot.
        uri?.let(::keepAccess)
        folderRequest?.complete(uri?.toString())
        folderRequest = null
    }

    private var grantRequest: Pair<String, CompletableDeferred<Boolean>>? = null

    // The same picker, opened on a folder added before deleting existed, to take write access to it.
    private val grantPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        val (folder, request) = grantRequest ?: return@registerForActivityResult
        grantRequest = null
        // Another folder picked by mistake gets no grant: only a persisted one outlives the picker.
        if (uri == null || !sameFolder(uri.toString(), folder)) {
            request.complete(false)
            return@registerForActivityResult
        }
        keepAccess(uri)
        request.complete(contentResolver.persistedUriPermissions.any { it.isWritePermission && sameFolder(it.uri.toString(), folder) })
    }

    // Read and write: write lets the user delete files from the app. A provider that grants only
    // read still gets read.
    private fun keepAccess(uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }.recoverCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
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
            core = app.core,
            pickers = Pickers(::pickFolder, app.folders::label, ::releaseFolder, ::pickTextFile, grantDelete = ::grantDelete, grantShowsPicker = true),
            videoUi = VideoUi(surface = { VideoSurface(app.video) }, castTo = app.video::castTo),
            licences = { withContext(Dispatchers.IO) { readLicences() } },
            updater = app.updater,
        )
        handleUpdateIntent(intent)
        setContent {
            var about by remember { mutableStateOf(listOf("Checking the engine…")) }
            LaunchedEffect(Unit) { about = withContext(Dispatchers.IO) { aboutLines() } }
            App(services, about)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUpdateIntent(intent)
    }

    // The update notification opens the app on its update: the download starts at once.
    private fun handleUpdateIntent(intent: Intent?) {
        if (intent?.action != ACTION_UPDATE) return
        clearUpdateNotification(this)
        (application as MediaPlayerApp).updater.update()
    }

    // Back from "Install unknown apps" with the switch on: the update that waited goes on.
    override fun onResume() {
        super.onResume()
        val updater = (application as MediaPlayerApp).updater
        val state = updater.state.value
        if (state is ca.taibo.mediaplayer.app.update.UpdateState.Failed && state.needsPermission &&
            packageManager.canRequestPackageInstalls()
        ) {
            updater.update()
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
        if (!openPicker(TREE) { folderPicker.launch(null) }) {
            folderRequest = null
            return null
        }
        return request.await()
    }

    // The picker took a persisted grant, which a refused folder mustn't keep.
    private fun releaseFolder(uri: String) {
        val parsed = Uri.parse(uri)
        runCatching {
            contentResolver.releasePersistableUriPermission(parsed, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }.recoverCatching {
            contentResolver.releasePersistableUriPermission(parsed, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    // Opens the system picker on [folder]; true once the user granted write access to that same folder.
    private suspend fun grantDelete(folder: String): Boolean {
        val request = CompletableDeferred<Boolean>()
        grantRequest?.second?.complete(false)
        grantRequest = folder to request
        // The picker wants a document to open on; the folder's own document is that.
        val tree = Uri.parse(folder)
        val start = runCatching { DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)) }.getOrDefault(tree)
        if (!openPicker(TREE) { grantPicker.launch(start) }) {
            grantRequest = null
            return false
        }
        return request.await()
    }

    private suspend fun pickTextFile(): String? {
        val request = CompletableDeferred<String?>()
        fileRequest = request
        if (!openPicker(DOCUMENT) { filePicker.launch(arrayOf("*/*")) }) {
            fileRequest = null
            return null
        }
        return request.await()
    }

    // Android TV ships without the system's file and folder picker: only a stub answers, which says
    // "You don't have an app that can do this". There, the app says why instead.
    private fun openPicker(action: String, launch: () -> Unit): Boolean {
        val intent = Intent(action)
        if (action == DOCUMENT) intent.addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        val handler = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        // Unresolved is tried anyway: launching is the real test, and a missing picker throws.
        val stub = handler?.activityInfo?.packageName?.contains(PICKER_STUBS) == true
        if (!stub) {
            try {
                launch()
                return true
            } catch (_: ActivityNotFoundException) {
            }
        }
        Toast.makeText(this, "This device has no file picker, so folders and files can't be added here.", Toast.LENGTH_LONG).show()
        return false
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
        val streaming = (application as MediaPlayerApp).core.engineError?.let { "Streaming is off: $it" }
        return listOfNotNull(engine, "App $app", streaming)
    }
}
