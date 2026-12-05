package ca.taibo.mediaplayer.player

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.flow.first

/** The application implements this so [PlaybackService] can offer the library to Android Auto. */
interface LibraryHost {
    val library: MediaLibrary
    val queueItems: QueueItems
}

/**
 * The library as Media3 browse nodes, for Android Auto and other media browsers.
 *
 * Node ids: `root`, the four tabs, `artist|<id>`, `album|<id>`, `playlist|<id>`, `liked`, and
 * `track|<container>|<trackId>`. A track carries its container so tapping it queues the rest.
 * Only what can play now is listed: a car can't show a greyed-out row. All calls block on the
 * database; run them off the main thread.
 */
class LibraryTree(private val library: MediaLibrary, private val queueItems: QueueItems) {
    val root: MediaItem = folder(ROOT, "Media Player")

    suspend fun children(parentId: String): List<MediaItem> = when {
        parentId == ROOT -> listOf(
            folder(RECENT, "Recent"),
            folder(ARTISTS, "Artists"),
            folder(ALBUMS, "Albums"),
            folder(PLAYLISTS, "Playlists"),
        )
        parentId == ARTISTS -> library.artists().first().map(::artistNode)
        parentId == ALBUMS -> library.albums().first().map { albumNode(it, playable = true) }
        parentId.startsWith(ARTIST) -> artistChildren(parentId)
        // A playlist with nothing to play now would open to an empty list, so it stays out.
        parentId == PLAYLISTS -> listOfNotNull(
            folder(LIKED, "Liked songs", MediaMetadata.MEDIA_TYPE_PLAYLIST)
                .takeIf { library.likedTracks(playableOnly = true).first().isNotEmpty() },
        ) + library.playlists().first().filter { it.playable > 0 }.map {
            folder("$PLAYLIST${it.id}", it.name, MediaMetadata.MEDIA_TYPE_PLAYLIST)
        }
        else -> tracksIn(parentId).map { trackNode(parentId, it) }
    }

    suspend fun item(mediaId: String): MediaItem? = when {
        mediaId == ROOT -> root
        mediaId.startsWith(TRACK) -> {
            val (container, id) = splitTrack(mediaId)
            (library.item(MediaId(id)) as? Track)?.let { trackNode(container, it) }
        }
        mediaId.startsWith(ARTIST) -> (library.item(MediaId(mediaId.removePrefix(ARTIST))) as? Artist)?.let(::artistNode)
        mediaId.startsWith(ALBUM) ->
            (library.item(MediaId(mediaId.removePrefix(ALBUM))) as? Album)?.let { albumNode(it, library.hasPlayableTrack(it.id)) }
        else -> children(ROOT).firstOrNull { it.mediaId == mediaId }
    }

    fun search(query: String): List<MediaItem> = library.search(query, setOf(MediaKind.Music), playableOnly = true).mapNotNull {
        when (it) {
            is Track -> trackNode(SINGLE, it)
            is Album -> albumNode(it, playable = true)
            is Artist -> artistNode(it)
            else -> null
        }
    }

    /**
     * The queue for what a browser asked to play: a tapped track with its container, a whole
     * container, or a voice search. The index is where to start in the returned items.
     */
    suspend fun playable(requested: List<MediaItem>): Pair<List<MediaItem>, Int> {
        val one = requested.singleOrNull()
        val query = one?.requestMetadata?.searchQuery
        val (tracks, startId) = when {
            query != null -> fromSearch(query) to null
            one != null && one.mediaId.startsWith(TRACK) -> {
                val (container, id) = splitTrack(one.mediaId)
                val listed = if (container == SINGLE) emptyList() else tracksIn(container)
                val tracks = listed.ifEmpty { listOfNotNull(library.item(MediaId(id)) as? Track) }
                tracks to id
            }
            one != null -> tracksIn(one.mediaId) to null
            else -> requested.mapNotNull { trackOf(it.mediaId) } to null
        }
        val items = queueItems.items(tracks, lazy = true)
        val start = items.indexOfFirst { queueItems.entry(it.mediaId)?.item?.id?.value == startId }
        return items to start.coerceAtLeast(0)
    }

