package ca.taibo.mediaplayer.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import ca.taibo.mediaplayer.library.DesktopUserFiles
import ca.taibo.mediaplayer.playback.Player
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import org.jetbrains.skia.Image
import ca.taibo.mediaplayer.cast.DlnaFinder
import ca.taibo.mediaplayer.cast.TrackPublisher
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.loadStreamingEngine
import ca.taibo.mediaplayer.engine.nativeStreamer
import ca.taibo.mediaplayer.jellyfin.JellyfinApi
import ca.taibo.mediaplayer.library.FileArtworkStore
import ca.taibo.mediaplayer.library.FileFolderReader
import ca.taibo.mediaplayer.library.JaudiotaggerChapterReader
import ca.taibo.mediaplayer.library.JaudiotaggerTagReader
import ca.taibo.mediaplayer.library.LibraryScanner
import ca.taibo.mediaplayer.library.torrentDir
import ca.taibo.mediaplayer.engine.ffi.AudioOutput
import ca.taibo.mediaplayer.playback.UnavailablePlayer
import ca.taibo.mediaplayer.streaming.FileCache
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.streaming.removeEpisodeFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import ca.taibo.mediaplayer.ui.app.App
import ca.taibo.mediaplayer.ui.app.AppServices
import ca.taibo.mediaplayer.ui.app.Pickers
import ca.taibo.mediaplayer.ui.app.SelectionKeys
import ca.taibo.mediaplayer.app.Platform
import ca.taibo.mediaplayer.app.buildAppCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ca.taibo.mediaplayer.engine.StreamException
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.streaming.PlaySource
import ca.taibo.mediaplayer.app.VideoSetup
import ca.taibo.mediaplayer.desktop.video.MpvSpeechAudio
import ca.taibo.mediaplayer.desktop.video.MpvVideoReader
import ca.taibo.mediaplayer.desktop.video.MpvVideoSession
import ca.taibo.mediaplayer.desktop.video.VideoKeys
import ca.taibo.mediaplayer.desktop.video.VideoSurface
import ca.taibo.mediaplayer.desktop.video.WindowFullscreen
import ca.taibo.mediaplayer.ui.app.VideoUi
import ca.taibo.mediaplayer.ui.design.TextEntry
import ca.taibo.mediaplayer.video.SubtitleLanguages
import ca.taibo.mediaplayer.video.FileTimingRecords
import ca.taibo.mediaplayer.video.pruneSubtitleFiles
import ca.taibo.mediaplayer.video.fallbackTmdbKey
import ca.taibo.mediaplayer.video.sampleFile
import ca.taibo.mediaplayer.video.sampleSource
import java.io.File
import java.time.LocalDate
import java.util.Locale
import javax.swing.JFileChooser
import javax.swing.plaf.basic.BasicFileChooserUI

