package ca.taibo.mediaplayer

import android.app.Application
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.util.Log
import ca.taibo.mediaplayer.app.AppCore
import ca.taibo.mediaplayer.app.Platform
import ca.taibo.mediaplayer.app.VideoSetup
import ca.taibo.mediaplayer.app.buildAppCore
import ca.taibo.mediaplayer.cast.DlnaFinder
import ca.taibo.mediaplayer.cast.TrackPublisher
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.jellyfin.JellyfinApi
import ca.taibo.mediaplayer.library.FileArtworkStore
import ca.taibo.mediaplayer.library.LibraryScanner
import ca.taibo.mediaplayer.library.Media3ChapterReader
import ca.taibo.mediaplayer.library.RetrieverTagReader
import ca.taibo.mediaplayer.library.RetrieverVideoReader
import ca.taibo.mediaplayer.library.SafFolderReader
import ca.taibo.mediaplayer.library.SafUserFiles
import ca.taibo.mediaplayer.player.LibraryHost
import ca.taibo.mediaplayer.player.ListenLog
import ca.taibo.mediaplayer.player.Media3Player
import ca.taibo.mediaplayer.player.QueueItems
import ca.taibo.mediaplayer.player.VideoSession
import ca.taibo.mediaplayer.player.cast.GoogleCastFinder
import ca.taibo.mediaplayer.streaming.FileCache
import ca.taibo.mediaplayer.video.FileSample
import ca.taibo.mediaplayer.video.SubtitleLanguages
import ca.taibo.mediaplayer.video.FileTimingRecords
import ca.taibo.mediaplayer.video.pruneSubtitleFiles
import ca.taibo.mediaplayer.streaming.removeEpisodeFiles
import ca.taibo.mediaplayer.video.sampleChannel
import ca.taibo.mediaplayer.video.sampleFile
import ca.taibo.mediaplayer.video.sampleSource
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
    lateinit var folders: SafFolderReader
        private set
    override lateinit var queueItems: QueueItems
        private set
    /** The services both apps share. */
    lateinit var core: AppCore
        private set
    /** Plays movies and episodes, apart from the music player. */
    lateinit var video: VideoSession
        private set
    /** Finds new releases on GitHub and installs them. */
    lateinit var updater: ca.taibo.mediaplayer.app.update.Updater
        private set

    override fun onCreate() {
        super.onCreate()
        library = openMediaLibrary(this)
        folders = SafFolderReader(this)
        val scanner = LibraryScanner(
            library, folders, RetrieverTagReader(this), FileArtworkStore(ArtworkProvider.artworkDir(this)),
            RetrieverVideoReader(this),
            chapters = Media3ChapterReader(this),
            log = { Log.i("Library", it) },
            now = System::currentTimeMillis,
        )
        // Torrents and finished streams go on the storage the user's folders are on, as an SD card.
        val volume = mediaVolumeDir(this, library.folderList())
        Log.i("Storage", "Downloads work in $volume")
        val files = FileCache(File(volume, "media-cache"))
        if (volume != noBackupFilesDir) {
            // Torrents part-downloaded on internal storage start over on the card: their space comes back now.
            scope.launch(Dispatchers.IO) { File(noBackupFilesDir, "engine").deleteRecursively() }
        }
        // Clears episode downloads left by builds before #65; can go once no install predates it.
        scope.launch(Dispatchers.IO) { files.removeEpisodeFiles() }
        val locale = Locale.getDefault()
        val subtitleDir = File(noBackupFilesDir, "subtitles")
        ListenLog.enabled = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        core = buildAppCore(
            Platform(
                library = library,
                scanner = scanner,
                files = files,
                secrets = KeystoreSecrets(File(noBackupFilesDir, "secrets")),
                engineDir = File(volume, "engine").absolutePath,
                freeBytes = { volume.usableSpace.takeIf { volume.exists() } },
                catalogDir = File(noBackupFilesDir, "catalog").absolutePath,
                tmdbKey = BuildConfig.TMDB_API_KEY,
                scope = scope,
                // A casting bug logs instead of closing the app.
                castScope = CoroutineScope(
                    SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e("Casting", "casting failed", e) },
                ),
                unmetered = UnmeteredWatcher(this).unmetered,
                localPlayer = { sources, _ ->
                    queueItems = QueueItems(
                        { item -> sources.uri(item.id) },
                        { ArtworkProvider.share(this, it) },
                        { item -> sources.playable(item.id) != null },
                    )
                    Media3Player(this, queueItems)
                },
                castFinders = { castScope -> listOf(GoogleCastFinder(this, castScope), DlnaFinder(castScope)) },
                publisher = { sources, engine -> TrackPublisher(sources, engine, { contentMedia(this, it) }) },
                now = System::currentTimeMillis,
                userFiles = SafUserFiles(this),
                video = VideoSetup(
                    subtitleDefaults = SubtitleLanguages.defaultsFor(locale.language, locale.country),
                    openSubtitlesKey = BuildConfig.OPENSUBTITLES_API_KEY,
                    subtitleDir = subtitleDir.absolutePath,
                    sample = { uri, onServer -> sampleSource(uri, onServer, ::sampleVideo) },
                    // QA runs `adb shell run-as ca.taibo.mediaplayer.debug touch files/subtitles-quota-out` on a debug build.
                    forceQuotaOut = { BuildConfig.DEBUG && File(filesDir, "subtitles-quota-out").exists() },
                    today = { LocalDate.now().toEpochDay() },
                    session = { parts ->
                        VideoSession(
                            this, library, parts.music, parts.casting,
                            streamUri = parts.streamUri, streamSubtitles = parts.streamSubtitles, fromServer = parts.fromServer,
                        ).also { video = it }
                    },
                    speechAudio = MediaCodecSpeechAudio(this) { Log.i("SpeechAudio", it) },
                    timingRecords = FileTimingRecords(File(subtitleDir, "timing.properties")),
                ),
                server = JellyfinApi(Build.MODEL ?: "Android", BuildConfig.VERSION_NAME, ::videoFormats),
                log = { tag, message -> Log.i(tag, message) },
                listenLog = ListenLog::log,
                bookChapters = Media3ChapterReader(this),
            ),
        )
        updater = appUpdater(this, scope).also { it.start() }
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
