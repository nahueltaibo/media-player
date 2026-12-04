package ca.taibo.mediaplayer

import android.app.Application
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.util.Log
import ca.taibo.mediaplayer.cast.Casting
import ca.taibo.mediaplayer.cast.DlnaFinder
import ca.taibo.mediaplayer.cast.TrackPublisher
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.openMusicCatalog
import ca.taibo.mediaplayer.engine.openSubtitleSearch
import ca.taibo.mediaplayer.engine.openVideoCatalog
import ca.taibo.mediaplayer.engine.startStreaming
import ca.taibo.mediaplayer.engine.subtitleHash
import ca.taibo.mediaplayer.library.FileArtworkStore
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.library.LibraryScanner
import ca.taibo.mediaplayer.library.Media3ChapterReader
import ca.taibo.mediaplayer.library.RetrieverTagReader
import ca.taibo.mediaplayer.library.RetrieverVideoReader
import ca.taibo.mediaplayer.library.SafFolderReader
import ca.taibo.mediaplayer.playback.ListenProgress
import ca.taibo.mediaplayer.playback.PlayHistory
import ca.taibo.mediaplayer.playback.SleepTimer
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.QueueSaver
import ca.taibo.mediaplayer.playback.VideoProgress
import ca.taibo.mediaplayer.player.LibraryHost
import ca.taibo.mediaplayer.player.ListenLog
import ca.taibo.mediaplayer.player.Media3Player
import ca.taibo.mediaplayer.player.QueueItems
import ca.taibo.mediaplayer.player.VideoSession
import ca.taibo.mediaplayer.player.cast.GoogleCastFinder
import ca.taibo.mediaplayer.streaming.AlbumResolver
import ca.taibo.mediaplayer.streaming.ArtistPhotos
import ca.taibo.mediaplayer.streaming.Discovery
import ca.taibo.mediaplayer.streaming.DiscoveryLog
import ca.taibo.mediaplayer.streaming.FileCache
import ca.taibo.mediaplayer.streaming.FileSample
import ca.taibo.mediaplayer.streaming.MediaCache
import ca.taibo.mediaplayer.streaming.NextEpisodes
import ca.taibo.mediaplayer.streaming.OfflineKeeper
import ca.taibo.mediaplayer.streaming.OnlineSubtitles
import ca.taibo.mediaplayer.streaming.PreResolver
import ca.taibo.mediaplayer.streaming.PrivacySettings
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.streaming.StreamFollower
import ca.taibo.mediaplayer.streaming.StreamGate
import ca.taibo.mediaplayer.streaming.StreamRules
import ca.taibo.mediaplayer.streaming.StreamingVideoResolver
import ca.taibo.mediaplayer.streaming.SubtitleLanguages
import ca.taibo.mediaplayer.streaming.TmdbAccess
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.streaming.removeEpisodeFiles
import ca.taibo.mediaplayer.streaming.TorrentSubtitles
import ca.taibo.mediaplayer.streaming.VideoMatcher
import ca.taibo.mediaplayer.streaming.VideoResolver
import ca.taibo.mediaplayer.streaming.pruneSubtitleFiles
import ca.taibo.mediaplayer.streaming.sampleChannel
import ca.taibo.mediaplayer.streaming.sampleFile
import ca.taibo.mediaplayer.ui.app.StreamingServices
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.time.LocalDate
import java.util.Locale

/** Holds what outlives an activity: the library, the scanner and the player. */
class MediaPlayerApp : Application(), LibraryHost {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    override lateinit var library: MediaLibrary
        private set
    lateinit var scanner: LibraryScanner
        private set
    lateinit var folders: SafFolderReader
        private set
    override lateinit var queueItems: QueueItems
        private set
    /** Plays here or on a cast device, whichever the user picked. */
    lateinit var player: Player
        private set
    lateinit var casting: Casting
        private set
    /** Pauses books and music later; it isn't kept across restarts. */
    lateinit var sleepTimer: SleepTimer
        private set
    /** Null when the engine didn't load; the app then plays local music only. */
    var streaming: StreamingServices? = null
        private set
    /** Plays movies and episodes, apart from the music player. */
    lateinit var video: VideoSession
        private set
    var streamingError: String? = null
        private set
    /** The video catalog's key and catalog; matching runs whenever it has a key. */
    lateinit var tmdb: TmdbAccess
        private set
    lateinit var subtitleLanguages: SubtitleLanguages
        private set
    /** "Search online…" for subtitles; off when the build has no OpenSubtitles key. */
    lateinit var subtitles: OnlineSubtitles
        private set
    /** Finds torrents for TMDB movies and episodes; null without the engine. */
    var videoResolver: VideoResolver? = null
        private set
    lateinit var nextEpisodes: NextEpisodes
        private set

