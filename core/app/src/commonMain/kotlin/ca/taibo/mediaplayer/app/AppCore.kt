package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.cast.Casting
import ca.taibo.mediaplayer.cast.DeviceFinder
import ca.taibo.mediaplayer.cast.MediaPublisher
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.engine.BookCatalog
import ca.taibo.mediaplayer.engine.MusicCatalog
import ca.taibo.mediaplayer.engine.PrivacyMode
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.engine.openBookCatalog
import ca.taibo.mediaplayer.engine.openMusicCatalog
import ca.taibo.mediaplayer.engine.openSubtitleSearch
import ca.taibo.mediaplayer.engine.openVideoCatalog
import ca.taibo.mediaplayer.engine.startStreaming
import ca.taibo.mediaplayer.engine.subtitleHash
import ca.taibo.mediaplayer.jellyfin.MediaServer
import ca.taibo.mediaplayer.jellyfin.ServerApi
import ca.taibo.mediaplayer.library.ChapterReader
import ca.taibo.mediaplayer.library.LibraryScanner
import ca.taibo.mediaplayer.library.NoUserFiles
import ca.taibo.mediaplayer.library.UserFiles
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.playback.ListenProgress
import ca.taibo.mediaplayer.playback.PlayHistory
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.QueueSaver
import ca.taibo.mediaplayer.playback.SleepTimer
import ca.taibo.mediaplayer.playback.ServerStream
import ca.taibo.mediaplayer.playback.StreamSubtitle
import ca.taibo.mediaplayer.playback.VideoPlayback
import ca.taibo.mediaplayer.playback.VideoProgress
import ca.taibo.mediaplayer.music.AlbumResolver
import ca.taibo.mediaplayer.streaming.BookMatcher
import ca.taibo.mediaplayer.streaming.BookResolver
import ca.taibo.mediaplayer.music.ArtistPhotos
import ca.taibo.mediaplayer.streaming.CacheFiles
import ca.taibo.mediaplayer.music.Discovery
import ca.taibo.mediaplayer.music.DiscoveryLog
import ca.taibo.mediaplayer.video.FileSample
import ca.taibo.mediaplayer.streaming.MediaCache
import ca.taibo.mediaplayer.video.NextEpisodes
import ca.taibo.mediaplayer.music.OfflineKeeper
import ca.taibo.mediaplayer.video.OnlineSubtitles
import ca.taibo.mediaplayer.video.SpeechAudio
import ca.taibo.mediaplayer.video.MemoryTimingRecords
import ca.taibo.mediaplayer.video.SubtitleSyncer
import ca.taibo.mediaplayer.video.SubtitleTimingFixer
import ca.taibo.mediaplayer.video.TimingRecords
import ca.taibo.mediaplayer.video.releaseNameOf
import ca.taibo.mediaplayer.music.PreResolver
import ca.taibo.mediaplayer.streaming.PlaySource
import ca.taibo.mediaplayer.streaming.PrivacySettings
import ca.taibo.mediaplayer.streaming.SecretStore
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.streaming.StorageGuard
import ca.taibo.mediaplayer.streaming.StreamFollower
import ca.taibo.mediaplayer.streaming.StreamGate
import ca.taibo.mediaplayer.streaming.StreamRules
import ca.taibo.mediaplayer.video.StreamingVideoResolver
import ca.taibo.mediaplayer.video.ServerVideoResolver
import ca.taibo.mediaplayer.video.SubtitleLanguages
import ca.taibo.mediaplayer.video.TmdbAccess
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.video.TorrentSubtitles
import ca.taibo.mediaplayer.video.VideoMatcher
import ca.taibo.mediaplayer.video.VideoResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlin.jvm.Synchronized
import kotlinx.coroutines.launch

