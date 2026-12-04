package ca.taibo.mediaplayer.player

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.playback.BookTimeline
import ca.taibo.mediaplayer.playback.ListenSettings
import ca.taibo.mediaplayer.streaming.needsInsecureConnection
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Background playback, and the library for Android Auto and other media browsers. Media3 draws
 * the notification and lock-screen controls from the session and routes headset buttons to it.
 */
class PlaybackService : MediaLibraryService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var session: MediaLibrarySession? = null
    private var exo: ExoPlayer? = null
    private var applied: ItemPlayback? = null

    // The current item's https address failed where its feed gave http.
    private var insecure = false

    // The Listen settings' skip silence switch, read once and then kept by the app's commands.
    @Volatile
    private var skipSilence = false

    // For the Listen log: the queued book's parts and chapters, read again at each item change so a
    // rescan shows, and the chapter last logged.
    @Volatile
    private var bookTimeline: Pair<MediaId, BookTimeline>? = null
    private var loggedChapter: Pair<MediaId, Int>? = null
    // One library read at a time while the timeline loads; ticks come from the main thread only.
    private var timelineLoading = false

    override fun onCreate() {
        super.onCreate()
        ListenLog.enabled = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        // A torrent stream may wait for peers before its first bytes, far past Media3's 8 s.
        // Podcast hosts and their tracking links often redirect from http to https and back.
        val http = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(STREAM_READ_TIMEOUT_MS)
            .setAllowCrossProtocolRedirects(true)
        val host = application as LibraryHost
        val checked = InsecureCheckDataSource.Factory(DefaultDataSource.Factory(this, http), host.queueItems::isUpgraded)
        val sources = DefaultMediaSourceFactory(ResolvingDataSource.Factory(checked, host.queueItems.resolver))
        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(sources)
            .setAudioAttributes(attributes(speech = false), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            // The skip buttons and a headset's rewind and fast-forward keys.
            .setSeekBackIncrementMs(SKIP_BACK_MS)
            .setSeekForwardIncrementMs(SKIP_FORWARD_MS)
            .build()
        exo = player
        session = MediaLibrarySession.Builder(this, player, Browsing(LibraryTree(host.library, host.queueItems), host))
            .build()
        watchChapters(host)
        scope.launch {
            skipSilence = ListenSettings(host.library).skipSilence
            withContext(Dispatchers.Main) { player.currentMediaItem?.let { apply(it, host) } }
        }
        // Here rather than in the app's controller, so it also covers Android Auto and resumption.
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                insecure = false
                bookTimeline = null
                // The sleep timer's pause at the end was for the item before. One that played to
                // its end is left alone: the pause fires and clears it there.
                if (player.pauseAtEndOfMediaItems && reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    player.pauseAtEndOfMediaItems = false
                    ListenLog.log("pause at end off")
                }
                mediaItem?.let { apply(it, host) }
                if (applied?.speech == true) {
                    ListenLog.log("play ${mediaItem?.mediaMetadata?.title} url=${mediaItem?.localConfiguration?.uri} at ${player.currentPosition} speed=${player.playbackParameters.speed}")
                }
                val part = mediaItem?.let { host.queueItems.entry(it.mediaId)?.item as? BookPart }
                if (part != null) {
                    ListenLog.log(
                        "part ${part.number + 1}/${player.mediaItemCount} \"${part.title}\" of ${part.bookId} at ${player.currentPosition} " +
                            "speed=${player.playbackParameters.speed}",
                    )
                }
            }

            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                if (applied?.speech == true && reason == Player.DISCONTINUITY_REASON_SEEK) {
                    ListenLog.log("seek from ${old.positionMs} to ${new.positionMs}")
                }
            }

            override fun onPlaybackParametersChanged(parameters: PlaybackParameters) {
                if (applied?.speech == true) ListenLog.log("speed ${parameters.speed} at ${player.currentPosition}")
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                    // Fired once: playing on goes through the next item as usual.
                    player.pauseAtEndOfMediaItems = false
                    ListenLog.log("sleep timer paused at end of item at ${player.currentPosition}")
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (applied?.speech == true) ListenLog.log("${if (isPlaying) "playing" else "paused"} at ${player.currentPosition}")
            }

            override fun onPlayerError(error: PlaybackException) {
                if (needsInsecureConnection(error)) {
                    insecure = true
                    publishExtras()
                }
                if (applied?.speech == true) ListenLog.log("error ${error.errorCodeName} insecure=$insecure at ${player.currentPosition}")
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (applied?.speech == true && state == Player.STATE_ENDED) ListenLog.log("ended at ${player.currentPosition}")
            }
        })
    }

    // Chapters change inside a part, where no player event says so: checked on each tick.
    private fun watchChapters(host: LibraryHost) {
        if (!ListenLog.enabled) return
        scope.launch(Dispatchers.Main) {
            while (isActive) {
                delay(CHAPTER_TICK_MS)
                logChapter(host)
            }
        }
    }

    private fun logChapter(host: LibraryHost) {
        val player = exo ?: return
        // Music and episodes cost one lookup a tick; only a book reads its queue and chapters.
        val part = player.currentMediaItem?.let { host.queueItems.entry(it.mediaId)?.item as? BookPart } ?: run {
            loggedChapter = null
            return
        }
        val book = part.bookId
        val timeline = bookTimeline?.takeIf { it.first == book }?.second ?: run {
            val items = (0 until player.mediaItemCount).map { host.queueItems.entry(player.getMediaItemAt(it).mediaId)?.item }
            if (timelineLoading) return
            val parts = items.filterIsInstance<BookPart>().takeIf { it.size == items.size } ?: return
            timelineLoading = true
            // Read off the main thread; a later tick logs.
            scope.launch {
                try {
                    val chapters = (host.library.item(book) as? Book)?.chapters.orEmpty()
                    bookTimeline = book to BookTimeline(parts.map { it.durationMs ?: 0 }, chapters)
                } finally {
                    withContext(Dispatchers.Main) { timelineLoading = false }
                }
            }
            return
        }
        val chapters = timeline.chapters
        val position = timeline.bookPosition(player.currentMediaItemIndex, player.currentPosition)
        val chapter = timeline.chapterAt(position)
        if (chapter < 0 || loggedChapter == book to chapter) return
        loggedChapter = book to chapter
        ListenLog.log(
            "chapter ${chapter + 1}/${chapters.size} \"${chapters[chapter].title}\" at book $position " +
                "(part ${player.currentMediaItemIndex + 1} at ${player.currentPosition}) playing=${player.isPlaying}",
        )
    }

    private fun attributes(speech: Boolean): AudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        // Speech pauses for another app's sound instead of ducking under it.
        .setContentType(if (speech) C.AUDIO_CONTENT_TYPE_SPEECH else C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    // Speed, attributes, skip silence and buttons follow the kind of item that starts.
    private fun apply(item: MediaItem, host: LibraryHost) {
        val player = exo ?: return
        val entry = host.queueItems.entry(item.mediaId) ?: return
        val next = ItemPlayback.of(entry.item, host.queueItems.speed(item.mediaId), skipSilence)
        val before = applied
        applied = next
        player.playbackParameters = PlaybackParameters(next.speed)
        player.skipSilenceEnabled = next.skipSilence
        if (before?.speech != next.speech) player.setAudioAttributes(attributes(next.speech), true)
        if (before?.skipButtons != next.skipButtons) {
            // An empty list restores the default buttons: previous and next.
            session?.setMediaButtonPreferences(if (next.skipButtons) skipButtons() else ImmutableList.of())
        }
        publishExtras()
    }

    private fun skipButtons(): ImmutableList<CommandButton> = ImmutableList.of(
        CommandButton.Builder(CommandButton.ICON_SKIP_BACK_15)
            .setPlayerCommand(Player.COMMAND_SEEK_BACK)
            .setDisplayName("Back 15 seconds")
            .setSlots(CommandButton.SLOT_BACK)
            .build(),
        CommandButton.Builder(CommandButton.ICON_SKIP_FORWARD_30)
            .setPlayerCommand(Player.COMMAND_SEEK_FORWARD)
            .setDisplayName("Forward 30 seconds")
            .setSlots(CommandButton.SLOT_FORWARD)
            .build(),
    )

    // The app's controller reads skip silence from here, since Media3 doesn't report it.
    private fun publishExtras() {
        session?.setSessionExtras(
            Bundle().apply {
                putBoolean(EXTRA_SKIP_SILENCE, exo?.skipSilenceEnabled == true)
                putBoolean(EXTRA_INSECURE, insecure)
            },
        )
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    // Swiping the app away keeps music playing, but a paused or empty player shouldn't linger.
    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        session?.run {
            player.release()
            release()
        }
        session = null
        exo = null
        super.onDestroy()
    }

    private inner class Browsing(private val tree: LibraryTree, private val host: LibraryHost) :
        MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                .add(SessionCommand(COMMAND_SKIP_SILENCE, Bundle.EMPTY))
                .add(SessionCommand(COMMAND_PAUSE_AT_END, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == COMMAND_PAUSE_AT_END) {
                val on = args.getBoolean(EXTRA_PAUSE_AT_END)
                exo?.pauseAtEndOfMediaItems = on
                ListenLog.log("pause at end ${if (on) "on" else "off"} at ${exo?.currentPosition}")
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction != COMMAND_SKIP_SILENCE) return super.onCustomCommand(session, controller, customCommand, args)
            skipSilence = args.getBoolean(EXTRA_SKIP_SILENCE)
            // Music never skips silence; the switch waits for the next spoken item.
            exo?.skipSilenceEnabled = skipSilence && applied?.speech == true
            ListenLog.log("skip silence ${exo?.skipSilenceEnabled}")
            publishExtras()
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(LibraryResult.ofItem(tree.root, params))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            LibraryResult.ofItemList(tree.children(parentId).page(page, pageSize), params)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
            tree.item(mediaId)?.let { LibraryResult.ofItem(it, null) }
                ?: LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = scope.future {
            session.notifySearchResultChanged(browser, query, tree.search(query).size, params)
            LibraryResult.ofVoid()
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            LibraryResult.ofItemList(tree.search(query).page(page, pageSize), params)
        }

        // The app's own controller sends items that already have a URI; browsers send node ids.
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaItemsWithStartPosition> {
            if (mediaItems.all { it.localConfiguration != null }) {
                return Futures.immediateFuture(MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs))
            }
            return scope.future {
                val (items, start) = tree.playable(mediaItems)
                MediaItemsWithStartPosition(items, start, C.TIME_UNSET)
            }
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> {
            if (mediaItems.all { it.localConfiguration != null }) return Futures.immediateFuture(mediaItems)
            return scope.future { tree.playable(mediaItems).first }
        }

        // Lets the car's play button resume the saved queue when the service starts cold.
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaItemsWithStartPosition> = scope.future {
            val saved = host.library.savedQueue()
                ?: return@future MediaItemsWithStartPosition(emptyList(), 0, C.TIME_UNSET)
            val items = host.queueItems.items(saved.tracks, lazy = true)
            val wanted = saved.tracks.getOrNull(saved.position.index)?.id
            val start = items.indexOfFirst { host.queueItems.entry(it.mediaId)?.item?.id == wanted }
            MediaItemsWithStartPosition(items, start.coerceAtLeast(0), if (start >= 0) saved.position.positionMs else 0)
        }
    }
}

private fun <T> List<T>.page(page: Int, size: Int): ImmutableList<T> =
    ImmutableList.copyOf(if (size <= 0 || size == Int.MAX_VALUE) this else drop(page * size).take(size))

private const val STREAM_READ_TIMEOUT_MS = 60_000
private const val SKIP_BACK_MS = 15_000L
private const val SKIP_FORWARD_MS = 30_000L
private const val CHAPTER_TICK_MS = 250L

/** Turns skip silence on or off; its argument is [EXTRA_SKIP_SILENCE]. */
internal const val COMMAND_SKIP_SILENCE = "ca.taibo.mediaplayer.SKIP_SILENCE"
internal const val EXTRA_SKIP_SILENCE = "skip_silence"

/** Pauses at the end of the current item, for the sleep timer; its argument is [EXTRA_PAUSE_AT_END]. */
internal const val COMMAND_PAUSE_AT_END = "ca.taibo.mediaplayer.PAUSE_AT_END"
internal const val EXTRA_PAUSE_AT_END = "pause_at_end"

/** Session extra: the current item needs an insecure connection, which the app doesn't allow. */
internal const val EXTRA_INSECURE = "insecure"
