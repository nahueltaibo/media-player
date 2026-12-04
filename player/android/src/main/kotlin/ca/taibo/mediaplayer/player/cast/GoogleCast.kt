package ca.taibo.mediaplayer.player.cast

import android.content.Context
import android.net.Uri
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import ca.taibo.mediaplayer.cast.CastDevice
import ca.taibo.mediaplayer.cast.DeviceFinder
import ca.taibo.mediaplayer.cast.DeviceKind
import ca.taibo.mediaplayer.cast.ReceiverTrack
import ca.taibo.mediaplayer.cast.RemoteMedia
import ca.taibo.mediaplayer.cast.RemoteState
import ca.taibo.mediaplayer.cast.Renderer
import ca.taibo.mediaplayer.cast.RendererGone
import ca.taibo.mediaplayer.cast.RendererStatus
import ca.taibo.mediaplayer.cast.TrackKind
import ca.taibo.mediaplayer.cast.VideoMeta
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import com.google.android.gms.cast.framework.media.MediaIntentReceiver
import com.google.android.gms.cast.framework.media.NotificationOptions
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.api.PendingResult
import com.google.android.gms.common.api.Result
import com.google.android.gms.common.images.WebImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import com.google.android.gms.cast.CastDevice as GmsCastDevice

private const val RECEIVER = CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID

/** Casts to Google's Default Media Receiver, with a notification to pause or stop casting. */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions {
        val launcher = context.packageManager.getLaunchIntentForPackage(context.packageName)?.component?.className
        val notification = NotificationOptions.Builder()
            .setActions(listOf(MediaIntentReceiver.ACTION_TOGGLE_PLAYBACK, MediaIntentReceiver.ACTION_STOP_CASTING), intArrayOf(0, 1))
            .apply { launcher?.let(::setTargetActivityClassName) }
            .build()
        val media = CastMediaOptions.Builder()
            .setNotificationOptions(notification)
            .apply { launcher?.let(::setExpandedControllerActivityClassName) }
            .build()
        return CastOptions.Builder()
            .setReceiverApplicationId(RECEIVER)
            .setCastMediaOptions(media)
            .setStopReceiverApplicationWhenEndingSession(true)
            .build()
    }

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

/**
 * Finds Chromecasts, Google speakers and Cast TVs through the media router. Without Google
 * Play services the list stays empty and [unavailable] says why.
 */
class GoogleCastFinder(private val context: Context, private val scope: CoroutineScope) : DeviceFinder {
    override val kind = DeviceKind.GoogleCast
    private val _devices = MutableStateFlow<List<CastDevice>>(emptyList())
    override val devices: StateFlow<List<CastDevice>> = _devices.asStateFlow()

    @Volatile var unavailable: String? = null
        private set

    private var cast: CastContext? = null
    private val router by lazy { MediaRouter.getInstance(context) }
    private val selector by lazy { MediaRouteSelector.Builder().addControlCategory(CastMediaControlIntent.categoryForCast(RECEIVER)).build() }

    private val callback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()

        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()

        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
    }

    // Read and written on the main thread, so a stop that lands while Cast starts up wins.
    private var searching = false

    override fun startSearch() {
        scope.launch(Dispatchers.Main) {
            searching = true
            scan()
        }
    }

    override fun rescan() {
        scope.launch(Dispatchers.Main) { if (searching) scan() }
    }

    override fun stopSearch() {
        scope.launch(Dispatchers.Main) {
            searching = false
            if (cast != null) router.removeCallback(callback)
        }
    }

    // Passive discovery can serve Play services' stale cache, which may lack a TV. An active scan
    // queries the network now; the router ends it on its own after about 30 seconds.
    private suspend fun scan() {
        castContext() ?: return
        if (!searching) return
        router.removeCallback(callback)
        router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY or MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        refresh()
    }

    override suspend fun connect(device: CastDevice): Renderer = withContext(Dispatchers.Main) {
        val ctx = castContext() ?: throw IOException(unavailable ?: "Google Cast isn't available")
        ctx.sessionManager.currentCastSession?.takeIf { it.isConnected && it.castDevice?.deviceId == gmsDevice(device)?.deviceId }
            ?.let { return@withContext GoogleCastRenderer(device, ctx, it) }
        val route = router.routes.firstOrNull { it.id == device.id } ?: throw IOException("${device.name} is no longer on the network")
        val session = withTimeout(CONNECT_TIMEOUT_MS) { startSession(ctx, route) }
        GoogleCastRenderer(device, ctx, session)
    }

    private suspend fun startSession(ctx: CastContext, route: MediaRouter.RouteInfo): CastSession = suspendCancellableCoroutine { cont ->
        val listener = object : SessionListener() {
            override fun onSessionStarted(session: CastSession, sessionId: String) = done(kotlin.Result.success(session))

            override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = done(kotlin.Result.success(session))

            override fun onSessionStartFailed(session: CastSession, error: Int) =
                done(kotlin.Result.failure(IOException("${route.name} didn't start casting (error $error)")))

            fun done(result: kotlin.Result<CastSession>) {
                ctx.sessionManager.removeSessionManagerListener(this, CastSession::class.java)
                if (cont.isActive) result.fold(cont::resume, cont::resumeWithException)
            }
        }
        ctx.sessionManager.addSessionManagerListener(listener, CastSession::class.java)
        cont.invokeOnCancellation {
            scope.launch(Dispatchers.Main) { ctx.sessionManager.removeSessionManagerListener(listener, CastSession::class.java) }
        }
        router.selectRoute(route)
    }

    private fun gmsDevice(device: CastDevice) = router.routes.firstOrNull { it.id == device.id }?.let { GmsCastDevice.getFromBundle(it.extras) }

    // Runs on the main thread, as the router requires.
    private fun refresh() {
        _devices.value = router.routes
            .filter { !it.isDefaultOrBluetooth && it.isEnabled && it.matchesSelector(selector) }
            .map { CastDevice(it.id, it.name, DeviceKind.GoogleCast, GmsCastDevice.getFromBundle(it.extras)?.modelName) }
    }

    private suspend fun castContext(): CastContext? {
        cast?.let { return it }
        if (unavailable != null) return null
        return try {
            suspendCancellableCoroutine<CastContext> { cont ->
                CastContext.getSharedInstance(context, Executors.newSingleThreadExecutor())
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener { cont.resumeWithException(it) }
            }.also { cast = it }
        } catch (e: Exception) {
            // No Google Play services, as on some emulators and de-Googled phones.
            unavailable = "Google Cast needs Google Play services (${e.message})"
            null
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 30_000L
    }
}