fun main() {
    val dataDir = File(System.getProperty("user.home"), ".media-player")
    val subtitleDir = File(dataDir, "subtitles")
    var video: MpvVideoSession? = null
    val library = openMediaLibrary(File(dataDir, "media.db"))
    val folders = FileFolderReader()
    val scanner = LibraryScanner(
        library, folders, JaudiotaggerTagReader(), FileArtworkStore(File(dataDir, "artwork")),
        video = MpvVideoReader(),
        chapters = JaudiotaggerChapterReader(),
        log = { System.err.println("Library: $it") },
        now = System::currentTimeMillis,
    )
    val files = FileCache(File(dataDir, "media-cache"))
    // Torrents download inside the user's media folder, on the drive they picked. Read at launch.
    val engineDir = torrentDir(library.folderList(), File(dataDir, "engine"))
    System.err.println("Storage: torrents work in $engineDir")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // Clears episode downloads left by builds before #65; can go once no install predates it.
    scope.launch(Dispatchers.IO) { files.removeEpisodeFiles() }
    // Torrents part-downloaded in the profile folder start over in the media folder: their space comes back now.
    if (engineDir != File(dataDir, "engine")) scope.launch(Dispatchers.IO) { File(dataDir, "engine").deleteRecursively() }
    // Without an audio device the library still browses; Settings says why nothing plays.
    val output = runCatching { AudioOutput() }
    val core = buildAppCore(
        Platform(
            library = library,
            scanner = scanner,
            files = files,
            secrets = DpapiSecrets(File(dataDir, "secrets")),
            engineDir = engineDir.absolutePath,
            freeBytes = { engineDir.usableSpace.takeIf { engineDir.exists() } },
            catalogDir = File(dataDir, "catalog").absolutePath,
            // A key saved in Settings still wins over this one.
            tmdbKey = fallbackTmdbKey(System.getenv("TMDB_API_KEY"), builtInTmdbKey()),
            scope = scope,
            castScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            // A desktop can't tell mobile data from Wi-Fi.
            unmetered = null,
            localPlayer = { sources, engine ->
                output.map { out -> DesktopPlayer(out, engine?.nativeStreamer()) { track -> audioSource(sources, track.id) } }
                    .getOrElse { UnavailablePlayer() }
            },
            // Google Cast needs Google's sender SDK, which exists only for Android, so desktop casts to DLNA.
            castFinders = { castScope -> listOf(DlnaFinder(castScope)) },
            publisher = { sources, engine -> TrackPublisher(sources, engine) },
            now = System::currentTimeMillis,
            userFiles = DesktopUserFiles(),
            video = VideoSetup(
                subtitleDefaults = Locale.getDefault().let { SubtitleLanguages.defaultsFor(it.language, it.country) },
                openSubtitlesKey = builtInKey("opensubtitles.key"),
                subtitleDir = subtitleDir.absolutePath,
                sample = { uri, onServer -> sampleSource(uri, onServer, ::sampleFile) },
                today = { LocalDate.now().toEpochDay() },
                session = { parts ->
                    MpvVideoSession(
                        library, parts.music, parts.casting,
                        streamUri = parts.streamUri, streamSubtitles = parts.streamSubtitles, fromServer = parts.fromServer,
                    ).also { video = it }
                },
                speechAudio = MpvSpeechAudio { System.err.println("SpeechAudio: $it") },
                timingRecords = FileTimingRecords(File(subtitleDir, "timing.properties")),
            ),
            // mpv plays every kind of video.
            server = JellyfinApi(System.getenv("COMPUTERNAME") ?: "Computer", "0.2.${builtInBuildNumber()}") { null },
            log = { tag, message -> System.err.println("$tag: $message") },
        ),
    )
    // Without this Windows dims and sleeps mid-episode unless the mouse moves.
    keepAwake(scope, core.video?.playback?.state, core.player.state) { System.err.println("Power: $it") }
    val videoKeys = VideoKeys()
    // "Restart to update" closes the app the way its window's close button does.
    var exitApp: () -> Unit = {}
    val updater = desktopUpdater(scope) { exitApp() }?.also { it.start() }
    application {
        exitApp = {
            javax.swing.SwingUtilities.invokeLater {
                video?.shutdown()
                exitApplication()
            }
            // The installer waits for this process to end, so a thread left running mustn't hold it open.
            Thread {
                Thread.sleep(5_000)
                Runtime.getRuntime().halt(0)
            }.apply { isDaemon = true }.start()
        }
        // Opens as a desktop window, centred, with the sidebar layout; it still narrows to the phone layout.
        // Never bigger than the screen's work area, so Restore Down keeps the whole window in view.
        val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        val window = rememberWindowState(
            width = minOf(1200, (screen.width * 0.9).toInt()).dp,
            height = minOf(760, (screen.height * 0.9).toInt()).dp,
            position = WindowPosition(Alignment.Center),
        )
        val fullscreen = remember { WindowFullscreen(window) }
        // Desktop paths need no access grant.
        val services = remember {
            AppServices(
                core, Pickers(::pickFolder, folders::label, textFile = ::pickTextFile, reveal = ::revealFile),
                videoUi = video?.let { session ->
                    VideoUi(
                        surface = { VideoSurface(session, fullscreen, videoKeys) },
                        castTo = session::castTo,
                        fullscreen = fullscreen,
                        hiddenPointer = blankPointer,
                        zoom = session.zoom,
                    )
                },
                updater = updater,
            )
        }
        Window(
            onCloseRequest = {
                video?.shutdown()
                exitApplication()
            },
            title = "Media Player",
            icon = appIcon,
            state = window,
            onPreviewKeyEvent = { videoKeys.handle(it) || SelectionKeys.handle(it) || spaceKey(it, services.player) },
            onKeyEvent = { mediaKey(it, services.player) },
        ) {
            LaunchedEffect(Unit) {
                fullscreen.window = this@Window.window
                appWindow = this@Window.window
                this@Window.window.minimumSize = Dimension(360, 560)
            }
            var about by remember { mutableStateOf(listOf("Checking the engine…")) }
            LaunchedEffect(Unit) {
                about = withContext(Dispatchers.IO) {
                    // A folder that couldn't be read keeps its videos' downloaded subtitles until the next launch.
                    if (scanner.scan().unreachable == 0) pruneSubtitleFiles(library, subtitleDir, System.currentTimeMillis())
                    listOf(
                        runCatching { "Streaming engine ${loadStreamingEngine().version}" }
                            .getOrElse { "Streaming engine didn't load: ${it.cause?.message ?: it.message}" },
                    ) + listOfNotNull(
                        output.exceptionOrNull()?.let { "No audio output: ${it.message}" },
                        core.engineError?.let { "Streaming is off: $it" },
                    )
                }
            }
            App(services, about)
        }
    }
}