/** What an app supplies to [buildAppCore]: its storage, its players and what its device can tell. */
class Platform(
    val library: MediaLibrary,
    val scanner: LibraryScanner,
    val files: CacheFiles,
    val secrets: SecretStore,
    /** Where the engine keeps its torrents. */
    val engineDir: String,
    /** Free bytes where [engineDir] is; null where the platform can't tell, and nothing waits for space. */
    val freeBytes: () -> Long? = { null },
    /** Where the catalogs keep their answers. */
    val catalogDir: String,
    /** The TMDB key the build carries; blank without one. */
    val tmdbKey: String,
    /** Lives as long as the app. */
    val scope: CoroutineScope,
    /** Device and torrent calls block, so casting gets its own scope off the main thread. */
    val castScope: CoroutineScope,
    /** Whether the network is free to use; null where the device can't tell mobile data from Wi-Fi. */
    val unmetered: StateFlow<Boolean>?,
    /** Builds the player that plays on this device. */
    val localPlayer: (SourceResolver, Streaming?) -> Player,
    val castFinders: (CoroutineScope) -> List<DeviceFinder>,
    val publisher: (SourceResolver, Streaming?) -> MediaPublisher,
    val now: () -> Long,
    /** Movies and episodes; null where video can't play. */
    val video: VideoSetup? = null,
    /** Reaches the user's own media server, which plays movies and episodes; null where the app can't use one. */
    val server: ServerApi? = null,
    val log: (tag: String, message: String) -> Unit = { _, _ -> },
    val listenLog: (String) -> Unit = {},
    /** Starts the engine in a folder; tests swap it. */
    val startEngine: (dir: String, privacy: PrivacyMode) -> Streaming = ::startStreaming,
    /** Reads a streamed M4B's own chapters once cached; null where the platform can't. */
    val bookChapters: ChapterReader? = null,
    /** Deletes files in the user's folders when they ask; none where the platform can't. */
    val userFiles: UserFiles = NoUserFiles,
    /** Opens Open Library with its answers kept in a folder; tests swap it. */
    val openBooks: (cacheDir: String) -> BookCatalog = { openBookCatalog(it) },
)

/** What an app that plays video adds to [Platform]. */
class VideoSetup(
    /** Subtitle languages to start from, most wanted first. */
    val subtitleDefaults: List<String>,
    /** The OpenSubtitles key the build carries; blank without one. */
    val openSubtitlesKey: String,
    val subtitleDir: String,
    /** Reads both ends of a video file, for its subtitle hash. */
    val sample: (uri: String, onServer: Boolean) -> FileSample?,
    val forceQuotaOut: () -> Boolean = { false },
    val today: () -> Long,
    val session: (VideoSessionParts) -> VideoPlayback,
    /** Decodes a video's audio, to check subtitle timing against its speech; null where the platform can't. */
    val speechAudio: SpeechAudio? = null,
    /** What subtitle syncs found, kept so a file is synced once. */
    val timingRecords: TimingRecords = MemoryTimingRecords(),
)

/** What a platform's video player is built from. */
class VideoSessionParts(
    val music: Player,
    val casting: Casting,
    val streamUri: (MediaId) -> String?,
    /** The subtitle files the video's torrent or the user's server holds for it. */
    val streamSubtitles: (MediaId) -> Flow<List<StreamSubtitle>>,
    /** The user's server, for the URLs from [streamUri] that are its; null where the app can't use one. */
    val server: ServerStream?,
)

/** The online side: the catalog, the engine and what ties them to the library. */
class StreamingServices(
    val engine: Streaming,
    val catalog: MusicCatalog,
    val sources: SourceResolver,
    val resolver: AlbumResolver,
    /** Finds torrents for Open Library books. */
    val books: BookResolver,
    val cache: MediaCache,
    val keeper: OfflineKeeper,
    val follower: StreamFollower,
    val rules: StreamRules,
    val privacy: PrivacySettings,
    /** Suggests albums for the Music home row; null where it isn't set up. */
    val discovery: PreResolver? = null,
)

