package ca.taibo.mediaplayer.db

import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.flow.map

/** Suggested albums and the signals they are ranked by. */
interface DiscoveryStore {
    /** Adds [s] unless it is suggested already or the library has the album. True when added. */
    fun suggest(s: SuggestedAlbum): Boolean

    fun suggestion(album: MediaId): SuggestedAlbum?

    fun suggestions(state: SuggestionState): List<SuggestedAlbum>

    fun suggestions(): List<SuggestedAlbum>

    fun setSuggestionState(album: MediaId, state: SuggestionState, checkedAtMs: Long)

    fun setSuggestionScore(album: MediaId, score: Double)

    fun suggestionCounts(): Map<SuggestionState, Long>

    /**
     * What the row may show, best first: verified since [freshSinceMs] while torrents play and
     * [streams] allows them, or on the device.
     */
    fun shownSuggestions(freshSinceMs: Long, streams: Boolean = true): List<SuggestedAlbum>

    /** Albums the user has, as (artist line, title). */
    fun ownedAlbums(): List<Pair<String?, String>>

    /** Artists the user has music by, as (id, name). */
    fun ownedArtists(): List<Pair<MediaId, String>>

    /** Plays since [sinceMs], and every like, playlist entry and kept album, by artist. */
    fun artistSignals(sinceMs: Long): ArtistSignals

    fun artistLink(artist: MediaId): ArtistLink?

    fun saveArtistLink(artist: MediaId, link: ArtistLink)
}

internal class SqlDiscovery(rows: LibraryRows) : SqlStore(rows), DiscoveryStore {
    override fun suggest(s: SuggestedAlbum): Boolean = db.transactionWithResult {
        media.insertSuggestion(
            s.albumId.value, s.catalogId, s.origin.name.lowercase(), s.seedArtist.value, s.artistName, s.catalogArtistId,
            s.title, s.year?.toLong(), s.kind, s.coverUrl, s.score, s.state.name.lowercase(), s.checkedAtMs, s.createdAtMs,
        )
        media.changes().executeAsOne() > 0
    }

    override fun suggestion(album: MediaId): SuggestedAlbum? = media.suggestion(album.value).executeAsOneOrNull()?.toSuggested()

    override fun suggestions(state: SuggestionState): List<SuggestedAlbum> =
        media.suggestionsIn(state.name.lowercase()).executeAsList().map { it.toSuggested() }

    override fun suggestions(): List<SuggestedAlbum> = media.allSuggestions().executeAsList().map { it.toSuggested() }

    override fun setSuggestionState(album: MediaId, state: SuggestionState, checkedAtMs: Long) {
        
            media.setSuggestionState(state.name.lowercase(), checkedAtMs, album.value)
    }

    override fun setSuggestionScore(album: MediaId, score: Double) {
        media.setSuggestionScore(score, album.value)
    }

    override fun suggestionCounts(): Map<SuggestionState, Long> =
        media.suggestionCounts().executeAsList().associate { suggestionState(it.state) to it.n }

    override fun shownSuggestions(freshSinceMs: Long, streams: Boolean): List<SuggestedAlbum> =
        media.shownSuggestions(freshSinceMs, if (streams && rows.streams.value) 1L else 0L).executeAsList().map { it.toSuggested() }

    override fun ownedAlbums(): List<Pair<String?, String>> = media.ownedAlbums().executeAsList().map { it.subtitle to it.title }

    override fun ownedArtists(): List<Pair<MediaId, String>> = media.ownedArtists().executeAsList().map { MediaId(it.id) to it.title }

    override fun artistSignals(sinceMs: Long): ArtistSignals {
        fun counts(rows: List<Pair<String?, Long>>) = rows.mapNotNull { (id, n) -> id?.let { MediaId(it) to n } }.toMap()
        return ArtistSignals(
            media.artistPlays(sinceMs).executeAsList()
                .mapNotNull { row -> row.artist_id?.let { MediaId(it) to row.played_at } }
                .groupBy({ it.first }, { it.second }),
            counts(media.artistLikes().executeAsList().map { it.artist_id to it.n }),
            counts(media.artistPlaylistEntries().executeAsList().map { it.artist_id to it.n }),
            counts(media.artistKeptAlbums().executeAsList().map { it.artist_id to it.n }),
        )
    }

    override fun artistLink(artist: MediaId): ArtistLink? =
        media.artistLink(artist.value).executeAsOneOrNull()?.let { ArtistLink(it.mbid, it.catalog_id, it.checked_at) }

    override fun saveArtistLink(artist: MediaId, link: ArtistLink) {
        
            media.saveArtistLink(Artist_link(artist.value, link.mbid, link.catalogId, link.checkedAtMs))
    }

    private fun suggestionState(name: String) = SuggestionState.valueOf(name.replaceFirstChar(Char::uppercase))

    private fun Suggestion.toSuggested() = SuggestedAlbum(
        MediaId(album_id), catalog_id, SuggestionOrigin.valueOf(origin.replaceFirstChar(Char::uppercase)), MediaId(seed_artist),
        artist_name, catalog_artist_id, title, year?.toInt(), kind, cover_url, score, suggestionState(state), checked_at, created_at,
    )
}
