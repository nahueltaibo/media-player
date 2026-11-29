package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.library.LOCAL_PLUGIN_ID
import ca.taibo.mediaplayer.library.PlayContext
import ca.taibo.mediaplayer.model.AlbumPage
import ca.taibo.mediaplayer.model.ArtistPage
import ca.taibo.mediaplayer.model.SearchField
import ca.taibo.mediaplayer.model.SearchQuery
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.model.Source
import ca.taibo.mediaplayer.model.StreamCandidate
import ca.taibo.mediaplayer.plugin.TransportStatus
import ca.taibo.mediaplayer.runtime.PendingUpdate
import ca.taibo.mediaplayer.runtime.InstalledPlugin
import ca.taibo.mediaplayer.search.MergedSong
import ca.taibo.mediaplayer.search.SearchOutcome
import ca.taibo.mediaplayer.plugin.changesTo
import ca.taibo.mediaplayer.storage.StorageMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SearchState(
    val text: String = "",
    val field: SearchField = SearchField.Any,
    val loading: Boolean = false,
    val outcome: SearchOutcome? = null,
)

/** A page the UI is showing on top of the tabs. */
sealed interface Page {
    data class ArtistPg(val pluginId: String, val id: String, val name: String, val page: ArtistPage? = null) : Page
    data class AlbumPg(val pluginId: String, val id: String, val title: String, val page: AlbumPage? = null) : Page
    data class PlaylistPg(val id: Long, val name: String) : Page
    data class PluginPg(val pluginId: String) : Page

    /** Liked songs, downloads or a music folder. */
    data class SongsPg(val context: PlayContext) : Page
}

/** A plugin download waiting for the user to accept its permissions. */
data class InstallReview(val plugin: InstalledPlugin)

/** Where a playable option comes from, as the source badges show it. */
enum class SourceKind(val label: String) { Phone("PHONE"), Web("WEB"), Torrent("TORRENT") }

val Source.kindBadge: SourceKind
    get() = when (this) {
        is Source.File -> SourceKind.Phone
        is Source.Url -> SourceKind.Web
        is Source.Transported -> SourceKind.Torrent
    }

/** UI state and actions shared by every platform. */
@OptIn(kotlinx.coroutines.FlowPreview::class)
class AppController(val graph: AppGraph, val playback: Playback) {
    private val scope = graph.scope

    private val _search = MutableStateFlow(SearchState())
    val search: StateFlow<SearchState> = _search.asStateFlow()

    private val _pages = MutableStateFlow<List<Page>>(emptyList())
    val pages: StateFlow<List<Page>> = _pages.asStateFlow()

    private val _review = MutableStateFlow<InstallReview?>(null)
    val review: StateFlow<InstallReview?> = _review.asStateFlow()

    private val _messages = MutableStateFlow<String?>(null)
    val messages: StateFlow<String?> = _messages.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _updates = MutableStateFlow<List<PendingUpdate>>(emptyList())
    /** Plugin updates that add sites, permissions or kinds, waiting for the user's OK. */
    val updates: StateFlow<List<PendingUpdate>> = _updates.asStateFlow()

    val library get() = graph.library
    val registry get() = graph.registry
    val settings get() = graph.settings
    val sources get() = graph.resolver.sources
    val openTransports get() = graph.sessions.perPlugin
    val likedKeys: StateFlow<Set<String>> = graph.library.likedKeys.stateIn(scope, SharingStarted.Eagerly, emptySet())

    private var searchJob: Job? = null

    init {
        // Push plugin changes as they happen, and pull once at start.
        scope.launch {
            graph.registry.entries.drop(1).debounce(SYNC_DEBOUNCE_MS).collect { autoSync() }
        }
        autoSync()
    }

    private fun autoSync() {
        if (graph.sync == null || !graph.settings.state.value.syncEnabled) return
        scope.launch { runCatching { graph.sync.sync(graph.platform.now()) } }
    }

    fun rescan() = launch("Couldn't scan your folders") {
        _scanning.value = true
        try {
            graph.library.rescan()
        } finally {
            _scanning.value = false
        }
    }

    fun addFolder(uri: String) = launch("Couldn't add that folder") {
        graph.library.addFolder(uri)
        rescan()
    }

    fun removeFolder(uri: String) = launch("Couldn't remove that folder") {
        graph.library.removeFolder(uri)
        rescan()
    }

    fun search(text: String, field: SearchField = _search.value.field) {
        _search.update { it.copy(text = text, field = field) }
        searchJob?.cancel()
        if (text.isBlank()) {
            _search.value = SearchState(field = field)
            return
        }
        searchJob = scope.launch {
            delay(SEARCH_DEBOUNCE_MS)
            _search.update { it.copy(loading = true) }
            val outcome = graph.search.search(SearchQuery(text.trim(), field))
            _search.update { it.copy(loading = false, outcome = outcome) }
        }
    }

