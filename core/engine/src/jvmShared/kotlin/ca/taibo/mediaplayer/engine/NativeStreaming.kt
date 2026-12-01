package ca.taibo.mediaplayer.engine

import ca.taibo.mediaplayer.engine.ffi.Catalog
import ca.taibo.mediaplayer.engine.ffi.CatalogAlbum as FfiCatalogAlbum
import ca.taibo.mediaplayer.engine.ffi.CatalogAlbumDetail as FfiCatalogAlbumDetail
import ca.taibo.mediaplayer.engine.ffi.CatalogArtist as FfiCatalogArtist
import ca.taibo.mediaplayer.engine.ffi.CatalogException as FfiCatalogException
import ca.taibo.mediaplayer.engine.ffi.ListenBrainz
import ca.taibo.mediaplayer.engine.ffi.StreamException as FfiStreamException
import ca.taibo.mediaplayer.engine.ffi.NetworkHealth as FfiNetworkHealth
import ca.taibo.mediaplayer.engine.ffi.NetworkSetup
import ca.taibo.mediaplayer.engine.ffi.Streamer
import ca.taibo.mediaplayer.engine.ffi.checkWireguard as ffiCheckWireguard
import ca.taibo.mediaplayer.engine.ffi.TorrentFile
import ca.taibo.mediaplayer.engine.ffi.TorrentSummary
import ca.taibo.mediaplayer.engine.ffi.UploadPolicy as FfiUploadPolicy
import ca.taibo.mediaplayer.engine.ffi.WebCatalog
import ca.taibo.mediaplayer.engine.ffi.WebSource
import ca.taibo.mediaplayer.engine.ffi.matchTrackFiles

private class NativeStreaming(val streamer: Streamer) : Streaming {
    override fun open(link: String, timeoutSecs: Int) = call { streamer.open(link, timeoutSecs.toUInt()).toInfo() }

    override fun added(infoHash: String) = streamer.added(infoHash)?.toInfo()

    override fun streamUrl(infoHash: String, file: Int) = call { streamer.streamUrl(infoHash, file.toUInt()) }

    override fun play(infoHash: String, file: Int) = call { streamer.play(infoHash, file.toUInt()) }

    override fun reportPosition(positionMs: Long, durationMs: Long?) =
        streamer.reportPosition(positionMs.coerceAtLeast(0).toULong(), durationMs?.coerceAtLeast(0)?.toULong())

    override fun stopPlayback() = streamer.stopPlayback()

    override fun stats(infoHash: String) = call {
        val s = streamer.stats(infoHash)
        TorrentStats(
            state = s.state,
            downloadBps = s.downloadBps.toLong(),
            uploadBps = s.uploadBps.toLong(),
            peersLive = s.peersLive.toInt(),
            peersSeen = s.peersSeen.toInt(),
            fileBytes = s.fileBytes.map { it.toLong() },
            pieces = s.pieces.map { it.toInt() },
            error = s.error,
        )
    }

    override fun savedFile(infoHash: String, file: Int) = call { streamer.savedFile(infoHash, file.toUInt()) }

    override fun download(infoHash: String, file: Int) = call { streamer.download(infoHash, file.toUInt()) }

    override fun remove(infoHash: String) = call { streamer.remove(infoHash) }

    override fun torrents(): List<String> = streamer.torrents()

    override fun storeBytes() = streamer.storeBytes().toLong()

    override fun setRules(rules: NetworkRules) = streamer.setRules(
        ca.taibo.mediaplayer.engine.ffi.NetworkRules(
            downloadsPaused = rules.downloadsPaused,
            upload = when (rules.upload) {
                UploadPolicy.Off -> FfiUploadPolicy.OFF
                UploadPolicy.WhilePlaying -> FfiUploadPolicy.WHILE_PLAYING
                UploadPolicy.Always -> FfiUploadPolicy.ALWAYS
            },
            downloadLimitBps = rules.downloadLimitBps?.coerceIn(1, UInt.MAX_VALUE.toLong())?.toUInt(),
            uploadLimitBps = rules.uploadLimitBps?.coerceIn(1, UInt.MAX_VALUE.toLong())?.toUInt(),
        ),
    )

    override fun search(query: String, music: Boolean) = call {
        streamer.search(query, music).map {
            TorrentHit(
                it.title, it.link, it.infoHash, it.sizeBytes?.toLong(), it.seeders?.toInt(), it.webSeed, it.score,
            )
        }
    }

    override fun setPrivacy(mode: PrivacyMode) = call { streamer.setNetwork(mode.toSetup()).toHealth() }

    override fun networkHealth() = streamer.networkHealth().toHealth()

    override fun matchTrackFiles(title: String, torrentTitle: String, files: List<TorrentFileInfo>): List<Int> =
        matchTrackFiles(
            title, torrentTitle,
            files.map { TorrentFile(it.index.toUInt(), it.path, it.sizeBytes.toULong(), it.audio, it.video) },
        ).map { it.index.toInt() }

