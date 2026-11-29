package ca.taibo.mediaplayer

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.auth.api.identity.Identity
import ca.taibo.mediaplayer.ui.App
import ca.taibo.mediaplayer.ui.PlatformUi
import ca.taibo.mediaplayer.ui.ProvideArtwork

class MainActivity : ComponentActivity() {

    private var onFolderPicked: ((String) -> Unit)? = null

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        // Keep read access after a restart, so rescans still work.
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        onFolderPicked?.invoke(uri.toString())
    }

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val pendingConsent = PendingConsent()
    private val driveConsent = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val auth = runCatching {
            Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(result.data)
        }.getOrNull()
        pendingConsent.finish(auth)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        matchSystemBars(dark = true)
        if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)

        val app = application as MediaPlayerApp
        app.drive.consent = ConsentLauncher { intent ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                val result = pendingConsent.start()
                driveConsent.launch(IntentSenderRequest.Builder(intent).build())
                result.await()
            }
        }
        val platform = PlatformUi(
            pickFolder = { onPicked ->
                onFolderPicked = onPicked
                pickFolder.launch(null)
            },
            pluginLogs = app.services.logs,
            folderLabel = ::folderLabel,
            onDarkTheme = ::matchSystemBars,
            version = packageManager.getPackageInfo(packageName, 0).versionName ?: "?",
            hourOfDay = { java.time.LocalTime.now().hour },
        )
        setContent { ProvideArtwork(app.graph.artwork) { App(app.controller, platform) } }
    }

    /** The app's theme can differ from the phone's, so bar icons follow the app. */
    private fun matchSystemBars(dark: Boolean) {
        val clear = android.graphics.Color.TRANSPARENT
        val style = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
        enableEdgeToEdge(style, style)
    }

    override fun onDestroy() {
        (application as MediaPlayerApp).drive.consent = null
        super.onDestroy()
    }
}