    fun play(songs: List<MergedSong>, start: Int, context: PlayContext? = null) {
        graph.queueSongs.put(songs)
        playback.play(songs, start, context)
    }

    fun playSongs(songs: List<Song>, start: Int, context: PlayContext? = null) =
        play(songs.map { MergedSong(listOf(it)) }, start, context)

    fun setLiked(song: Song, liked: Boolean) = launch("Couldn't change your liked songs") { graph.library.setLiked(song, liked) }

    /** Badges for where a merged song's copies come from. A remote plugin shows what it streamed before, or WEB. */
    fun badges(song: MergedSong): List<SourceKind> {
        val seen = graph.resolver.sources.value.values.flatMap { it.options }.groupBy(StreamCandidate::pluginId)
        return song.variants.map { v ->
            if (v.pluginId == LOCAL_PLUGIN_ID) SourceKind.Phone else seen[v.pluginId]?.first()?.source?.kindBadge ?: SourceKind.Web
        }.distinct().sortedBy { it.ordinal }
    }

    suspend fun transportStatus(songKey: String): TransportStatus? = graph.resolver.transportStatus(songKey)

    /** Opens what a play started from, such as a playlist or an artist. */
    fun openContext(context: PlayContext) {
        val key = context.key ?: return
        val rest = key.substringAfter(':', "")
        when (key.substringBefore(':')) {
            "playlist" -> rest.toLongOrNull()?.let { openPlaylist(it, context.title) }
            "artist" -> openArtist(rest.substringBefore(':'), rest.substringAfter(':'), context.title)
            "album" -> openAlbum(rest.substringBefore(':'), rest.substringAfter(':'), context.title)
            "liked", "downloaded", "folder" -> _pages.update { it + Page.SongsPg(context) }
        }
    }

    fun openArtist(pluginId: String, id: String, name: String) = openPage(Page.ArtistPg(pluginId, id, name)) {
        val page = graph.registry.catalog(pluginId)?.artist(id) ?: error("That source is turned off")
        Page.ArtistPg(pluginId, id, name, page)
    }

    fun openAlbum(pluginId: String, id: String, title: String) = openPage(Page.AlbumPg(pluginId, id, title)) {
        val page = graph.registry.catalog(pluginId)?.album(id) ?: error("That source is turned off")
        Page.AlbumPg(pluginId, id, title, page)
    }

    fun openPlaylist(id: Long, name: String) = _pages.update { it + Page.PlaylistPg(id, name) }
    fun openPlugin(id: String) = _pages.update { it + Page.PluginPg(id) }
    fun back() = _pages.update { it.dropLast(1) }
    fun closePages() {
        _pages.value = emptyList()
    }

    fun createPlaylist(name: String, songs: List<Song> = emptyList()) = launch("Couldn't create the playlist") {
        val id = graph.library.createPlaylist(name.trim().ifEmpty { "New playlist" })
        if (songs.isNotEmpty()) graph.library.addToPlaylist(id, songs)
    }

    fun addToPlaylist(id: Long, song: Song) = launch("Couldn't add to the playlist") {
        graph.library.addToPlaylist(id, listOf(song))
        notify("Added '${song.title}'")
    }

    fun removeFromPlaylist(id: Long, index: Int) = launch("Couldn't change the playlist") { graph.library.removeFromPlaylist(id, index) }
    fun movePlaylistItem(id: Long, from: Int, to: Int) = launch("Couldn't change the playlist") { graph.library.movePlaylistItem(id, from, to) }
    fun renamePlaylist(id: Long, name: String) = launch("Couldn't rename the playlist") { graph.library.renamePlaylist(id, name) }
    fun deletePlaylist(id: Long) = launch("Couldn't delete the playlist") {
        graph.library.deletePlaylist(id)
        _pages.update { pages -> pages.filterNot { it is Page.PlaylistPg && it.id == id } }
    }

    /** Saves an HTTP song into the download folder for offline listening. */
    fun download(song: MergedSong) = launch("Couldn't download '${song.primary.title}'") {
        val url = graph.search.candidates(song).map { it.source }.filterIsInstance<Source.Url>().firstOrNull()
            ?: error("Only songs with a direct link can be downloaded now. Torrent songs are kept once fully played.")
        val temp = "${graph.platform.dataDir}/tmp/${song.primary.id.hashCode()}.part"
        graph.platform.fileDownloader.download(url.url, url.headers, temp)
        val ext = url.url.substringBefore('?').substringAfterLast('.', "mp3").take(5)
        graph.storage.admit(temp, song.primary, ext)
        notify("Saved '${song.primary.title}'")
    }

    /** Downloads a plugin and asks the user to accept it. */
    fun startInstall(manifestUrl: String, onDone: (Boolean) -> Unit = {}) = launch("Couldn't install the plugin", onDone) {
        val plugin = graph.pluginDownloader.download(manifestUrl)
        _review.value = InstallReview(plugin)
        onDone(true)
    }

