package ca.taibo.mediaplayer.db

import app.cash.sqldelight.coroutines.asFlow
import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold

/** Torrents the app streamed from, what the resolver found, and the cache. */
interface TorrentStore {
    fun saveTorrent(torrent: StoredTorrent, nowMs: Long)

    fun torrent(infoHash: String): StoredTorrent?

    fun forgetTorrent(infoHash: String)

    /** True while any item streams from the torrent, so its link must stay. */
    fun hasTorrentSources(infoHash: String): Boolean

    fun saveFinding(id: MediaId, finding: Finding)

    fun finding(id: MediaId): Finding?

    /** Findings for [parent]'s children, such as an album's tracks, by item. */
    fun findingsUnder(parent: MediaId): Map<MediaId, Finding>

    fun candidates(album: MediaId): List<TorrentCandidate>

    /** Replaces [album]'s candidates. */
    fun saveCandidates(album: MediaId, candidates: List<TorrentCandidate>)

    fun saveCandidate(album: MediaId, c: TorrentCandidate)

    /** Every cached file, least recently played first. */
    fun cacheEntries(): List<CacheEntry>

    /** Info hashes whose torrent still has to serve a file that isn't cached yet. */
    fun torrentsInUse(): Set<String>

    /**
     * Counts changes to any item's sources, for availability badges. A count, not Unit, so
     * Compose state sees each change as a new value.
     */
    fun sourcesChanged(): Flow<Long>
}

internal class SqlTorrents(rows: LibraryRows) : SqlStore(rows), TorrentStore {
    override fun saveTorrent(torrent: StoredTorrent, nowMs: Long) {
        
            stream.saveTorrent(Torrent(torrent.infoHash, torrent.link, torrent.name, nowMs))
    }

    override fun torrent(infoHash: String): StoredTorrent? =
        stream.torrent(infoHash).executeAsOneOrNull()?.let { StoredTorrent(it.info_hash, it.link, it.name) }

    override fun forgetTorrent(infoHash: String) {
        stream.forgetTorrent(infoHash)
    }

    override fun hasTorrentSources(infoHash: String): Boolean = playback.torrentSourceCount(infoHash).executeAsOne() > 0

    override fun saveFinding(id: MediaId, finding: Finding) {
        stream.saveResolution(
            Resolution(
                id.value,
                when {
                    finding.found -> "found"
                    finding.searchFailed -> "failed"
                    else -> "missing"
                },
                finding.infoHash, finding.checkedAtMs,
            ),
        )
    }

    override fun finding(id: MediaId): Finding? = stream.resolution(id.value).executeAsOneOrNull()?.toFinding()

    override fun findingsUnder(parent: MediaId): Map<MediaId, Finding> =
        stream.resolutionsUnder(parent.value).executeAsList().associate { MediaId(it.item_id) to it.toFinding() }

    override fun candidates(album: MediaId): List<TorrentCandidate> = stream.candidates(album.value).executeAsList().map {
        TorrentCandidate(
            it.link, it.title, it.seeders?.toInt(), it.web_seed != 0L, it.size_bytes, it.rank.toInt(),
            CandidateState.valueOf(it.state.replaceFirstChar(Char::uppercase)), it.info_hash, it.matched?.toInt(),
            it.peers?.toInt(),
        )
    }

    override fun saveCandidates(album: MediaId, candidates: List<TorrentCandidate>): Unit = db.transaction {
        stream.clearCandidates(album.value)
        candidates.forEach { saveCandidate(album, it) }
    }

    override fun saveCandidate(album: MediaId, c: TorrentCandidate) {
        stream.saveCandidate(
            Candidate(
                album.value, c.link, c.title, c.seeders?.toLong(), if (c.webSeed) 1 else 0, c.sizeBytes, c.rank.toLong(),
                c.state.name.lowercase(), c.infoHash, c.matched?.toLong(), c.peers?.toLong(),
            ),
        )
    }

    override fun cacheEntries(): List<CacheEntry> = stream.cacheEntries().executeAsList().map {
        CacheEntry(MediaId(it.item_id), it.location, it.size_bytes ?: 0, it.pinned, it.last_used)
    }

    override fun torrentsInUse(): Set<String> = stream.torrentsInUse().executeAsList().toSet()

    override fun sourcesChanged(): Flow<Long> = stream.cacheEntries().asFlow().runningFold(0L) { n, _ -> n + 1 }

    private fun Resolution.toFinding() = Finding(state == "found", info_hash, checked_at, searchFailed = state == "failed")
}
