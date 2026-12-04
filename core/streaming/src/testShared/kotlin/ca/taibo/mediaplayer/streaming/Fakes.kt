package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.engine.NetworkHealth
import ca.taibo.mediaplayer.engine.NetworkRules
import ca.taibo.mediaplayer.engine.PrivacyMode
import ca.taibo.mediaplayer.engine.SearchMode
import ca.taibo.mediaplayer.engine.StreamException
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.engine.SubtitleStream
import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentHit
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.engine.TorrentStats
import ca.taibo.mediaplayer.engine.TorrentSubtitle
import kotlinx.coroutines.flow.first

internal class FakeStreaming : Streaming {
    val torrentsByLink = mutableMapOf<String, TorrentInfo>()
    val added = mutableMapOf<String, TorrentInfo>()
    val progress = mutableMapOf<Pair<String, Int>, Long>()
    var hits = listOf<TorrentHit>()
    var store = 0L
    val played = mutableListOf<Pair<String, Int>>()
    var stopped = 0
    /** Download speed per torrent; unset ones are fast. */
    val speed = mutableMapOf<String, Long>()

    /** Live peers per torrent; unset ones have 3 while data comes. */
    val peers = mutableMapOf<String, Int>()

    /** Runs as each torrent opens, after it is added, as an engine call failing midway would. */
    var onOpen: (String) -> Unit = {}

    override fun open(link: String, timeoutSecs: Int): TorrentInfo =
        (torrentsByLink[link] ?: throw StreamException("no peers", timedOut = true)).also {
            added[it.infoHash] = it
            onOpen(link)
        }

    override fun added(infoHash: String) = added[infoHash]

    override fun streamUrl(infoHash: String, file: Int) = "http://127.0.0.1:1/s/$infoHash/$file"

    override fun play(infoHash: String, file: Int) {
        played += infoHash to file
    }

    override fun reportPosition(positionMs: Long, durationMs: Long?) = Unit

    override fun stopPlayback() {
        stopped++
    }

    override fun stats(infoHash: String): TorrentStats {
        val info = added.getValue(infoHash)
        val bytes = info.files.map { progress[infoHash to it.index] ?: 0 }
        val bps = speed[infoHash] ?: 1_000_000
        return TorrentStats("live", bps, 0, peers[infoHash] ?: if (bps > 0) 3 else 0, 3, bytes, List(64) { 0 }, null)
    }

    /** While set, files aren't saved yet and this says why. */
    var saving: String? = null

    override fun savedFile(infoHash: String, file: Int) = if (saving == null) "/engine/$infoHash/$file.flac" else null

    override fun saveState(infoHash: String, file: Int) = saving

    val downloads = mutableListOf<Pair<String, Int>>()

    override fun download(infoHash: String, file: Int) {
        downloads += infoHash to file
    }

    val prefetches = mutableListOf<Pair<String, Int>>()

    override fun prefetch(infoHash: String, file: Int) {
        prefetches += infoHash to file
    }

    val stoppedPrefetches = mutableListOf<Pair<String, Int>>()

    override fun stopPrefetch(infoHash: String, file: Int) {
        stoppedPrefetches += infoHash to file
    }

    // As the engine does, any case of a hash names the same torrent.
    override fun remove(infoHash: String) {
        added.keys.removeAll { it.equals(infoHash, ignoreCase = true) }
    }

    override fun torrents() = added.keys.toList()

    override fun storeBytes() = store

    var appliedRules = NetworkRules()
    var privacy: PrivacyMode = PrivacyMode.Direct

    override fun setPrivacy(mode: PrivacyMode): NetworkHealth {
        privacy = mode
        return networkHealth()
    }

    /** Null makes the health check fail. */
    var health: NetworkHealth? = NetworkHealth("direct", "direct", null, null, trafficAllowed = true, killSwitchEngaged = false)

    override fun networkHealth() = health ?: throw StreamException("engine stopped")

    override fun setRules(rules: NetworkRules) {
        appliedRules = rules
    }

    var searchFails = false
    var searches = 0

    /** Runs during each search, as other parts of the app do work meanwhile. */
    var onSearch: () -> Unit = {}

    /** Answers by query where set; [hits] answers the rest. */
    val byQuery = mutableMapOf<String, List<TorrentHit>>()
    val queries = mutableListOf<String>()
    val modes = mutableListOf<SearchMode>()

    override fun search(query: String, mode: SearchMode): List<TorrentHit> {
        searches++
        queries += query
        modes += mode
        onSearch()
        if (searchFails) throw StreamException("search down")
        return byQuery[query] ?: hits
    }

    /** Subtitle files per torrent and video file. */
    val subtitleFiles = mutableMapOf<Pair<String, Int>, List<TorrentSubtitle>>()

    /** Subtitle files that never finish downloading. */
    val stalledSubtitles = mutableSetOf<Int>()

    /** Subtitle downloads asked for, and requests cancelled. */
    val subtitleCalls = mutableListOf<Int>()
    val cancelledRequests = mutableListOf<Long>()

    override fun subtitles(infoHash: String, file: Int) =
        if (infoHash in added) subtitleFiles[infoHash to file].orEmpty() else throw StreamException("not added", notFound = true)

    /** While set, subtitle downloads block until their request is cancelled, as a stuck engine read does. */
    var blockSubtitles: java.util.concurrent.CountDownLatch? = null
    val subtitleStarted = java.util.concurrent.CountDownLatch(1)

    override fun cancelSubtitles(request: Long) {
        synchronized(cancelledRequests) { cancelledRequests += request }
        blockSubtitles?.countDown()
    }

    override fun subtitleUrl(infoHash: String, file: Int, timeoutSecs: Int, request: Long): SubtitleStream {
        synchronized(subtitleCalls) { subtitleCalls += file }
        blockSubtitles?.let {
            subtitleStarted.countDown()
            it.await()
            throw StreamException("cancelled")
        }
        if (file in stalledSubtitles) throw StreamException("didn't download in time", timedOut = true)
        val path = subtitleFiles.values.flatten().first { it.index == file }.path
        return SubtitleStream("http://127.0.0.1:1/s/$infoHash/$file", vtt = path.endsWith(".vtt"))
    }

    /** Runs before each file match, to make the engine fail mid-resolve. */
    var matchHook: () -> Unit = {}

    override fun matchTrackFiles(title: String, torrentTitle: String, files: List<TorrentFileInfo>): List<Int> {
        matchHook()
        val wanted = title.lowercase()
        return files.filter { it.path.lowercase().contains(wanted) }.map { it.index }
    }
}

internal class FakeFiles : CacheFiles {
    val files = mutableMapOf<String, Long>()

    override fun exists(path: String) = path in files

    override fun size(path: String) = files[path] ?: 0

    override fun moveIn(from: String, name: String): String {
        val to = "/cache/$name"
        files[to] = files.remove(from) ?: 100
        return to
    }

    override fun delete(path: String) {
        files.remove(path)
    }
}
