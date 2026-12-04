package ca.taibo.mediaplayer.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import org.jetbrains.skia.Image
import ca.taibo.mediaplayer.cast.Casting
import ca.taibo.mediaplayer.cast.DlnaFinder
import ca.taibo.mediaplayer.cast.TrackPublisher
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.loadStreamingEngine
import ca.taibo.mediaplayer.engine.nativeStreamer
import ca.taibo.mediaplayer.engine.fileDownload
import ca.taibo.mediaplayer.engine.openMusicCatalog
import ca.taibo.mediaplayer.engine.openPodcastCatalog
import ca.taibo.mediaplayer.engine.openVideoCatalog
import ca.taibo.mediaplayer.engine.startStreaming
import ca.taibo.mediaplayer.library.FileArtworkStore
import ca.taibo.mediaplayer.library.FileFolderReader
import ca.taibo.mediaplayer.library.JaudiotaggerChapterReader
import ca.taibo.mediaplayer.library.JaudiotaggerTagReader
import ca.taibo.mediaplayer.library.LibraryScanner
import ca.taibo.mediaplayer.library.Podcasts
import ca.taibo.mediaplayer.engine.ffi.AudioOutput
import ca.taibo.mediaplayer.playback.ListenProgress
import ca.taibo.mediaplayer.playback.PlayHistory
import ca.taibo.mediaplayer.playback.SleepTimer
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.QueueSaver
import ca.taibo.mediaplayer.playback.UnavailablePlayer
import ca.taibo.mediaplayer.streaming.AlbumResolver
import ca.taibo.mediaplayer.streaming.ArtistPhotos
import ca.taibo.mediaplayer.streaming.Discovery
import ca.taibo.mediaplayer.streaming.DiscoveryLog
import ca.taibo.mediaplayer.streaming.EpisodeDownloads
import ca.taibo.mediaplayer.streaming.FileCache
import ca.taibo.mediaplayer.streaming.MediaCache
import ca.taibo.mediaplayer.streaming.OfflineKeeper
import ca.taibo.mediaplayer.streaming.PodcastIndexAccess
import ca.taibo.mediaplayer.streaming.PreResolver
import ca.taibo.mediaplayer.streaming.PrivacySettings
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.streaming.StreamFollower
import ca.taibo.mediaplayer.streaming.StreamGate
import ca.taibo.mediaplayer.streaming.StreamRules
import ca.taibo.mediaplayer.streaming.TmdbAccess
import ca.taibo.mediaplayer.streaming.VideoMatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import ca.taibo.mediaplayer.ui.app.StreamingServices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import ca.taibo.mediaplayer.ui.app.App
import ca.taibo.mediaplayer.ui.app.AppServices
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ca.taibo.mediaplayer.engine.StreamException
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.streaming.PlaySource
import java.io.File
import javax.swing.JFileChooser

