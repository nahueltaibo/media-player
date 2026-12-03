package ca.taibo.mediaplayer.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * Keeps the app running and on Wi-Fi while a video plays on a cast device, since this phone
 * serves the video: without it the screen turning off would soon cut the device off. Its
 * notification says what plays where, with Stop to end the cast.
 */
class VideoCastService : Service() {
    private var wifi: WifiManager.WifiLock? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            onStop?.invoke()
            stopSelf()
            return START_NOT_STICKY
        }
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Video"
        val device = intent?.getStringExtra(EXTRA_DEVICE) ?: "another device"
        val notification = notification(title, device)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        hold()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wifi?.takeIf { it.isHeld }?.release()
        wake?.takeIf { it.isHeld }?.release()
        wifi = null
        wake = null
        running = false
        super.onDestroy()
    }

    // As ExoPlayer's network wake mode does: the Wi-Fi radio and the CPU stay up for the server.
    @Suppress("DEPRECATION")
    private fun hold() {
        if (wifi == null) {
            val manager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifi = manager?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "mediaplayer:video-cast")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wake == null) {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mediaplayer:video-cast").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun notification(title: String, device: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Casting video", NotificationManager.IMPORTANCE_LOW))
        }
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val stop = PendingIntent.getService(
            this, 1, Intent(this, VideoCastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText("Playing on $device")
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "video-cast"
        private const val NOTIFICATION_ID = 0x5643
        private const val ACTION_STOP = "ca.taibo.mediaplayer.player.STOP_VIDEO_CAST"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_DEVICE = "device"

        /** What the notification's Stop does; the video session sets it. */
        @Volatile internal var onStop: (() -> Unit)? = null

        @Volatile private var running = false

        /** Starts the service, or updates its notification for [title] on [device]. */
        fun start(context: Context, title: String, device: String) {
            val intent = Intent(context, VideoCastService::class.java).putExtra(EXTRA_TITLE, title).putExtra(EXTRA_DEVICE, device)
            try {
                if (running) context.startService(intent) else context.startForegroundService(intent)
                running = true
            } catch (e: Exception) {
                // Android refuses a foreground service started from the background; the cast goes on without it.
                Log.w("VideoCastService", "Couldn't keep the cast alive: $e")
            }
        }

        fun stop(context: Context) {
            onStop = null
            if (!running) return
            running = false
            context.stopService(Intent(context, VideoCastService::class.java))
        }
    }
}
