package ca.taibo.mediaplayer

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import ca.taibo.mediaplayer.ui.App
import ca.taibo.mediaplayer.ui.PlatformUi

class MainActivity : ComponentActivity() {

    private var onFolderPicked: ((String) -> Unit)? = null

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        // Keep read access after a restart, so rescans still work.
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        onFolderPicked?.invoke(uri.toString())
    }

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)

        val app = application as MediaPlayerApp
        val platform = PlatformUi(
            pickFolder = { onPicked ->
                onFolderPicked = onPicked
                pickFolder.launch(null)
            },
            pluginLogs = app.services.logs,
            folderLabel = ::folderLabel,
        )
        setContent { App(app.controller, platform) }
    }
}