fun main() {
    val dataDir = File(System.getProperty("user.home"), ".media-player")
    val library = openMediaLibrary(File(dataDir, "media.db"))
    val folders = FileFolderReader()
    val scanner = LibraryScanner(
        library, folders, JaudiotaggerTagReader(), FileArtworkStore(File(dataDir, "artwork")),
        chapters = JaudiotaggerChapterReader(),
        log = { System.err.println("Library: $it") },
        now = System::currentTimeMillis,
    )
    val files = FileCache(File(dataDir, "media-cache"))
    val secrets = DpapiSecrets(File(dataDir, "secrets"))
    val privacy = PrivacySettings(library, secrets)
    val engine = runCatching { startStreaming(File(dataDir, "engine").absolutePath, privacy.mode()) }
    // Without the engine no torrent plays, so browsing lists files on the device only.
    if (engine.isFailure) library.setStreams(false)
    val sources = SourceResolver(library, engine.getOrNull(), files, System::currentTimeMillis)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val catalogDir = File(dataDir, "catalog").absolutePath
    val tmdb = TmdbAccess(secrets, builtInTmdbKey()) { openVideoCatalog(it, catalogDir) }
    VideoMatcher(library, tmdb::catalog, System::currentTimeMillis, tmdb.changed, onKey = tmdb::reportKey).follow(scope)
    // Podcasts need the engine library but not the torrent engine.
    val podcastIndex = PodcastIndexAccess(secrets, builtInKey("podcastindex.key"), builtInKey("podcastindex.secret")) { key, secret ->
        openPodcastCatalog(catalogDir, key, secret)
    }
    val podcasts = runCatching { podcastIndex.catalog() }.getOrNull()
        ?.let { Podcasts(library, podcastIndex::catalog, System::currentTimeMillis) }
    podcasts?.let { p -> scope.launch(Dispatchers.IO) { p.refreshAll() } }
    // The player comes after the cache, which must never evict what it plays.
    var playerRef: Player? = null
    var followerRef: StreamFollower? = null
    // Outside the engine, so downloaded episodes stay under the limit without it.
    val cache = MediaCache(
        library, engine.getOrNull(), files, System::currentTimeMillis,
        playing = { setOfNotNull(followerRef?.playingItem(), playerRef?.state?.value?.current?.item?.id) },
    )
    val streaming = engine.getOrNull()?.let {
        val resolver = AlbumResolver(library, it, sources, System::currentTimeMillis)
        val follower = StreamFollower(it, sources, cache, System::currentTimeMillis, resolver)
        followerRef = follower
        val keeper = OfflineKeeper(library, resolver, follower, sources, System::currentTimeMillis)
        // A desktop can't tell mobile data from Wi-Fi, so Wi-Fi only never pauses it.
        val rules = StreamRules(library, it, MutableStateFlow(true), detectsMobileData = false)
        val catalog = openMusicCatalog(catalogDir)
        val gate = StreamGate(library, it, rules.waitingForWifi).also { g -> g.follow(scope) }
        val log = DiscoveryLog(library, System::currentTimeMillis)
        val discovery = Discovery(library, catalog, it, resolver, log, System::currentTimeMillis)
        // Counted as unmetered, as the rules above do.
        val allowed = combine(follower.isStreaming, gate.trafficAllowed) { playing, open -> !playing && open }
            .stateIn(scope, SharingStarted.Eagerly, false)
        val preResolver = PreResolver(
            library, catalog, resolver, discovery, log, allowed, follower::busyHashes, System::currentTimeMillis,
        )
        preResolver.follow(scope)
        StreamingServices(it, catalog, sources, resolver, cache, keeper, follower, rules, privacy, preResolver)
    }
    // Without an audio device the library still browses; Settings says why nothing plays.
    val output = runCatching { AudioOutput() }
    val local = output.map { out ->
        DesktopPlayer(out, engine.getOrNull()?.nativeStreamer()) { track -> audioSource(sources, track.id) }
    }.getOrElse { UnavailablePlayer() }
    // Google Cast needs Google's sender SDK, which exists only for Android, so desktop casts to DLNA.
    val castScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val casting = Casting(local, listOf(DlnaFinder(castScope)), TrackPublisher(sources, engine.getOrNull()), castScope)
    val player = casting.player
    playerRef = player
    streaming?.let {
        it.rules.follow(scope)
        it.follower.follow(player, scope)
        it.keeper.follow(scope)
        ArtistPhotos(library, it.catalog).follow(scope)
    }
    // A desktop can't tell mobile data from Wi-Fi, so downloads never wait.
    val downloads = EpisodeDownloads(
        library, cache, File(files.dir, "downloads").absolutePath, MutableStateFlow(true), ::fileDownload,
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        enforce = { followerRef?.enforceCache() ?: cache.enforce(null, null) },
    )
    PlayHistory(library, System::currentTimeMillis).follow(player, scope)
    QueueSaver(library, System::currentTimeMillis).follow(player, scope)
    ListenProgress(library, System::currentTimeMillis).follow(player, scope)
    val services = AppServices(
        library = library,
        scanner = scanner,
        player = player,
        pickFolder = ::pickFolder,
        pickTextFile = ::pickTextFile,
        folderLabel = folders::label,
        // Desktop paths need no access grant.
        releaseFolder = {},
        now = System::currentTimeMillis,
        streaming = streaming,
        casting = casting,
        tmdb = tmdb,
        background = scope,
        podcasts = podcasts,
        podcastIndex = podcastIndex,
        downloads = downloads,
        // The audio output plays files and torrents, not web addresses.
        downloadBeforePlay = true,
        sleepTimer = SleepTimer(
            player, scope, System::currentTimeMillis,
            chaptersOf = { (library.item(it) as? Book)?.chapters.orEmpty() }, io = Dispatchers.IO,
        ),
    )
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "Media Player",
            icon = appIcon,
            state = rememberWindowState(width = 420.dp, height = 820.dp),
        ) {
            var about by remember { mutableStateOf(listOf("Checking the engine…")) }
            LaunchedEffect(Unit) {
                about = withContext(Dispatchers.IO) {
                    scanner.scan()
                    listOf(
                        runCatching { "Streaming engine ${loadStreamingEngine().version}" }
                            .getOrElse { "Streaming engine didn't load: ${it.cause?.message ?: it.message}" },
                    ) + listOfNotNull(
                        output.exceptionOrNull()?.let { "No audio output: ${it.message}" },
                        engine.exceptionOrNull()?.let { "Streaming is off: ${it.cause?.message ?: it.message}" },
                    )
                }
            }
            App(services, about)
        }
    }
}

// Written into the jar by the build; empty without a key.
private fun builtInTmdbKey(): String = builtInKey("tmdb.key")

private fun builtInKey(resource: String): String =
    Thread.currentThread().contextClassLoader.getResourceAsStream(resource)?.use { it.readBytes().decodeToString().trim() }.orEmpty()

/** A cached or local file, else the track's torrent stream once its torrent is added. */
private fun audioSource(sources: SourceResolver, id: MediaId): AudioSource? = when (val p = sources.playable(id)) {
    is PlaySource.Local -> AudioSource.File(p.path)
    is PlaySource.Stream -> {
        try {
            sources.ensureAdded(p.infoHash)
        } catch (e: StreamException) {
            throw IllegalStateException(e.message)
        }
        AudioSource.Stream(p.infoHash, p.file)
    }
    // The audio output plays files and torrents only, so an episode is downloaded before it plays.
    is PlaySource.Remote -> throw IllegalStateException("Download this episode to play it")
    null -> null
}

// Small text files only, such as a WireGuard configuration.
private suspend fun pickTextFile(): String? = withContext(Dispatchers.Main) {
    val chooser = JFileChooser()
    if (chooser.showOpenDialog(null) != JFileChooser.APPROVE_OPTION) return@withContext null
    val file = chooser.selectedFile
    withContext(Dispatchers.IO) { file.takeIf { it.length() <= MAX_TEXT_FILE }?.readText() }
}

private const val MAX_TEXT_FILE = 64 * 1024L

// Runs on Compose's main dispatcher, which is the Swing thread, as JFileChooser requires.
private suspend fun pickFolder(): String? = withContext(Dispatchers.Main) {
    val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }
    if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile.absolutePath else null
}

private val appIcon = BitmapPainter(
    Image.makeFromEncoded(
        Thread.currentThread().contextClassLoader.getResourceAsStream("icon.png")!!.use { it.readBytes() },
    ).toComposeImageBitmap(),
)
