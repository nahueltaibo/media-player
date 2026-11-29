package ca.taibo.mediaplayer.library

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOne
import app.cash.sqldelight.db.SqlDriver
import ca.taibo.mediaplayer.library.db.LibraryDb
import ca.taibo.mediaplayer.library.db.Track
import ca.taibo.mediaplayer.model.SearchField
import ca.taibo.mediaplayer.model.SearchQuery
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.plugin.PluginJson
import ca.taibo.mediaplayer.storage.DownloadIndex
import ca.taibo.mediaplayer.storage.StoredDownload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** An audio file a platform scanner found in a picked folder. */
data class ScannedFile(
    val uri: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val genre: String?,
    val durationMs: Long?,
    val sizeBytes: Long,
)

/** Finds audio files in the given folders. Folder strings are platform URIs or paths. */
fun interface MediaScanner {
    suspend fun scan(folders: List<String>): List<ScannedFile>
}

data class PlaylistSummary(val id: Long, val name: String, val songs: Long)

const val LOCAL_PLUGIN_ID = "local-files"

val Song.key: String get() = "$pluginId:$id"

/** Folders, the file index, playlists, history and play counts. */
class Library(
    driver: SqlDriver,
    private val scanner: MediaScanner,
    private val now: () -> Long,
) : DownloadIndex {
    private val db = LibraryDb(driver)
    private val q = db.libraryQueries
    private val io = Dispatchers.IO

    val folders: Flow<List<String>> = q.folders().asFlow().mapToList(io)
    val songs: Flow<List<Song>> = q.allTracks().asFlow().mapToList(io).map { rows -> rows.map { it.toSong() } }
    val playlists: Flow<List<PlaylistSummary>> = q.playlists().asFlow().mapToList(io).map { rows ->
        rows.map { PlaylistSummary(it.id, it.name, it.songs) }
    }

    fun recentlyPlayed(limit: Long = 30): Flow<List<Song>> =
        q.recentlyPlayed(limit).asFlow().mapToList(io).map { rows -> rows.mapNotNull { decode(it.song_json) } }

    /** Most played first; ties go to the one played last. */
    fun mostPlayed(limit: Long = 20): Flow<List<PlayedSong>> =
        q.mostPlayed(limit).asFlow().mapToList(io).map { rows -> rows.mapNotNull { r -> decode(r.song_json)?.let { PlayedSong(it, r.plays) } } }

    fun recentItems(limit: Long = 30): Flow<List<RecentItem>> = q.recentItems(limit).asFlow().mapToList(io).map { rows ->
        rows.mapNotNull { r ->
            val song = decode(r.song_json)
            val key = r.context_key
            if (key != null) RecentItem.From(PlayContext(r.context_title ?: key, key), song) else song?.let(RecentItem::Played)
        }
    }

    val likedSongs: Flow<List<Song>> = q.likedSongs().asFlow().mapToList(io).map { rows -> rows.mapNotNull(::decode) }
    val likedKeys: Flow<Set<String>> = q.likedKeys().asFlow().mapToList(io).map { it.toSet() }

    suspend fun setLiked(song: Song, liked: Boolean) = withContext(io) {
        if (liked) q.likeSong(song.key, PluginJson.encodeToString(Song.serializer(), song), now()) else q.unlikeSong(song.key)
    }

    /** Songs the app saved, newest first. */
    val downloadedSongs: Flow<List<Song>> = q.downloadedTracks().asFlow().mapToList(io).map { rows -> rows.map { it.toSong() } }
    val downloadedBytes: Flow<Long> = q.downloadedBytes().asFlow().mapToOne(io)

    fun playlistSongs(id: Long): Flow<List<Song>> =
        q.playlistItems(id).asFlow().mapToList(io).map { rows -> rows.mapNotNull(::decode) }

    suspend fun addFolder(uri: String) = withContext(io) { q.addFolder(uri) }
    suspend fun removeFolder(uri: String) = withContext(io) { q.removeFolder(uri) }

    /** Rescans every picked folder. Downloads are tracked separately and survive a rescan. */
    suspend fun rescan() {
        val folders = withContext(io) { q.folders().executeAsList() }
        val files = scanner.scan(folders)
        withContext(io) {
            db.transaction {
                val known = files.associate { it.uri to (q.addedAt(it.uri).executeAsOneOrNull() ?: now()) }
                q.deleteUserTracks()
                files.forEach { f ->
                    q.upsertTrack(f.uri, f.title, f.artist, f.album, f.genre, f.durationMs, f.sizeBytes, "user", known.getValue(f.uri), null, null)
                }
            }
        }
    }

    suspend fun search(query: SearchQuery): List<Song> = withContext(io) {
        val pattern = "%${query.text.trim()}%"
        when (query.field) {
            SearchField.Any -> q.searchTracks(pattern).executeAsList()
            SearchField.Artist -> q.searchByArtist(pattern).executeAsList()
            SearchField.Title -> q.searchByTitle(pattern).executeAsList()
            SearchField.Genre -> q.searchByGenre(pattern).executeAsList()
        }.map { it.toSong() }
    }

    suspend fun byArtist(artist: String): List<Song> = withContext(io) { q.tracksByArtist(artist).executeAsList().map { it.toSong() } }

    suspend fun byAlbum(album: String, artist: String?): List<Song> =
        withContext(io) { q.tracksByAlbum(album, artist.orEmpty()).executeAsList().map { it.toSong() } }

    suspend fun recordPlay(song: Song, context: PlayContext? = null) = withContext(io) {
        q.recordPlay(song.key, PluginJson.encodeToString(Song.serializer(), song), now(), context?.key, context?.key?.let { context.title })
    }

    suspend fun playCount(song: Song): Long = withContext(io) { q.playCount(song.key).executeAsOne() }

    suspend fun createPlaylist(name: String): Long = withContext(io) {
        db.transactionWithResult {
            q.createPlaylist(name, now())
            q.lastId().executeAsOne()
        }
    }

    suspend fun renamePlaylist(id: Long, name: String) = withContext(io) { q.renamePlaylist(name, id) }
    suspend fun deletePlaylist(id: Long) = withContext(io) {
        db.transaction {
            q.deletePlaylistItems(id)
            q.deletePlaylist(id)
        }
    }

    suspend fun addToPlaylist(id: Long, songs: List<Song>) = editPlaylist(id) { it + songs }
    suspend fun removeFromPlaylist(id: Long, index: Int) = editPlaylist(id) { it.filterIndexed { i, _ -> i != index } }
    suspend fun movePlaylistItem(id: Long, from: Int, to: Int) = editPlaylist(id) { items ->
        items.toMutableList().apply { add(to.coerceIn(0, size - 1), removeAt(from)) }
    }

    private suspend fun editPlaylist(id: Long, change: (List<String>) -> List<Any>) = withContext(io) {
        db.transaction {
            val items = q.playlistItems(id).executeAsList()
            val next = change(items).map { if (it is Song) PluginJson.encodeToString(Song.serializer(), it) else it as String }
            q.deletePlaylistItems(id)
            next.forEachIndexed { i, json -> q.insertPlaylistItem(id, i.toLong(), json) }
        }
    }

    override suspend fun downloads(): List<StoredDownload> = withContext(io) {
        q.downloads().executeAsList().map { StoredDownload(it.uri, it.size_bytes, it.plays.toInt(), it.last_played, it.added_at) }
    }

    override suspend fun register(path: String, sizeBytes: Long, song: Song) {
        withContext(io) {
            q.upsertTrack(path, song.title, song.artist, song.album, song.genre, song.durationMs, sizeBytes, "download", now(), song.mbid, song.isrc)
        }
    }

    override suspend fun forget(path: String) {
        withContext(io) { q.deleteTrack(path) }
    }

    private fun decode(json: String): Song? = runCatching { PluginJson.decodeFromString(Song.serializer(), json) }.getOrNull()

    private fun Track.toSong() = Song(
        id = uri,
        pluginId = LOCAL_PLUGIN_ID,
        title = title,
        artist = artist,
        album = album,
        albumId = album?.let { "$it\u0000${artist.orEmpty()}" },
        artistId = artist,
        genre = genre,
        durationMs = duration_ms,
        mbid = mbid,
        isrc = isrc,
    )
}