    private suspend fun fromSearch(query: String): List<Track> {
        if (query.isBlank()) return library.tracks().first().shuffled()
        val hits = library.search(query, setOf(MediaKind.Music), limit = 20, playableOnly = true)
        return when (val top = hits.firstOrNull()) {
            is Album -> library.playableTracksOf(top.id).first()
            is Artist -> library.tracksBy(top.id).first()
            is Track -> listOf(top) + hits.filterIsInstance<Track>().drop(1)
            else -> emptyList()
        }
    }

    /**
     * An artist's playable albums, then their playable songs on no such album: loose files, or
     * songs on someone else's album. Without the songs, an artist listed for them alone would
     * open to nothing.
     */
    private suspend fun artistChildren(node: String): List<MediaItem> {
        val artist = MediaId(node.removePrefix(ARTIST))
        val albums = library.albumsBy(artist).first()
        val onAlbums = albums.map { it.id }.toSet()
        val loose = library.tracksBy(artist).first().filter { it.albumId !in onAlbums }
        return albums.map { albumNode(it, playable = true) } + loose.map { trackNode(node, it) }
    }

    private suspend fun tracksIn(container: String): List<Track> = when {
        container == RECENT -> library.recentlyPlayed(50, setOf(MediaKind.Music)).filterIsInstance<Track>()
        container == LIKED -> library.likedTracks(playableOnly = true).first()
        container.startsWith(ALBUM) -> library.playableTracksOf(MediaId(container.removePrefix(ALBUM))).first()
        container.startsWith(ARTIST) -> library.tracksBy(MediaId(container.removePrefix(ARTIST))).first()
        container.startsWith(PLAYLIST) ->
            container.removePrefix(PLAYLIST).toLongOrNull()?.let { library.playlistTracks(it, playableOnly = true).first() }.orEmpty()
        else -> emptyList()
    }

    private fun trackOf(mediaId: String): Track? =
        if (mediaId.startsWith(TRACK)) library.item(MediaId(splitTrack(mediaId).second)) as? Track else null

    private fun splitTrack(mediaId: String): Pair<String, String> {
        val rest = mediaId.removePrefix(TRACK)
        return rest.substringBeforeLast('|') to rest.substringAfterLast('|')
    }

    private fun trackNode(container: String, track: Track) = MediaItem.Builder()
        .setMediaId("$TRACK$container|${track.id.value}")
        .setMediaMetadata(queueItems.metadata(track).setIsPlayable(true).setIsBrowsable(false).build())
        .build()

    private fun artistNode(artist: Artist) =
        folder("$ARTIST${artist.id.value}", artist.title, MediaMetadata.MEDIA_TYPE_ARTIST, artist.artworkUrl)

    private fun albumNode(album: Album, playable: Boolean) = MediaItem.Builder()
        .setMediaId("$ALBUM${album.id.value}")
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(album.title)
                .setArtist(album.artistName)
                .setArtworkUri(queueItems.artworkUri(album.artworkUrl))
                .setIsBrowsable(true)
                // Lets the car offer "play album" without opening it first.
                .setIsPlayable(playable)
                .setMediaType(MediaMetadata.MEDIA_TYPE_ALBUM)
                .build(),
        )
        .build()

    private fun folder(
        id: String,
        title: String,
        type: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
        artworkUrl: String? = null,
    ) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtworkUri(queueItems.artworkUri(artworkUrl))
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(type)
                .build(),
        )
        .build()

    private companion object {
        const val ROOT = "root"
        const val RECENT = "recent"
        const val ARTISTS = "artists"
        const val ALBUMS = "albums"
        const val PLAYLISTS = "playlists"
        const val LIKED = "liked"
        const val SINGLE = "single"
        const val ARTIST = "artist|"
        const val ALBUM = "album|"
        const val PLAYLIST = "playlist|"
        const val TRACK = "track|"
    }
}