/** Movies and episodes: the player and what finds their streams and subtitles. */
class VideoServices(
    val playback: VideoPlayback,
    val subtitleLanguages: SubtitleLanguages,
    /** Null without an OpenSubtitles key. */
    val subtitles: OnlineSubtitles?,
    /** Finds sources for TMDB movies and episodes; null with neither the engine nor a server to use. */
    val resolver: VideoResolver?,
    val nextEpisodes: NextEpisodes,
    /** Syncs subtitles to the video's voices; null where the platform can't decode audio. */
    val sync: SubtitleSyncer? = null,
)

/** Everything behind the screens, wired the same way on every platform. */
class AppCore(
    val library: MediaLibrary,
    val scanner: LibraryScanner,
    /** Plays here or on a cast device, whichever the user picked. */
    val player: Player,
    val casting: Casting,
    val sources: SourceResolver,
    val tmdb: TmdbAccess,
    /** The user's media server; null where the app can't use one. */
    val server: MediaServer?,
    /** Open Library, opened on first use, which may block; null while it can't open. */
    val books: () -> BookCatalog?,
    val sleepTimer: SleepTimer,
    /** Null when the engine didn't load: the catalog and streaming stay hidden. */
    val streaming: StreamingServices?,
    val video: VideoServices?,
    /** Why the engine didn't load; null when it did. */
    val engineError: String?,
    val scope: CoroutineScope,
    val now: () -> Long,
    /** Deletes tracks, videos and books, from the user's folders or the cache. */
    val deleter: MediaDeleter,
)

/**
 * Opens a client on first use and keeps it. A failure, as when the engine library couldn't load,
 * gives null and is tried again on a use [retryMs] later, not on every use.
 */
internal class Reopening<T : Any>(private val now: () -> Long, private val retryMs: Long = 60_000, private val open: () -> T) {
    private var value: T? = null
    private var failedAt: Long? = null

    @Synchronized
    fun get(): T? {
        value?.let { return it }
        failedAt?.let { if (now() - it < retryMs) return null }
        return runCatching(open).onFailure { failedAt = now() }.getOrNull()?.also { value = it }
    }
}