/**
 * Space plays or pauses before anything on screen sees it, as in Spotify, so a button the mouse
 * clicked earlier (Settings, say) doesn't take it and reopen. Typing in a text field keeps it.
 */
private fun spaceKey(event: KeyEvent, player: Player): Boolean {
    if (event.key != Key.Spacebar || event.isCtrlPressed || event.isAltPressed || TextEntry.active) return false
    if (event.type == KeyEventType.KeyDown) player.playPause()
    return true
}

/**
 * The music keys Windows players share: Ctrl+Right and Ctrl+Left skip, and a keyboard's media keys
 * work too (Space is [spaceKey]). Only keys nothing on screen took get here, so typing in a search
 * box never skips.
 */
private fun mediaKey(event: KeyEvent, player: Player): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    when {
        event.key == Key.MediaPlayPause -> player.playPause()
        event.key == Key.MediaNext || (event.isCtrlPressed && event.key == Key.DirectionRight) -> player.next()
        event.key == Key.MediaPrevious || (event.isCtrlPressed && event.key == Key.DirectionLeft) -> player.previous()
        else -> return false
    }
    return true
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
    // The server plays movies and episodes only.
    PlaySource.Server, null -> null
}

// Small text files only, such as a WireGuard configuration.
/** The app's window, which owns the file dialogs so they open over it. */
@Volatile
private var appWindow: java.awt.Window? = null

// The Windows Open dialog where there is one; Swing's chooser elsewhere, or if it fails.
private suspend fun nativePick(folders: Boolean, title: String): Result<String?>? {
    if (!WindowsFileDialog.available) return null
    return runCatching { WindowsFileDialog.pick(appWindow, folders, title) }
        .onFailure { System.err.println("File dialog: ${it.message}") }
        .takeIf { it.isSuccess }
}

private suspend fun pickTextFile(): String? {
    nativePick(folders = false, title = "Choose a file")?.let { picked ->
        val path = picked.getOrNull() ?: return null
        return withContext(Dispatchers.IO) { java.io.File(path).takeIf { it.length() <= MAX_TEXT_FILE }?.readText() }
    }
    return pickTextFileSwing()
}

private suspend fun pickTextFileSwing(): String? = withContext(Dispatchers.Main) {
    val chooser = JFileChooser()
    if (chooser.showOpenDialog(appWindow) != JFileChooser.APPROVE_OPTION) return@withContext null
    val file = chooser.selectedFile ?: return@withContext null
    withContext(Dispatchers.IO) { file.takeIf { it.length() <= MAX_TEXT_FILE }?.readText() }
}

private const val MAX_TEXT_FILE = 64 * 1024L

// Runs on Compose's main dispatcher, which is the Swing thread, as JFileChooser requires. Swing's
// Open does nothing while the name box is empty, so the box holds the folder shown, and "Use this
// folder" picks it, or a folder selected in it. Setting the selected file instead would move the
// chooser to that folder's parent, and round again.
// Explorer opens the file's folder with it selected; elsewhere the folder opens.
private fun revealFile(path: String) {
    val file = java.io.File(path)
    runCatching {
        if (System.getProperty("os.name").startsWith("Windows")) {
            ProcessBuilder("explorer.exe", "/select,", file.absolutePath).start()
        } else {
            java.awt.Desktop.getDesktop().open(file.parentFile)
        }
    }
}

private suspend fun pickFolder(): String? {
    nativePick(folders = true, title = "Choose a folder")?.let { return it.getOrNull() }
    return pickFolderSwing()
}

private suspend fun pickFolderSwing(): String? = withContext(Dispatchers.Main) {
    val chooser = JFileChooser().apply {
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        isAcceptAllFileFilterUsed = false
        dialogTitle = "Choose a folder"
        approveButtonText = "Use this folder"
    }
    fun showFolder() = (chooser.ui as? BasicFileChooserUI)?.setFileName(chooser.currentDirectory.absolutePath)
    chooser.addPropertyChangeListener(JFileChooser.DIRECTORY_CHANGED_PROPERTY) { showFolder() }
    showFolder()
    if (chooser.showOpenDialog(appWindow) != JFileChooser.APPROVE_OPTION) return@withContext null
    (chooser.selectedFile ?: chooser.currentDirectory)?.absolutePath
}

// A see-through cursor, to hide the pointer over a playing video.
private val blankPointer = PointerIcon(
    java.awt.Toolkit.getDefaultToolkit().createCustomCursor(
        java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB), java.awt.Point(0, 0), "blank",
    ),
)

private val appIcon = BitmapPainter(
    Image.makeFromEncoded(
        Thread.currentThread().contextClassLoader.getResourceAsStream("icon.png")!!.use { it.readBytes() },
    ).toComposeImageBitmap(),
)