/**
 * Controls a Default Media Receiver session. Every Cast call runs on the main thread, where the
 * finder builds it. A video loads with its subtitles as text tracks.
 */
class GoogleCastRenderer(
    override val device: CastDevice,
    private val cast: CastContext,
    private val session: CastSession,
) : Renderer {
    override val host: String = session.castDevice?.inetAddress?.hostAddress ?: throw IOException("${device.name} gave no address")

    @Volatile private var video = false

    // The receiver's detailed code for the last media error, which the status doesn't carry.
    @Volatile private var errorCode: Int? = null

    private val errors = object : RemoteMediaClient.Callback() {
        override fun onMediaError(error: MediaError) {
            errorCode = error.detailedErrorCode
        }
    }

    init {
        session.remoteMediaClient?.registerCallback(errors)
    }

    override suspend fun load(media: RemoteMedia, startMs: Long, play: Boolean) = main {
        video = media.video != null
        errorCode = null
        val meta = media.video
        val info = MediaInfo.Builder(media.url)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(media.mimeType)
            .setMetadata(if (meta != null) videoMetadata(meta) else musicMetadata(media))
            .apply { media.durationMs?.let(::setStreamDuration) }
            .apply { if (media.subtitles.isNotEmpty()) setMediaTracks(textTracks(media)) }
            .build()
        val request = MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(play).setCurrentTime(startMs)
            .apply { if (media.activeTrackIds.isNotEmpty()) setActiveTrackIds(media.activeTrackIds.toLongArray()) }
            .build()
        try {
            client().load(request).done()
        } catch (e: IOException) {
            // A file the receiver can't open fails the load itself.
            throw if (video) IOException(castError(device.name, video = true, errorCode), e) else e
        }
    }

    override suspend fun play() = main { client().play().done() }

    override suspend fun pause() = main { client().pause().done() }

    override suspend fun seek(positionMs: Long) = main { client().seek(MediaSeekOptions.Builder().setPosition(positionMs).build()).done() }

    override suspend fun setVolume(volume: Float) = main { session.volume = volume.toDouble() }

    override suspend fun status(): RendererStatus = main {
        val client = client()
        val status = client.mediaStatus
        val state = status?.let { castState(it.playerState, it.idleReason) } ?: RemoteState.Idle
        RendererStatus(
            state = state,
            positionMs = client.approximateStreamPosition,
            durationMs = client.streamDuration.takeIf { it > 0 },
            volume = runCatching { session.volume.toFloat() }.getOrNull(),
            error = if (state == RemoteState.Error) castError(device.name, video, errorCode) else null,
        )
    }

    override suspend fun tracks(): List<ReceiverTrack> = main {
        client().mediaInfo?.mediaTracks.orEmpty().mapNotNull { t ->
            val kind = when (t.type) {
                MediaTrack.TYPE_AUDIO -> TrackKind.Audio
                MediaTrack.TYPE_TEXT -> TrackKind.Text
                else -> return@mapNotNull null
            }
            ReceiverTrack(t.id, kind, t.language, t.name)
        }
    }

    override suspend fun selectTracks(activeIds: List<Long>): Boolean = main {
        client().setActiveMediaTracks(activeIds.toLongArray()).done()
        true
    }

    // The receiver takes new text tracks only with a load, which keeps the session and its place.
    override suspend fun updateSubtitles(media: RemoteMedia, positionMs: Long, play: Boolean): Boolean {
        load(media, positionMs, play)
        return true
    }

    override suspend fun detach() = main { session.remoteMediaClient?.unregisterCallback(errors); Unit }

    override suspend fun stop() = main {
        session.remoteMediaClient?.unregisterCallback(errors)
        cast.sessionManager.endCurrentSession(true)
    }

    private fun client() = session.takeIf { it.isConnected }?.remoteMediaClient
        ?: throw RendererGone("${device.name} ended the session")

    private suspend fun <T> main(block: suspend () -> T): T = withContext(Dispatchers.Main) { block() }
}