/** Builds the services in the one order that works and starts their background work. */
fun buildAppCore(p: Platform): AppCore {
    val library = p.library
    val now = p.now
    val scope = p.scope
    val privacy = PrivacySettings(library, p.secrets)
    val tmdb = TmdbAccess(p.secrets, p.tmdbKey) { openVideoCatalog(it, p.catalogDir) }
    VideoMatcher(library, tmdb::catalog, now, tmdb.changed, onKey = tmdb::reportKey).follow(scope)
    // Open Library needs no key, so local books get its covers and descriptions by default.
    val bookCatalog = Reopening(now) { p.openBooks(p.catalogDir) }::get
    BookMatcher(library, bookCatalog, now).follow(scope)
    val started = runCatching { p.startEngine(p.engineDir, privacy.mode()) }
    val engine = started.getOrNull()
    val engineError = started.exceptionOrNull()?.let { it.cause?.message ?: it.message ?: "unknown error" }
    // Without the engine no torrent plays, so browsing lists files on the device only.
    if (engine == null) library.setStreams(false)
    // It plays only video, so it is there only where video plays.
    val server = p.server?.takeIf { p.video != null }?.let { api ->
        MediaServer(library, p.secrets, api, p.unmetered, scope, log = { p.log("MediaServer", it) })
    }
    val sources = SourceResolver(library, engine, p.files, server, now)
    val local = p.localPlayer(sources, engine)
    val casting = Casting(local, p.castFinders(p.castScope), p.publisher(sources, engine), p.castScope)
    val player = casting.player

    val subtitleLanguages = p.video?.let { SubtitleLanguages(library, it.subtitleDefaults) }
    val playback = p.video?.let { setup ->
        val torrentSubtitles = engine?.let {
            TorrentSubtitles(library, it, sources, subtitleLanguages!!::get, log = { m -> p.log("TorrentSubtitles", m) })
        }
        setup.session(
            VideoSessionParts(
                player, casting, sources::uri,
                streamSubtitles = { id -> merge(torrentSubtitles?.forVideo(id) ?: emptyFlow(), server?.subtitles(id) ?: emptyFlow()) },
                server = server,
            ),
        )
    }

    // The cache and the follower need each other; the follower comes second, as does the book resolver.
    var followerRef: StreamFollower? = null
    var booksRef: BookResolver? = null
    // Outside the engine, so cached files stay under the limit without it. What plays is never evicted.
    val cache = MediaCache(
        library, engine, p.files, now, log = { p.log("MediaCache", it) },
        playing = { setOfNotNull(followerRef?.playingItem(), player.state.value.current?.item?.id) },
        admitted = { id, path -> booksRef?.let { books -> scope.launch(Dispatchers.IO) { books.cached(id, path) } } },
    )
    // Kept downloads land in the user's folders for their kind; the torrent goes once one is saved.
    val downloads = DownloadFolders(
        library, p.userFiles, scope, now,
        saved = { scope.launch(Dispatchers.Default) { followerRef?.enforceCache() } },
        log = { p.log("DownloadFolders", it) },
    )
    // Downloads kept before they went to folders move there, unless they play now.
    scope.launch(Dispatchers.IO) { runCatching { downloads.moveCached(setOfNotNull(player.state.value.current?.item?.id)) } }
    var videoResolver: StreamingVideoResolver? = null
    val streaming = engine?.let {
        val resolver = AlbumResolver(library, engine, sources, now)
        val bookResolver = BookResolver(library, engine, sources, now, p.bookChapters, log = p.listenLog)
        booksRef = bookResolver
        // A stall moves a TMDB video to its next torrent, a track to its album's.
        val follower = StreamFollower(
            engine, sources, cache, now,
            fallback = { id, hash ->
                val videos = videoResolver
                if (videos != null && TmdbIds.isVideo(id)) videos.replace(id, hash) else resolver.replace(id, hash)
            },
            log = { m -> p.log("StreamFollower", m) },
            toFolder = { id, path -> downloads.offer(id, path) { i, f -> cache.admit(i, f, pinned = true) } },
        )
        followerRef = follower
        val keeper = OfflineKeeper(
            library, resolver, follower, sources, bookResolver,
            findVideo = { id -> TmdbIds.targetOf(id)?.let { videoResolver?.findTorrent(it) } },
            now = now,
        )
        // Where mobile data can't be told from Wi-Fi, Wi-Fi only never pauses anything.
        val unmetered = p.unmetered ?: MutableStateFlow(true)
        val storage = StorageGuard(p.freeBytes)
        val rules = StreamRules(library, engine, unmetered, detectsMobileData = p.unmetered != null, storageLow = storage.low)
        val catalog = openMusicCatalog(p.catalogDir)
        val gate = StreamGate(library, engine, rules.waitingForWifi)
        val log = DiscoveryLog(library, now)
        val discovery = Discovery(library, catalog, engine, resolver, log, now)
        // Background checks use Wi-Fi only, whatever the Wi-Fi only setting says.
        val allowed = combine(unmetered, follower.isStreaming, gate.trafficAllowed) { free, playing, open -> free && !playing && open }
            .stateIn(scope, SharingStarted.Eagerly, false)
        val preResolver = PreResolver(library, catalog, resolver, discovery, log, allowed, follower::busyHashes, now)
        if (playback != null) {
            videoResolver = StreamingVideoResolver(
                library, engine, sources, tmdb::catalog, now, allowed, follower::busyHashes,
                log = { m -> p.log("VideoResolver", m) },
                evict = { id -> cache.forget(id, follower.playingItem()) },
            )
        }
        storage.follow(scope)
        rules.follow(scope)
        gate.follow(scope)
        preResolver.follow(scope)
        follower.follow(player, scope, playback)
        keeper.follow(scope)
        ArtistPhotos(library, catalog).follow(scope)
        StreamingServices(engine, catalog, sources, resolver, bookResolver, cache, keeper, follower, rules, privacy, preResolver)
    }

    val video = p.video?.let { setup ->
        val subtitles = OnlineSubtitles(
            library, setup.openSubtitlesKey, ::openSubtitleSearch, subtitleLanguages!!, tmdb::catalog,
            sample = { setup.sample(it, server?.owns(it) == true) }, hash = { subtitleHash(it.size, it.head, it.tail) },
            dir = setup.subtitleDir, now = now, forceQuotaOut = setup.forceQuotaOut,
            // A torrent stream is hashed through its loopback URL, so OpenSubtitles can say which subtitles are in sync.
            locate = { id -> sources.fileUri(id) },
            // The server's copy may be another release than the torrent's.
            releaseName = { id -> if (sources.playable(id) is PlaySource.Server) null else releaseNameOf(library, engine, id) },
        )
        val videoPlayer = playback!!
        val sync = setup.speechAudio?.let { audio ->
            val fixer = SubtitleTimingFixer(audio, locate = { id -> sources.fileUri(id) }, log = { m -> p.log("SubtitleTiming", m) })
            SubtitleSyncer(
                fixer, setup.timingRecords, scope,
                // The fixed file replaces the shown one where it plays; the video doesn't stop.
                reload = { id, path -> if (videoPlayer.state.value.item?.id == id) videoPlayer.showSubtitle(path) },
                log = { m -> p.log("SubtitleTiming", m) },
            )
        }
        val resolver = videoResolver ?: server?.let { ServerVideoResolver(library, sources) { it.account.value != null } }
        val nextEpisodes = NextEpisodes(
            library, setup.today, tmdb::catalog, resolver, streaming?.follower,
            log = { m -> p.log("NextEpisodes", m) },
        )
        VideoProgress(library, now).follow(videoPlayer, scope)
        server?.follow(videoPlayer.state.map { it.item?.id })
        VideoServices(videoPlayer, subtitleLanguages, subtitles.takeIf { it.available }, resolver, nextEpisodes, sync)
    }

    PlayHistory(library, now).follow(player, scope)
    QueueSaver(library, now).follow(player, scope)
    ListenProgress(library, now).follow(player, scope)
    val sleepTimer = SleepTimer(
        player, scope, now, log = p.listenLog,
        chaptersOf = { (library.item(it) as? Book)?.chapters.orEmpty() }, io = Dispatchers.IO,
    )
    val deleter = MediaDeleter(
        library, p.userFiles, cache, engine?.let { e -> { hash: String -> e.remove(hash) } }, now,
        // On the scope's own thread, where the players are driven.
        release = { ids -> withContext(scope.coroutineContext.minusKey(Job)) { release(ids, player, playback) }; streaming?.follower?.cancel(ids) },
        busyTorrents = { streaming?.follower?.busyHashes().orEmpty() },
        log = { p.log("MediaDeleter", it) },
    )
    return AppCore(
        library, p.scanner, player, casting, sources, tmdb, server, bookCatalog, sleepTimer, streaming, video, engineError, scope, now, deleter,
    )
}

/** Stops [ids] in the music player and the video, and takes them out of the queue. */
private fun release(ids: Set<MediaId>, player: Player, video: VideoPlayback?) {
    val state = player.state.value
    val current = state.current?.item
    if (current != null && (current.id in ids || (current as? BookPart)?.bookId in ids)) {
        player.stop()
    } else {
        state.queue.filter { it.item.id in ids }.forEach(player::remove)
    }
    if (video != null && video.state.value.item?.id in ids) video.close()
}