    private fun <T> call(block: () -> T): T = try {
        block()
    } catch (e: FfiStreamException) {
        throw StreamException(e.reason(), timedOut = e is FfiStreamException.TimedOut, notFound = e is FfiStreamException.NotFound)
    }

    private fun TorrentSummary.toInfo() = TorrentInfo(
        infoHash, name,
        files.map { TorrentFileInfo(it.index.toInt(), it.path, it.sizeBytes.toLong(), it.audio, it.video) },
    )
}

private class NativeCatalog(private val catalog: Catalog) : MusicCatalog {
    override fun searchArtists(query: String) = catalogCall { catalog.searchArtists(query).map { it.toArtist() } }

    override fun artistAlbums(artistId: String) = catalogCall { catalog.artistAlbums(artistId).map { it.toAlbum() } }

    override fun cancelSearch() = catalog.cancelSearch()

    override fun album(albumId: String) = catalogCall { catalog.album(albumId).toDetail() }

    override fun lookupMusicBrainzArtists(query: String) = catalogCall { catalog.lookupArtists(query).map { it.toArtist() } }
}

private class NativeWebCatalog(private val catalog: WebCatalog) : MusicCatalog {
    override fun searchArtists(query: String) = catalogCall { catalog.searchArtists(query).map { it.toArtist() } }

    override fun artistAlbums(artistId: String) = catalogCall { catalog.artistAlbums(artistId).map { it.toAlbum() } }

    override fun album(albumId: String) = catalogCall { catalog.album(albumId).toDetail() }

    override fun artistPhoto(artistId: String) = catalogCall { catalog.artistPhoto(artistId) }
}

private fun FfiCatalogArtist.toArtist() = CatalogArtist(id, name, disambiguation, country)

private fun FfiCatalogAlbum.toAlbum() = CatalogAlbum(id, title, year, kind, coverUrl)

private fun FfiCatalogAlbumDetail.toDetail() = CatalogAlbumDetail(
    id, title, artistId, artistName, year, coverUrl,
    tracks.map { CatalogTrack(it.id, it.title, it.disc.toInt(), it.number.toInt(), it.durationMs?.toLong(), it.artist) },
)

private fun <T> catalogCall(block: () -> T): T = try {
    block()
} catch (e: FfiCatalogException) {
    throw when (e) {
        is FfiCatalogException.Refused -> CatalogException(e.reason)
        is FfiCatalogException.Failed -> CatalogException(e.reason)
        is FfiCatalogException.Superseded -> CatalogSupersededException()
    }
}

/** The generated engine object behind [this], for the desktop's audio output to stream from. */
fun Streaming.nativeStreamer(): Streamer? = (this as? NativeStreaming)?.streamer

private fun PrivacyMode.toSetup(): NetworkSetup = when (this) {
    PrivacyMode.Direct -> NetworkSetup.Direct
    is PrivacyMode.Socks5 -> NetworkSetup.Socks5(host, port.coerceIn(0, 65_535).toUShort(), username, password)
    is PrivacyMode.WireGuard -> NetworkSetup.WireGuard(config)
    is PrivacyMode.Hold -> NetworkSetup.Hold(reason)
}

private fun FfiNetworkHealth.toHealth() = NetworkHealth(mode, state, reason, endpoint, trafficAllowed, killSwitchEngaged)

actual fun checkWireGuard(config: String): String? = try {
    ffiCheckWireguard(config).endpoint
} catch (e: FfiStreamException) {
    throw StreamException(e.reason())
}

actual fun startStreaming(dataDir: String, privacy: PrivacyMode): Streaming = try {
    NativeStreaming(Streamer(dataDir, privacy.toSetup()))
} catch (e: FfiStreamException) {
    throw StreamException(e.reason())
} catch (e: Throwable) {
    throw EngineUnavailableException(e)
}

actual fun openMusicCatalog(cacheDir: String?): MusicCatalog = try {
    CombinedCatalog(
        fast = listOf(
            "dz" to NativeWebCatalog(WebCatalog(WebSource.DEEZER, cacheDir)),
            "it" to NativeWebCatalog(WebCatalog(WebSource.ITUNES, cacheDir)),
        ),
        musicBrainz = NativeCatalog(Catalog(cacheDir)),
        musicBrainzPhotos = NativeWebCatalog(WebCatalog(WebSource.THE_AUDIO_DB, cacheDir)),
        similar = similarArtists(cacheDir),
    )
} catch (e: Throwable) {
    throw EngineUnavailableException(e)
}

// Without ListenBrainz only similar artists go missing, so its failure stays here.
private fun similarArtists(cacheDir: String?): ((String) -> List<SimilarArtist>)? =
    runCatching { ListenBrainz(cacheDir) }.getOrNull()?.let { lb ->
        { mbid -> catalogCall { lb.similarArtists(mbid).map { SimilarArtist(it.mbid, it.name, it.score) } } }
    }

// UniFFI's own message is "reason=…"; the field holds the sentence to show.
private fun FfiStreamException.reason(): String = when (this) {
    is FfiStreamException.Refused -> reason
    is FfiStreamException.NotFound -> reason
    is FfiStreamException.TimedOut -> reason
    is FfiStreamException.Failed -> reason
}