    /** Opens the review for a plugin that ships with the app. */
    fun installBundled(id: String) {
        bundledPlugins.firstOrNull { it.manifest.id == id }?.let { _review.value = InstallReview(it) }
    }

    fun checkUpdate(id: String) = launch("Couldn't check for updates") {
        val update = bundledUpdate(id) ?: graph.registry.checkUpdate(id)
        when {
            update == null -> notify("Already up to date")
            update.changes.needsApproval -> {
                waitForApproval(update)
                notify("${update.next.manifest.name} ${update.next.manifest.version} needs your OK in Sources")
            }
            else -> {
                graph.registry.install(update.next)
                notify("Updated to ${update.next.manifest.version}")
            }
        }
    }

    /** Checks every installed plugin. Only updates that need approval show up, as cards in Sources. */
    fun checkUpdatesQuietly() {
        scope.launch {
            for (plugin in graph.registry.currentState().installed) {
                val id = plugin.manifest.id
                val update = try {
                    bundledUpdate(id) ?: graph.registry.checkUpdate(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                } ?: continue
                if (update.changes.needsApproval) waitForApproval(update) else runCatching { graph.registry.install(update.next) }
            }
        }
    }

    fun approveUpdate(id: String) = launch("Couldn't update the plugin") {
        val update = _updates.value.firstOrNull { it.current.manifest.id == id } ?: return@launch
        graph.registry.install(update.next)
        keepCurrentVersion(id)
        notify("Updated ${update.next.manifest.name} to ${update.next.manifest.version}")
    }

    fun keepCurrentVersion(id: String) = _updates.update { all -> all.filterNot { it.current.manifest.id == id } }

    private fun waitForApproval(update: PendingUpdate) =
        _updates.update { all -> all.filterNot { it.current.manifest.id == update.current.manifest.id } + update }

    private fun bundledUpdate(id: String): PendingUpdate? {
        val current = graph.registry.currentState().installed.firstOrNull { it.manifest.id == id } ?: return null
        if (!current.manifestUrl.startsWith(BUNDLED_SCHEME)) return null
        val next = bundledPlugins.firstOrNull { it.manifest.id == id } ?: return null
        if (next.manifest.version == current.manifest.version && next.source == current.source) return null
        return PendingUpdate(current, next, current.manifest.changesTo(next.manifest))
    }

    fun acceptReview() = launch("Couldn't install the plugin") {
        val review = _review.value ?: return@launch
        graph.registry.install(review.plugin)
        _review.value = null
        notify("Installed ${review.plugin.manifest.name} ${review.plugin.manifest.version}")
    }

    fun dismissReview() {
        _review.value = null
    }

    fun uninstall(id: String) = launch("Couldn't remove the plugin") {
        graph.registry.uninstall(id)
        keepCurrentVersion(id)
        _pages.update { pages -> pages.filterNot { it is Page.PluginPg && it.pluginId == id } }
    }

    fun setPluginEnabled(id: String, enabled: Boolean) = launch("Couldn't change the plugin") { graph.registry.setEnabled(id, enabled) }
    fun savePluginSettings(id: String, values: Map<String, String>) = launch("Couldn't save the settings") {
        graph.registry.setSettings(id, values)
        notify("Saved")
    }

    fun setTheme(theme: ThemeMode) = graph.settings.update { it.copy(theme = theme) }
    fun setStorageMode(mode: StorageMode) = graph.settings.update { it.copy(storage = mode) }
    fun setDownloadDir(path: String?) = graph.settings.update { it.copy(downloadDir = path) }
    fun setAllowMobileData(allow: Boolean) = graph.settings.update { it.copy(allowMobileData = allow) }
    fun setSyncEnabled(enabled: Boolean) {
        graph.settings.update { it.copy(syncEnabled = enabled) }
        if (enabled) syncNow()
    }

    fun syncNow() = launch("Sync failed") {
        val sync = graph.sync ?: error("Sync isn't set up on this device")
        sync.sync(graph.platform.now())
        notify("Synced")
    }

    fun consumeMessage() {
        _messages.value = null
    }

    fun notify(message: String) {
        _messages.value = message
    }

    private fun openPage(placeholder: Page, load: suspend () -> Page) {
        _pages.update { it + placeholder }
        launch("Couldn't open that page") {
            val loaded = load()
            _pages.update { pages -> pages.map { if (it == placeholder) loaded else it } }
        }
    }

    private fun launch(failure: String, onFail: (Boolean) -> Unit = {}, block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notify("$failure: ${e.message ?: e::class.simpleName}")
                onFail(false)
            }
        }
    }

    private companion object {
        const val SEARCH_DEBOUNCE_MS = 300L
        const val SYNC_DEBOUNCE_MS = 2_000L
    }
}
