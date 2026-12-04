package ca.taibo.mediaplayer.engine

import ca.taibo.mediaplayer.engine.catalog.ffi.BookHit as FfiBookHit
import ca.taibo.mediaplayer.engine.catalog.ffi.Catalog
import ca.taibo.mediaplayer.engine.catalog.ffi.CatalogAlbum as FfiCatalogAlbum
import ca.taibo.mediaplayer.engine.catalog.ffi.CatalogAlbumDetail as FfiCatalogAlbumDetail
import ca.taibo.mediaplayer.engine.catalog.ffi.CatalogArtist as FfiCatalogArtist
import ca.taibo.mediaplayer.engine.catalog.ffi.CatalogException as FfiCatalogException
import ca.taibo.mediaplayer.engine.catalog.ffi.CastMember as FfiCastMember
import ca.taibo.mediaplayer.engine.catalog.ffi.TmdbCatalog
import ca.taibo.mediaplayer.engine.catalog.ffi.VideoHit as FfiVideoHit
import ca.taibo.mediaplayer.engine.catalog.ffi.VideoKind as FfiVideoKind
import ca.taibo.mediaplayer.engine.catalog.ffi.ListenBrainz
import ca.taibo.mediaplayer.engine.ffi.StreamException as FfiStreamException
import ca.taibo.mediaplayer.engine.ffi.NetworkHealth as FfiNetworkHealth
import ca.taibo.mediaplayer.engine.ffi.NetworkSetup
import ca.taibo.mediaplayer.engine.ffi.SearchMode as FfiSearchMode
import ca.taibo.mediaplayer.engine.catalog.ffi.OpenLibrary
import ca.taibo.mediaplayer.engine.catalog.ffi.OpenSubtitles
import ca.taibo.mediaplayer.engine.catalog.ffi.SubtitleException as FfiSubtitleException
import ca.taibo.mediaplayer.engine.catalog.ffi.SubtitleQuery as FfiSubtitleQuery
import ca.taibo.mediaplayer.engine.catalog.ffi.opensubtitlesHash
import ca.taibo.mediaplayer.engine.ffi.Streamer
import ca.taibo.mediaplayer.engine.ffi.checkWireguard as ffiCheckWireguard
import ca.taibo.mediaplayer.engine.ffi.SubtitleStream as FfiSubtitleStream
import ca.taibo.mediaplayer.engine.ffi.TorrentFile
import ca.taibo.mediaplayer.engine.ffi.TorrentSubtitle as FfiTorrentSubtitle
import ca.taibo.mediaplayer.engine.ffi.TorrentSummary
import ca.taibo.mediaplayer.engine.ffi.UploadPolicy as FfiUploadPolicy
import ca.taibo.mediaplayer.engine.catalog.ffi.WebCatalog
import ca.taibo.mediaplayer.engine.catalog.ffi.WebSource
import ca.taibo.mediaplayer.engine.ffi.matchTrackFiles

private class NativeStreaming(val streamer: Streamer) : Streaming {
    override fun open(link: String, timeoutSecs: Int) = call { streamer.open(link, timeoutSecs.toUInt()).toInfo() }

    override fun added(infoHash: String) = streamer.added(infoHash)?.toInfo()

    override fun streamUrl(infoHash: String, file: Int) = call { streamer.streamUrl(infoHash, file.toUInt()) }

    override fun play(infoHash: String, file: Int) = call { streamer.play(infoHash, file.toUInt()) }

    override fun subtitles(infoHash: String, file: Int) = call { streamer.subtitles(infoHash, file.toUInt()).map { it.toSubtitle() } }

    override fun subtitleUrl(infoHash: String, file: Int, timeoutSecs: Int, request: Long) = call {
        streamer.subtitleUrl(infoHash, file.toUInt(), secondsArg(timeoutSecs), request.toULong()).toStream()
    }