    override fun onCreate() {
        super.onCreate()
        library = openMediaLibrary(this)
        folders = SafFolderReader(this)
        scanner = LibraryScanner(
            library, folders, RetrieverTagReader(this), FileArtworkStore(ArtworkProvider.artworkDir(this)),
            RetrieverVideoReader(this),
            chapters = Media3ChapterReader(this),
            log = { Log.i("Library", it) },
            now = System::currentTimeMillis,
        )
        val files = FileCache(File(noBackupFilesDir, "media-cache"))
        // Clears episode downloads left by builds before #65; can go once no install predates it.
        scope.launch(Dispatchers.IO) { files.removeEpisodeFiles() }
        val secrets = KeystoreSecrets(File(noBackupFilesDir, "secrets"))
        val privacy = PrivacySettings(library, secrets)
        val catalogDir = File(noBackupFilesDir, "catalog").absolutePath
        tmdb = TmdbAccess(secrets, BuildConfig.TMDB_API_KEY) { openVideoCatalog(it, catalogDir) }
        val locale = Locale.getDefault()
        subtitleLanguages = SubtitleLanguages(library, SubtitleLanguages.defaultsFor(locale.language, locale.country))
        val subtitleDir = File(noBackupFilesDir, "subtitles")
        subtitles = OnlineSubtitles(
            library, BuildConfig.OPENSUBTITLES_API_KEY, ::openSubtitleSearch, subtitleLanguages, tmdb::catalog,
            sample = ::sampleVideo, hash = { subtitleHash(it.size, it.head, it.tail) },
            dir = subtitleDir.absolutePath, now = System::currentTimeMillis,
            // QA runs `adb shell run-as ca.taibo.mediaplayer.debug touch files/subtitles-quota-out` on a debug build.
            forceQuotaOut = { BuildConfig.DEBUG && File(filesDir, "subtitles-quota-out").exists() },
        )
        VideoMatcher(library, tmdb::catalog, System::currentTimeMillis, tmdb.changed, onKey = tmdb::reportKey).follow(scope)
        val engine = runCatching { startStreaming(File(noBackupFilesDir, "engine").absolutePath, privacy.mode()) }
            .onFailure { streamingError = it.cause?.message ?: it.message }
            .getOrNull()
        // Without the engine no torrent plays, so browsing lists files on the device only.
        if (engine == null) library.setStreams(false)
        val sources = SourceResolver(library, engine, files, System::currentTimeMillis)
        queueItems = QueueItems(
            { item -> sources.uri(item.id) },
            { ArtworkProvider.share(this, it) },
            { item -> sources.playable(item.id) != null },
        )
        val local = Media3Player(this, queueItems)
        // Device and torrent calls block, so casting runs off the main thread.
        // A casting bug logs instead of closing the app.
        val castScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e("Casting", "casting failed", e) },
        )
        val publisher = TrackPublisher(sources, engine, { contentMedia(this, it) })
        casting = Casting(local, listOf(GoogleCastFinder(this, castScope), DlnaFinder(castScope)), publisher, castScope)
        player = casting.player
        val torrentSubtitles = engine?.let {
            TorrentSubtitles(library, it, sources, subtitleLanguages::get, log = { m -> Log.i("TorrentSubtitles", m) })
        }
        video = VideoSession(
            this, library, player, casting, streamUri = sources::uri,
            torrentSubtitles = { torrentSubtitles?.forVideo(it) ?: emptyFlow() },
        )
        val unmetered = UnmeteredWatcher(this).unmetered
        var followerRef: StreamFollower? = null
        // What plays is never evicted: a video through the follower, anything in the music player.
        val cache = MediaCache(
            library, engine, files, System::currentTimeMillis, log = { Log.i("MediaCache", it) },
            playing = { setOfNotNull(followerRef?.playingItem(), player.state.value.current?.item?.id) },
        )
        if (engine != null) {
            val resolver = AlbumResolver(library, engine, sources, System::currentTimeMillis)
            lateinit var videos: StreamingVideoResolver
            // A stall moves a TMDB video to its next torrent, a track to its album's.
            val follower = StreamFollower(
                engine, sources, cache, System::currentTimeMillis,
                fallback = { id, hash -> if (TmdbIds.isVideo(id)) videos.replace(id, hash) else resolver.replace(id, hash) },
                log = { Log.i("StreamFollower", it) },
            )
            followerRef = follower
            val keeper = OfflineKeeper(library, resolver, follower, sources, System::currentTimeMillis)
            val rules = StreamRules(library, engine, unmetered, detectsMobileData = true)
            val catalog = openMusicCatalog(catalogDir)
            val gate = StreamGate(library, engine, rules.waitingForWifi)
            val log = DiscoveryLog(library, System::currentTimeMillis)
            val discovery = Discovery(library, catalog, engine, resolver, log, System::currentTimeMillis)
            // Background checks use Wi-Fi only, whatever the Wi-Fi only setting says.
            val allowed = combine(unmetered, follower.isStreaming, gate.trafficAllowed) { free, playing, open -> free && !playing && open }
                .stateIn(scope, SharingStarted.Eagerly, false)
            val preResolver = PreResolver(
                library, catalog, resolver, discovery, log, allowed, follower::busyHashes, System::currentTimeMillis,
            )
            videos = StreamingVideoResolver(
                library, engine, sources, tmdb::catalog, System::currentTimeMillis, allowed, follower::busyHashes,
                log = { Log.i("VideoResolver", it) },
                evict = { cache.forget(it, follower.playingItem()) },
            )
            videoResolver = videos
            streaming = StreamingServices(engine, catalog, sources, resolver, cache, keeper, follower, rules, privacy, preResolver)
            rules.follow(scope)
            gate.follow(scope)
            preResolver.follow(scope)
            follower.follow(player, scope, video)
            keeper.follow(scope)
            ArtistPhotos(library, catalog).follow(scope)
        }
        nextEpisodes = NextEpisodes(
            library, today = { LocalDate.now().toEpochDay() }, tmdb::catalog, videoResolver, streaming?.follower,
            log = { Log.i("NextEpisodes", it) },
        )
        PlayHistory(library, System::currentTimeMillis).follow(player, scope)
        QueueSaver(library, System::currentTimeMillis).follow(player, scope)
        VideoProgress(library, System::currentTimeMillis).follow(video, scope)
        ListenProgress(library, System::currentTimeMillis).follow(player, scope)
        ListenLog.enabled = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        sleepTimer = SleepTimer(
            player, scope, System::currentTimeMillis, log = ListenLog::log,
            chaptersOf = { (library.item(it) as? Book)?.chapters.orEmpty() }, io = Dispatchers.IO,
        )
        // Catches files added or changed while the app was closed; only those get read.
        scope.launch(Dispatchers.Default) {
            // A folder that couldn't be read drops its videos for now; their downloads wait for the next launch.
            if (scanner.scan().unreachable == 0) pruneSubtitleFiles(library, subtitleDir, System.currentTimeMillis())
        }
    }

    // Folders the user picks are document URIs; the file hash needs both ends of the file.
    private fun sampleVideo(path: String): FileSample? =
        if (path.startsWith("/")) {
            sampleFile(path)
        } else {
            contentResolver.openFileDescriptor(Uri.parse(path), "r")?.use { fd ->
                FileInputStream(fd.fileDescriptor).use { sampleChannel(it.channel) }
            }
        }
}
