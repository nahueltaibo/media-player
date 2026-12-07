package ca.taibo.mediaplayer.db

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOne
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** Likes, playlists and what is kept offline. */
interface CollectionStore {
    fun setLiked(id: MediaId, liked: Boolean, nowMs: Long)

    fun isLiked(id: MediaId): Flow<Boolean>

    /** With [playableOnly] false, tracks that can't play now stay in, for the app to grey out. */
    fun likedTracks(playableOnly: Boolean = false): Flow<List<Track>>

    /** Every playlist, counting the songs that can play now. */
    fun playlists(): Flow<List<PlaylistSummary>>

    fun createPlaylist(name: String, nowMs: Long): Long

    fun renamePlaylist(id: Long, name: String)

    fun deletePlaylist(id: Long)

    /** With [playableOnly] false, tracks that can't play now stay in, for the app to grey out. */
    fun playlistTracks(id: Long, playableOnly: Boolean = false): Flow<List<Track>>

    /** Replaces the playlist's items, in this order. */
    fun setPlaylistItems(id: Long, items: List<MediaId>)

    fun addToPlaylist(id: Long, items: List<MediaId>)

    /** Keeps [collection] offline, or stops; it is an [OfflineKey]. */
    fun setKept(collection: String, kept: Boolean, nowMs: Long)

    fun isKept(collection: String): Flow<Boolean>

    /** Tracks of every kept album and playlist, and tracks kept on their own. */
    fun keptTracks(): List<Track>

    /** TMDB movies and episodes kept on their own, by id. */
    fun keptVideos(): List<MediaId>

    /** Whether [collection] is kept, read now. */
    fun keptNow(collection: String): Boolean

    /** Which of [collections] are kept, as a flow that follows changes. */
    fun keptAmong(collections: Collection<String>): Flow<Set<String>>

    /** The playlists that hold [id]. */
    fun playlistsWith(id: MediaId): List<Long>

    /** Parts of every kept book. */
    fun keptParts(): List<BookPart>

    /** Every kept book, without its chapters, including those with no parts yet. */
    fun keptBooks(): List<Book>
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class SqlCollections(rows: LibraryRows) : SqlStore(rows), CollectionStore {
    override fun setLiked(id: MediaId, liked: Boolean, nowMs: Long): Unit = db.transaction {
        if (liked) {
            collection.like(id.value, nowMs)
            media.engage(id.value)
        } else {
            collection.unlike(id.value)
        }
    }

    override fun isLiked(id: MediaId): Flow<Boolean> =
        collection.isLiked(id.value).asFlow().mapToOne(Dispatchers.Default).map { it > 0 }

    override fun likedTracks(playableOnly: Boolean): Flow<List<Track>> =
        if (playableOnly) live { collection.likedPlayable(it) } else collection.likedTracks().listFlow()

    override fun playlists(): Flow<List<PlaylistSummary>> = rows.streams.flatMapLatest { s ->
        collection.playlists(if (s) 1L else 0L).asFlow().mapToList(Dispatchers.Default)
    }.map { rows -> rows.map { PlaylistSummary(it.id, it.name, it.items, it.playable) } }

    override fun createPlaylist(name: String, nowMs: Long): Long = db.transactionWithResult {
        collection.createPlaylist(name, nowMs)
        collection.lastInsertId().executeAsOne()
    }

    override fun renamePlaylist(id: Long, name: String) {
        collection.renamePlaylist(name, id)
    }

    override fun deletePlaylist(id: Long): Unit = db.transaction {
        collection.clearPlaylist(id)
        collection.deletePlaylist(id)
    }

    override fun playlistTracks(id: Long, playableOnly: Boolean): Flow<List<Track>> =
        if (playableOnly) live { collection.playlistPlayable(id, it) } else collection.playlistTracks(id).listFlow()

    override fun setPlaylistItems(id: Long, items: List<MediaId>): Unit = db.transaction {
        collection.clearPlaylist(id)
        items.forEachIndexed { position, item -> collection.insertPlaylistItem(id, position.toLong(), item.value) }
        items.forEach { media.engage(it.value) }
    }

    override fun addToPlaylist(id: Long, items: List<MediaId>): Unit = db.transaction {
        val start = collection.playlistTracks(id).executeAsList().size
        items.forEachIndexed { i, item -> collection.insertPlaylistItem(id, (start + i).toLong(), item.value) }
        items.forEach { media.engage(it.value) }
    }

    override fun setKept(collection: String, kept: Boolean, nowMs: Long) {
        val queries = this.collection
        db.transaction {
            if (kept) {
                queries.keep(collection, nowMs)
                media.engage(collection)
            } else {
                queries.unkeep(collection)
            }
        }
    }

    override fun isKept(collection: String): Flow<Boolean> =
        this.collection.isKept(collection).asFlow().mapToOne(Dispatchers.Default).map { it > 0 }

    override fun keptTracks(): List<Track> = collection.keptTracks().executeAsList().map { it.toItem() as Track }

    override fun keptVideos(): List<MediaId> = collection.keptVideos().executeAsList().map(::MediaId)

    override fun keptNow(collection: String): Boolean = this.collection.isKept(collection).executeAsOne() > 0

    override fun keptAmong(collections: Collection<String>): Flow<Set<String>> =
        if (collections.isEmpty()) {
            flowOf(emptySet())
        } else {
            collection.keptAmong(collections).asFlow().mapToList(Dispatchers.Default).map { it.toSet() }
        }

    override fun playlistsWith(id: MediaId): List<Long> = collection.playlistsWithItem(id.value).executeAsList()

    override fun keptParts(): List<BookPart> = collection.keptParts().executeAsList().map { it.toItem() as BookPart }

    override fun keptBooks(): List<Book> = collection.keptBooks().executeAsList().map { it.toItem(chapters = false) as Book }
}