private fun musicMetadata(media: RemoteMedia) = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
    putString(MediaMetadata.KEY_TITLE, media.title)
    media.artist?.let { putString(MediaMetadata.KEY_ARTIST, it) }
    media.album?.let { putString(MediaMetadata.KEY_ALBUM_TITLE, it) }
    media.artworkUrl?.let { addImage(WebImage(Uri.parse(it))) }
}

private fun videoMetadata(meta: VideoMeta) = MediaMetadata(videoMetadataType(meta)).apply {
    putString(MediaMetadata.KEY_TITLE, meta.title)
    meta.seriesTitle?.let { putString(MediaMetadata.KEY_SERIES_TITLE, it) }
    meta.season?.let { putInt(MediaMetadata.KEY_SEASON_NUMBER, it) }
    meta.episode?.let { putInt(MediaMetadata.KEY_EPISODE_NUMBER, it) }
    meta.artworkUrl?.let { addImage(WebImage(Uri.parse(it))) }
}

private fun textTracks(media: RemoteMedia) = media.subtitles.map { s ->
    MediaTrack.Builder(s.trackId, MediaTrack.TYPE_TEXT)
        .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
        .setContentId(s.url)
        .setContentType("text/vtt")
        .setName(s.label)
        .apply { s.language?.let { setLanguage(it) } }
        .build()
}

/** A movie, or a TV episode when [meta] names its show or number. */
fun videoMetadataType(meta: VideoMeta): Int =
    if (meta.seriesTitle != null || meta.episode != null) MediaMetadata.MEDIA_TYPE_TV_SHOW else MediaMetadata.MEDIA_TYPE_MOVIE

/** What to say when [device] fails to play, from the receiver's detailed error code when it gave one. */
fun castError(device: String, video: Boolean, detailedCode: Int?): String {
    val what = if (video) "this video" else "this track"
    return when (detailedCode) {
        null -> "$device couldn't play $what"
        MediaError.DetailedErrorCode.MEDIA_SRC_NOT_SUPPORTED, MediaError.DetailedErrorCode.MEDIA_DECODE,
        MediaError.DetailedErrorCode.SOURCE_BUFFER_FAILURE,
        -> "$device can't play $what: its format isn't supported (error $detailedCode)"
        MediaError.DetailedErrorCode.MEDIA_NETWORK, MediaError.DetailedErrorCode.NETWORK_UNKNOWN,
        MediaError.DetailedErrorCode.SEGMENT_NETWORK,
        -> "$device couldn't load $what from this phone (error $detailedCode)"
        else -> "$device couldn't play $what (error $detailedCode)"
    }
}

/** Maps a Cast player state to ours; only an idle that finished the media counts as the end. */
fun castState(playerState: Int, idleReason: Int): RemoteState = when (playerState) {
    MediaStatus.PLAYER_STATE_PLAYING -> RemoteState.Playing
    MediaStatus.PLAYER_STATE_PAUSED -> RemoteState.Paused
    MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.PLAYER_STATE_LOADING -> RemoteState.Buffering
    MediaStatus.PLAYER_STATE_IDLE -> when (idleReason) {
        MediaStatus.IDLE_REASON_FINISHED -> RemoteState.Ended
        MediaStatus.IDLE_REASON_ERROR -> RemoteState.Error
        else -> RemoteState.Idle
    }
    else -> RemoteState.Idle
}

// Not await(): PendingResult has a blocking member of that name.
private suspend fun <R : Result> PendingResult<R>.done() {
    suspendCancellableCoroutine { cont ->
        setResultCallback { result ->
            if (result.status.isSuccess) {
                cont.resume(Unit)
            } else {
                cont.resumeWithException(IOException(result.status.statusMessage ?: "the device refused (${result.status.statusCode})"))
            }
        }
    }
}

private open class SessionListener : SessionManagerListener<CastSession> {
    override fun onSessionStarting(session: CastSession) = Unit
    override fun onSessionStarted(session: CastSession, sessionId: String) = Unit
    override fun onSessionStartFailed(session: CastSession, error: Int) = Unit
    override fun onSessionEnding(session: CastSession) = Unit
    override fun onSessionEnded(session: CastSession, error: Int) = Unit
    override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
    override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = Unit
    override fun onSessionResumeFailed(session: CastSession, error: Int) = Unit
    override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
}
