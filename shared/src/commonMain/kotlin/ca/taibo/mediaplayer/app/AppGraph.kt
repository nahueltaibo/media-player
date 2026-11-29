package ca.taibo.mediaplayer.app

import app.cash.sqldelight.db.SqlDriver
import ca.taibo.mediaplayer.library.Library
import ca.taibo.mediaplayer.library.LocalFilesPlugin
import ca.taibo.mediaplayer.library.MediaScanner
import ca.taibo.mediaplayer.plugin.HostServices
import ca.taibo.mediaplayer.runtime.FilePluginStateStore
import ca.taibo.mediaplayer.runtime.PluginDownloader
import ca.taibo.mediaplayer.runtime.PluginRegistry
import ca.taibo.mediaplayer.search.ProviderSource
import ca.taibo.mediaplayer.search.SearchService
import ca.taibo.mediaplayer.storage.StorageManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Streams a URL into a local file. */
fun interface FileDownloader {
    suspend fun download(url: String, headers: Map<String, String>, toPath: String)
}

/** One synced document per user, such as a Google Drive app data file. */
interface SyncBackend {
    suspend fun pull(): String?
    suspend fun push(document: String)
}

/** Everything the platform must provide to build the app. */
class Platform(
    val dataDir: String,
    val defaultDownloadDir: String,
    val libraryDriver: SqlDriver,
    val scanner: MediaScanner,
    val services: HostServices,
    val fileDownloader: FileDownloader,
    val now: () -> Long,
    val sync: SyncBackend? = null,
    val embeddedArtwork: EmbeddedArtwork = TagArtworkReader,
)

/** The app's object graph, built once per process. The player is attached after. */
class AppGraph(val platform: Platform) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settings = SettingsStore("${platform.dataDir}/settings.json")
    val library = Library(platform.libraryDriver, platform.scanner, platform.now)
    val localFiles = LocalFilesPlugin(library)

    val pluginDownloader = PluginDownloader(platform.services.http)

    val registry = PluginRegistry(
        builtIns = listOf(localFiles),
        store = FilePluginStateStore("${platform.dataDir}/plugins.json"),
        services = platform.services,
        downloader = pluginDownloader,
    )

    val search = SearchService(object : ProviderSource {
        override val catalogs get() = registry.catalogs
        override val streams get() = registry.streams
        override val metadata get() = registry.metadata
    }, localPluginId = localFiles.manifest.id)

    val storage = StorageManager(
        index = library,
        downloadDir = { settings.state.value.downloadDir ?: platform.defaultDownloadDir },
        mode = { settings.state.value.storage },
    )

    val queueSongs = QueueSongs()
    val sessions = TransportSessions(storage, scope)
    val resolver = StreamResolver(search, registry, sessions)
    val sync = platform.sync?.let { SyncService(it, registry, settings) }

    val artwork = ArtworkService(
        cache = ArtworkCache("${platform.dataDir}/artwork", now = platform.now),
        http = platform.services.http,
        embedded = platform.embeddedArtwork,
        providers = { registry.artwork },
        manifestOf = { id -> registry.entries.value.firstOrNull { it.manifest.id == id }?.manifest },
        localFileOf = { album, artist -> library.byAlbum(album, artist).firstOrNull()?.id },
        scope = scope,
        now = platform.now,
    )
}