    override fun cancelSubtitles(request: Long) = streamer.cancelSubtitles(request.toULong())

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

    override fun saveState(infoHash: String, file: Int) = call { streamer.saveState(infoHash, file.toUInt()) }

    override fun download(infoHash: String, file: Int) = call { streamer.download(infoHash, file.toUInt()) }

    override fun prefetch(infoHash: String, file: Int) = call { streamer.prefetch(infoHash, file.toUInt()) }

    override fun stopPrefetch(infoHash: String, file: Int) = call { streamer.stopPrefetch(infoHash, file.toUInt()) }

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

    override fun search(query: String, mode: SearchMode) = call {
        streamer.search(query, mode.toFfi()).map {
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

private fun SearchMode.toFfi() = when (this) {
    SearchMode.Video -> FfiSearchMode.VIDEO
    SearchMode.Music -> FfiSearchMode.MUSIC
    SearchMode.Books -> FfiSearchMode.BOOKS
}

internal fun FfiTorrentSubtitle.toSubtitle() = TorrentSubtitle(index.toInt(), path, language, forced, sdh)

internal fun FfiSubtitleStream.toStream() = SubtitleStream(url, vtt)

/** A wait in seconds as the engine takes it; a negative one means no wait. */
internal fun secondsArg(secs: Int): UInt = secs.coerceAtLeast(0).toUInt()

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

private class NativeVideoCatalog(private val tmdb: TmdbCatalog) : VideoCatalog {
    override fun searchMovies(query: String, year: Int?) = catalogCall { tmdb.searchMovies(query, year).map { it.toHit() } }

    override fun searchShows(query: String, year: Int?) = catalogCall { tmdb.searchShows(query, year).map { it.toHit() } }

    override fun searchVideos(query: String) = catalogCall { tmdb.searchVideos(query).map { it.toHit() } }

    override fun cancelSearch() = tmdb.cancelSearch()

    override fun lookupMovies(query: String, year: Int?) = catalogCall { tmdb.lookupMovies(query, year).map { it.toHit() } }

    override fun lookupShows(query: String, year: Int?) = catalogCall { tmdb.lookupShows(query, year).map { it.toHit() } }

    override fun movie(id: Long) = catalogCall {
        val m = tmdb.movie(id.toULong())
        MovieDetail(
            m.id.toLong(), m.title, m.originalTitle, m.year, m.overview, m.posterUrl, m.backdropUrl,
            m.runtimeMin?.toInt(), m.genres, m.cast.map { it.toCast() }, m.imdbId,
        )
    }

    override fun show(id: Long) = catalogCall {
        val s = tmdb.show(id.toULong())
        ShowDetail(
            s.id.toLong(), s.title, s.originalTitle, s.year, s.overview, s.posterUrl, s.backdropUrl,
            s.genres, s.cast.map { it.toCast() }, s.imdbId,
            s.seasons.map { SeasonSummary(it.number.toInt(), it.title, it.episodeCount.toInt(), it.year, it.overview, it.posterUrl) },
        )
    }

    override fun season(showId: Long, number: Int) = catalogCall {
        val s = tmdb.season(showId.toULong(), number.toUInt())
        SeasonDetail(
            s.id.toLong(), s.number.toInt(), s.title, s.overview, s.posterUrl,
            s.episodes.map {
                EpisodeDetail(
                    it.id.toLong(), it.season.toInt(), it.number.toInt(), it.title, it.overview, it.stillUrl, it.airDate,
                    it.runtimeMin?.toInt(), it.guestStars.map { g -> g.toCast() },
                )
            },
        )
    }

    override fun trending(kind: VideoKind) = catalogCall { tmdb.trending(kind.toFfi()).map { it.toHit() } }

    override fun checkKey() = catalogCall { tmdb.checkKey() }

    override fun externalIds(kind: VideoKind, id: Long) = catalogCall {
        val ids = tmdb.externalIds(kind.toFfi(), id.toULong())
        ExternalIds(ids.imdbId, ids.tvdbId?.toLong())
    }
}

private fun VideoKind.toFfi() = when (this) {
    VideoKind.Movie -> FfiVideoKind.MOVIE
    VideoKind.Show -> FfiVideoKind.SHOW
}

private fun FfiVideoHit.toHit() = VideoHit(
    id.toLong(), if (kind == FfiVideoKind.SHOW) VideoKind.Show else VideoKind.Movie,
    title, originalTitle, year, overview, posterUrl, backdropUrl,
)

private fun FfiCastMember.toCast() = CastMember(name, character, photoUrl)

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
        is FfiCatalogException.Refused -> CatalogRefusedException(e.reason)
        is FfiCatalogException.NotFound -> CatalogRefusedException(e.reason)
        is FfiCatalogException.KeyRefused -> CatalogKeyException(e.reason)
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

actual fun openVideoCatalog(apiKey: String, cacheDir: String?): VideoCatalog = try {
    NativeVideoCatalog(catalogCall { TmdbCatalog(apiKey, cacheDir) })
} catch (e: CatalogException) {
    throw e
} catch (e: Throwable) {
    throw EngineUnavailableException(e)
}

private class NativeBookCatalog(private val ol: OpenLibrary) : BookCatalog {
    override fun search(query: String) = catalogCall { ol.search(query).map { it.toHit() } }

    override fun cancelSearch() = ol.cancelSearch()

    override fun lookup(title: String, author: String?) = catalogCall { ol.lookup(title, author).map { it.toHit() } }

    override fun work(workId: String) = catalogCall {
        val w = ol.work(workId)
        BookDetail(w.workId, w.title, w.description, w.coverUrl)
    }
}

private fun FfiBookHit.toHit() = BookHit(workId, title, author, year, coverUrl)

actual fun openBookCatalog(cacheDir: String?): BookCatalog = try {
    NativeBookCatalog(catalogCall { OpenLibrary(cacheDir) })
} catch (e: CatalogException) {
    throw e
} catch (e: Throwable) {
    throw EngineUnavailableException(e)
}

private class NativeSubtitleSearch(private val client: OpenSubtitles) : SubtitleSearch {
    override fun search(query: SubtitleQuery) = subtitleCall {
        val q = FfiSubtitleQuery(
            query.fileHash, query.imdbId, query.season?.toUInt(), query.episode?.toUInt(), query.title, query.year,
            query.languages,
        )
        client.search(q).map {
            SubtitleHit(
                it.fileId.toLong(), it.language, it.release, it.downloadCount.toLong(), it.hashMatch, it.hearingImpaired,
                it.machineTranslated,
            )
        }
    }

    override fun download(fileId: Long, dest: String) = subtitleCall {
        val done = client.download(fileId.toULong(), dest)
        SubtitleDownload(done.remaining, done.resetTime)
    }
}

private fun <T> subtitleCall(block: () -> T): T = try {
    block()
} catch (e: FfiSubtitleException) {
    throw when (e) {
        is FfiSubtitleException.Refused -> CatalogRefusedException(e.reason)
        is FfiSubtitleException.KeyRefused -> CatalogKeyException(e.reason)
        is FfiSubtitleException.Failed -> CatalogException(e.reason)
        is FfiSubtitleException.QuotaExhausted -> SubtitleQuotaException(e.reason, e.resetTime)
    }
}

actual fun openSubtitleSearch(apiKey: String): SubtitleSearch = try {
    NativeSubtitleSearch(subtitleCall { OpenSubtitles(apiKey) })
} catch (e: CatalogException) {
    throw e
} catch (e: Throwable) {
    throw EngineUnavailableException(e)
}

actual fun subtitleHash(size: Long, head: ByteArray, tail: ByteArray): String? =
    if (size < 0) null else opensubtitlesHash(size.toULong(), head, tail)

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
