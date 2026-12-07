package ca.taibo.mediaplayer

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import ca.taibo.mediaplayer.app.update.DEFAULT_UPDATE_FEED
import ca.taibo.mediaplayer.app.update.InstallProblem
import ca.taibo.mediaplayer.app.update.Release
import ca.taibo.mediaplayer.app.update.UpdateInstaller
import ca.taibo.mediaplayer.app.update.UpdateTarget
import ca.taibo.mediaplayer.app.update.Updater
import ca.taibo.mediaplayer.app.update.UrlReleaseHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "Updates"
private const val CHANNEL = "updates"
private const val NOTIFICATION_ID = 4101
private const val STATUS_ACTION = "ca.taibo.mediaplayer.UPDATE_STATUS"

/** Opens the app on its update; the notification sends it. */
const val ACTION_UPDATE = "ca.taibo.mediaplayer.UPDATE"

/** Builds the updater: GitHub releases, the APK for this device's ABI, and PackageInstaller. */
fun appUpdater(context: Context, scope: CoroutineScope): Updater {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    @Suppress("DEPRECATION")
    val build = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else info.versionCode
    // A 32-bit install stays 32-bit: the Fire HD 8's ABI, or a 32-bit APK on a 64-bit phone.
    val target = if (android.os.Process.is64Bit()) UpdateTarget.Android64 else UpdateTarget.Android32
    val dir = File(context.cacheDir, "updates").apply {
        // An APK left from an earlier update, installed or not, is no use now.
        listFiles()?.forEach { it.delete() }
    }
    val installer = PackageInstallerUpdates(context)
    return Updater(
        installedBuild = build,
        installedVersion = info.versionName ?: build.toString(),
        target = target,
        feedUrl = updateFeed(context),
        http = UrlReleaseHttp(),
        installer = installer,
        downloadDir = dir.absolutePath,
        scope = scope,
        log = { Log.i(TAG, it) },
    ).also { updater ->
        installer.onFinished = updater::installFinished
        updater.onFound = { notifyUpdate(context, it) }
    }
}

// QA points a debug build at its own feed: `adb shell run-as ca.taibo.mediaplayer.debug sh -c 'echo URL > files/update-feed'`.
private fun updateFeed(context: Context): String {
    if (BuildConfig.DEBUG) {
        File(context.filesDir, "update-feed").takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    }
    return BuildConfig.UPDATE_FEED.ifBlank { DEFAULT_UPDATE_FEED }
}

/**
 * Installs an APK over this app with PackageInstaller. Android asks the user to confirm, except on
 * Android 12 and later once this app installed the current version itself: it is then the
 * installer of record, and USER_ACTION_NOT_REQUIRED lets later updates go through silently.
 */
class PackageInstallerUpdates(private val context: Context) : UpdateInstaller {
    override val needsRestart = false

    /** The system answered, after the user confirmed or not; null when it installed. */
    var onFinished: (InstallProblem?) -> Unit = {}

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
            Log.i(TAG, "Install status $status: $message")
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    } else {
                        intent.getParcelableExtra(Intent.EXTRA_INTENT)
                    }
                    confirm?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
                // The new version replaces this process, so success is rarely heard.
                PackageInstaller.STATUS_SUCCESS -> onFinished(null)
                PackageInstaller.STATUS_FAILURE_ABORTED -> onFinished(InstallProblem.Failed("The update was cancelled."))
                PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                    onFinished(InstallProblem.Failed("This update can't install over the app on this device: ${message ?: status}"))
                else -> onFinished(InstallProblem.Failed("The update didn't install: ${message ?: status}"))
            }
        }
    }

    init {
        // Only the installer's answer, which comes through this app's own PendingIntent.
        ContextCompat.registerReceiver(context, receiver, IntentFilter(STATUS_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override suspend fun install(file: String, release: Release): InstallProblem? {
        if (!context.packageManager.canRequestPackageInstalls()) {
            // The one-time switch: "Allow from this source" for this app.
            val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(settings) }
            return InstallProblem.NeedsPermission("Allow Media Player to install apps, then tap Try again.")
        }
        withContext(Dispatchers.IO) {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            val apk = File(file)
            val id = installer.createSession(params)
            installer.openSession(id).use { session ->
                session.openWrite("update.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out, 1 shl 16) }
                    session.fsync(out)
                }
                val status = Intent(STATUS_ACTION).setPackage(context.packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                session.commit(PendingIntent.getBroadcast(context, id, status, flags).intentSender)
            }
            Log.i(TAG, "Install session $id committed for ${release.tag}")
        }
        return null
    }
}

/** A system notification for a new version; tapping it opens the app and starts the update. */
private fun notifyUpdate(context: Context, release: Release) {
    if (Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
        return
    }
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    if (manager.getNotificationChannel(CHANNEL) == null) {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT))
    }
    val open = Intent(context, MainActivity::class.java).setAction(ACTION_UPDATE).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val tap = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val notification = Notification.Builder(context, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Media Player ${release.version} is available")
        .setContentText("Tap to update.")
        .setContentIntent(tap)
        .setAutoCancel(true)
        .build()
    manager.notify(NOTIFICATION_ID, notification)
}

/** Clears the notification once the user is updating from the app. */
fun clearUpdateNotification(context: Context) {
    context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
}
