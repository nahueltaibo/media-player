package ca.taibo.mediaplayer.player

import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import ca.taibo.mediaplayer.app.AppGraph
import ca.taibo.mediaplayer.app.ArtworkRef
import ca.taibo.mediaplayer.library.key
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.search.MergedSong
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** Implemented by the Application so the service shares the app's graph. */
interface GraphOwner {
    val graph: AppGraph
}

fun Song.toMediaItem(mediaId: String = key): MediaItem = MediaItem.Builder()
    .setMediaId(mediaId)
    .setUri(songUri(mediaId))
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album)
            .setGenre(genre)
            .setArtworkUri(artworkUrl?.let(android.net.Uri::parse))
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .build(),
    )
    .build()

/** Session metadata crosses Binder, which caps transactions near 1 MB, so covers go as small JPEGs. */
private fun sessionSized(bytes: ByteArray, maxPx: Int = 512): ByteArray? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) sample *= 2
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
}

/**
 * Background playback, the lock screen and notification controls, and the
 * Android Auto browse tree, all through one Media3 session.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private lateinit var graph: AppGraph
    private lateinit var cache: ResolvedCache
    private var session: MediaLibrarySession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        graph = (application as GraphOwner).graph
        cache = ResolvedCache(graph)
        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(SongDataSource.Factory(this, graph, cache)))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                releaseUnused(player)
                val id = mediaItem?.mediaId ?: return
                // Attaching artwork or switching a song's source replaces its item; neither is a new play.
                val replaced = id == lastRecorded || id == graph.queueSongs.switchedTo.value
                if (replaced && reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) return
                lastRecorded = id
                val context = graph.queueSongs.context.value
                graph.queueSongs[songKeyOf(id)]?.let { song ->
                    scope.launch { runCatching { graph.library.recordPlay(song.primary, context) } }
                    attachArtwork(player, id, song.primary)
                }
            }

            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) = releaseUnused(player)
        })
        session = MediaLibrarySession.Builder(this, player, LibraryCallback()).build()
    }

    private var lastRecorded: String? = null

    /** Releases sources of items no longer queued or already played. */
    private fun releaseUnused(player: Player) {
        val keep = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }.toSet()
        cache.releaseAllExcept(keep - keysBefore(player))
    }

    /**
     * Puts the cover into the current item's metadata, so the lock screen, notification and
     * Android Auto show it. Only metadata changes, so playback isn't interrupted.
     */
    private fun attachArtwork(player: Player, mediaId: String, song: Song) {
        if (player.currentMediaItem?.mediaMetadata?.artworkData != null) return
        scope.launch {
            val bytes = withContext(Dispatchers.Default) { graph.artwork.load(ArtworkRef.of(song))?.let(::sessionSized) } ?: return@launch
            val index = player.currentMediaItemIndex
            val item = player.currentMediaItem?.takeIf { it.mediaId == mediaId } ?: return@launch
            val metadata = item.mediaMetadata.buildUpon().setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER).build()
            player.replaceMediaItem(index, item.buildUpon().setMediaMetadata(metadata).build())
        }
    }

    /** Items already played are released, so finished torrents can be kept. */
    private fun keysBefore(player: Player): Set<String> =
        (0 until player.currentMediaItemIndex).map { player.getMediaItemAt(it).mediaId }.toSet()

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: android.content.Intent?) {
        val player = session?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        session?.run {
            player.release()
            release()
        }
        session = null
        scope.cancel()
        super.onDestroy()
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {
        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(LibraryResult.ofItem(folder(ROOT, "Media Player"), params))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            val items = when {
                parentId == ROOT -> listOf(folder(RECENT, "Recently played"), folder(PLAYLISTS, "Playlists"), folder(SONGS, "All songs"))
                parentId == RECENT -> playable(graph.library.recentlyPlayed(50).first())
                parentId == SONGS -> playable(graph.library.songs.first())
                parentId == PLAYLISTS -> graph.library.playlists.first().map { folder("$PLAYLIST_PREFIX${it.id}", it.name) }
                parentId.startsWith(PLAYLIST_PREFIX) ->
                    playable(graph.library.playlistSongs(parentId.removePrefix(PLAYLIST_PREFIX).toLong()).first())
                else -> emptyList()
            }
            val from = (page * pageSize).coerceAtMost(items.size)
            LibraryResult.ofItemList(ImmutableList.copyOf(items.subList(from, (from + pageSize).coerceAtMost(items.size))), params)
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(
            // Items from the browse tree arrive without a URI; give them one.
            mediaItems.map { item -> item.buildUpon().setUri(songUri(item.mediaId)).build() }.toMutableList(),
        )

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            scope.launch {
                val outcome = graph.search.search(ca.taibo.mediaplayer.model.SearchQuery(query))
                graph.queueSongs.put(outcome.songs)
                session.notifySearchResultChanged(browser, query, outcome.songs.size, params)
            }
            return Futures.immediateFuture(LibraryResult.ofVoid())
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            val songs = graph.search.search(ca.taibo.mediaplayer.model.SearchQuery(query)).songs
            graph.queueSongs.put(songs)
            LibraryResult.ofItemList(ImmutableList.copyOf(songs.take(pageSize).map { it.primary.toMediaItem() }), params)
        }
    }

    private fun playable(songs: List<Song>): List<MediaItem> {
        graph.queueSongs.put(songs.map { MergedSong(listOf(it)) })
        return songs.map { it.toMediaItem() }
    }

    private fun folder(id: String, title: String) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setIsBrowsable(true).setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build(),
        )
        .build()

    private companion object {
        const val ROOT = "root"
        const val RECENT = "recent"
        const val PLAYLISTS = "playlists"
        const val SONGS = "songs"
        const val PLAYLIST_PREFIX = "playlist:"
    }
}
