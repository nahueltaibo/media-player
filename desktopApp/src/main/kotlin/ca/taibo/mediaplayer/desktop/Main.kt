package ca.taibo.mediaplayer.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.loadStreamingEngine
import ca.taibo.mediaplayer.engine.openMusicCatalog
import ca.taibo.mediaplayer.engine.startStreaming
import ca.taibo.mediaplayer.library.FileArtworkStore
import ca.taibo.mediaplayer.library.FileFolderReader
import ca.taibo.mediaplayer.library.JaudiotaggerTagReader
import ca.taibo.mediaplayer.library.LibraryScanner
import ca.taibo.mediaplayer.engine.ffi.AudioOutput
import ca.taibo.mediaplayer.playback.PlayHistory
import ca.taibo.mediaplayer.playback.QueueSaver
import ca.taibo.mediaplayer.playback.UnavailablePlayer
import ca.taibo.mediaplayer.streaming.AlbumResolver
import ca.taibo.mediaplayer.streaming.FileCache
import ca.taibo.mediaplayer.streaming.MediaCache
import ca.taibo.mediaplayer.streaming.OfflineKeeper
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.streaming.StreamFollower
import ca.taibo.mediaplayer.ui.app.StreamingServices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import ca.taibo.mediaplayer.ui.app.App
import ca.taibo.mediaplayer.ui.app.AppServices
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ca.taibo.mediaplayer.engine.StreamException
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.streaming.Playable
import java.io.File
import javax.swing.JFileChooser

fun main() {
    val dataDir = File(System.getProperty("user.home"), ".media-player")
    val library = openMediaLibrary(File(dataDir, "media.db"))
    val folders = FileFolderReader()
    val scanner = LibraryScanner(
        library, folders, JaudiotaggerTagReader(), FileArtworkStore(File(dataDir, "artwork")),
        now = System::currentTimeMillis,
    )
    val files = FileCache(File(dataDir, "media-cache"))
    val engine = runCatching { startStreaming(File(dataDir, "engine").absolutePath) }
    val sources = SourceResolver(library, engine.getOrNull(), files, System::currentTimeMillis)
    val streaming = engine.getOrNull()?.let {
        val cache = MediaCache(library, it, files, System::currentTimeMillis)
        val resolver = AlbumResolver(library, it, sources, System::currentTimeMillis)
        val follower = StreamFollower(it, sources, cache, System::currentTimeMillis, resolver)
        val keeper = OfflineKeeper(library, resolver, follower, sources, System::currentTimeMillis)
        StreamingServices(it, openMusicCatalog(), sources, resolver, cache, keeper, follower)
    }
    // Without an audio device the library still browses; Settings says why nothing plays.
    val output = runCatching { AudioOutput() }
    val player = output.map { out ->
        DesktopPlayer(out) { track -> streaming?.let { downloadFirst(it, track.id) } ?: (sources.playable(track.id) as? Playable.Local)?.path }
    }.getOrElse { UnavailablePlayer() }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    streaming?.let {
        it.follower.follow(player, scope)
        it.keeper.follow(scope)
    }
    PlayHistory(library, System::currentTimeMillis).follow(player, scope)
    QueueSaver(library, System::currentTimeMillis).follow(player, scope)
    val services = AppServices(
        library = library,
        scanner = scanner,
        player = player,
        pickFolder = ::pickFolder,
        folderLabel = folders::label,
        now = System::currentTimeMillis,
        streaming = streaming,
    )
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "Media Player",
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

/**
 * The desktop player reads files, not streams, so a streamed track downloads in full first,
 * at the top of the engine's priorities, then plays from the cache.
 */
private fun downloadFirst(streaming: StreamingServices, id: MediaId): String? {
    val stream = when (val p = streaming.sources.playable(id)) {
        is Playable.Local -> return p.path
        is Playable.Stream -> p
        null -> return null
    }
    val engine = streaming.engine
    val info = try {
        streaming.sources.ensureAdded(stream.infoHash)
    } catch (e: StreamException) {
        throw IllegalStateException(e.message)
    }
    val size = info.files.firstOrNull { it.index == stream.file }?.sizeBytes ?: return null
    engine.play(stream.infoHash, stream.file)
    val deadline = System.currentTimeMillis() + DOWNLOAD_WAIT_MS
    while (System.currentTimeMillis() < deadline) {
        val have = engine.stats(stream.infoHash).fileBytes.getOrNull(stream.file) ?: 0
        val saved = if (have >= size) engine.savedFile(stream.infoHash, stream.file) else null
        if (saved != null) {
            streaming.cache.admit(id, saved)
            return (streaming.sources.playable(id) as? Playable.Local)?.path
        }
        Thread.sleep(500)
    }
    throw IllegalStateException("the download is too slow; try again in a minute")
}

private const val DOWNLOAD_WAIT_MS = 5 * 60 * 1000L

// Runs on Compose's main dispatcher, which is the Swing thread, as JFileChooser requires.
private suspend fun pickFolder(): String? = withContext(Dispatchers.Main) {
    val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }
    if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile.absolutePath else null
}
