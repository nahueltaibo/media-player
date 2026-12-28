package ca.taibo.mediaplayer.jellyfin

import ca.taibo.mediaplayer.playback.MediaTrackOption
import ca.taibo.mediaplayer.playback.StreamSubtitle
import ca.taibo.mediaplayer.playback.languageBase
import ca.taibo.mediaplayer.streaming.ServerFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpClientOptions
import org.jellyfin.sdk.api.client.HttpMethod
import org.jellyfin.sdk.api.client.exception.ApiClientException
import org.jellyfin.sdk.api.client.exception.InvalidContentException
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.exception.SecureConnectionException
import org.jellyfin.sdk.api.client.extensions.authenticateUserByName
import org.jellyfin.sdk.api.client.extensions.authenticateWithQuickConnect
import org.jellyfin.sdk.api.client.extensions.authenticationApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.mediaInfoApi
import org.jellyfin.sdk.api.client.extensions.sessionApi
import org.jellyfin.sdk.api.client.extensions.systemApi
import org.jellyfin.sdk.api.okhttp.OkHttpFactory
import org.jellyfin.sdk.model.ClientInfo
import org.jellyfin.sdk.model.DeviceInfo
import org.jellyfin.sdk.model.api.AuthenticationResult
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.LocationType
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.PlaybackInfoDto
import org.jellyfin.sdk.model.api.SubtitleDeliveryMethod
import org.jellyfin.sdk.model.serializer.toUUID
import java.net.URLDecoder
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Talks to Jellyfin 12 and later through its Kotlin SDK. */
class JellyfinApi(
    /** Shown in Jellyfin's list of devices. */
    private val deviceName: String,
    private val appVersion: String,
    /** The video this device decodes; null means every kind. Read once, on first use. */
    formats: () -> List<VideoFormat>?,
) : ServerApi {
    private val factory by lazy { OkHttpFactory() }
    private val formats by lazy(formats)

    override fun connect(address: String, deviceId: String, token: String?, userId: String?): ServerClient {
        fun client(patience: Duration) = factory.create(
            baseUrl = address,
            accessToken = token,
            clientInfo = ClientInfo("Media Player", appVersion),
            deviceInfo = DeviceInfo(deviceId, deviceName),
            httpClientOptions = HttpClientOptions(requestTimeout = patience, connectTimeout = 5.seconds, socketTimeout = patience),
            socketConnectionFactory = factory,
        )
        return JellyfinClient(client(60.seconds), lazy { client(15.minutes) }, address, deviceId, token.orEmpty(), userId) { formats }
    }

    override fun search(deviceId: String): Flow<List<FoundServer>> = LanSearch { connect(it, deviceId, null, null).info() }.run()
}

private class JellyfinClient(
    private val client: ApiClient,
    /** For what takes the server minutes. */
    patient: Lazy<ApiClient>,
    private val address: String,
    private val deviceId: String,
    private val token: String,
    userId: String?,
    private val formats: () -> List<VideoFormat>?,
) : ServerClient {
    private val user = userId?.toUUID()
    private val patient by patient

    override suspend fun info(): ServerInfo = asking {
        val info = client.systemApi.getPublicSystemInfo().content
        val version = info.version ?: throw ServerException(NOT_JELLYFIN, ServerException.Reason.Failed)
        // Emby answers the same call on the same port, without a product name.
        if (info.productName?.contains("Jellyfin", ignoreCase = true) != true) throw ServerException(NOT_JELLYFIN, ServerException.Reason.Failed)
        ServerInfo(info.serverName?.ifBlank { null } ?: "Jellyfin", version, info.id)
    }

    override suspend fun signIn(name: String, password: String): SignedIn = asking("Jellyfin didn't accept that name and password.") {
        signedIn(client.authenticationApi.authenticateUserByName(name, password).content)
    }

    override suspend fun quickConnect(): QuickConnect = asking("Quick Connect is off on this server. Sign in with a password.") {
        client.authenticationApi.initiateQuickConnect().content.let { QuickConnect(it.code, it.secret) }
    }

    override suspend fun quickConnected(secret: String): SignedIn? = asking {
        val approved = client.authenticationApi.getQuickConnectState(secret).content.authenticated
        if (approved) signedIn(client.authenticationApi.authenticateWithQuickConnect(secret).content) else null
    }

    private fun signedIn(result: AuthenticationResult): SignedIn {
        val token = result.accessToken
        val user = result.user
        if (token == null || user == null) throw ServerException("Jellyfin didn't sign you in.", ServerException.Reason.Failed)
        return SignedIn(token, user.id.toString(), user.name.orEmpty())
    }

    override suspend fun signOut() {
        asking { client.sessionApi.reportSessionEnded() }
    }

    override suspend fun videos(): List<ServerVideo> = asking {
        val found = mutableListOf<ServerVideo>()
        var start = 0
        while (true) {
            val page = client.libraryApi.getItems(
                userId = user,
                recursive = true,
                includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES, BaseItemKind.EPISODE),
                // Jellyfin also lists episodes it knows of and has no file for.
                excludeLocationTypes = listOf(LocationType.VIRTUAL),
                fields = listOf(ItemFields.PROVIDER_IDS, ItemFields.DATE_CREATED),
                sortBy = listOf(ItemSortBy.DATE_CREATED),
                enableImageTypes = listOf(ImageType.PRIMARY),
                enableUserData = false,
                startIndex = start,
                limit = PAGE,
            ).content
            page.items.mapNotNullTo(found, ::videoOf)
            start += page.items.size
            if (page.items.isEmpty() || start >= page.totalRecordCount) break
        }
        found
    }

    private fun videoOf(item: BaseItemDto): ServerVideo? {
        val kind = when (item.type) {
            BaseItemKind.MOVIE -> ServerVideoKind.Movie
            BaseItemKind.SERIES -> ServerVideoKind.Show
            BaseItemKind.EPISODE -> ServerVideoKind.Episode
            else -> return null
        }
        val poster = item.imageTags?.get(ImageType.PRIMARY)?.takeIf { kind != ServerVideoKind.Episode }
        return ServerVideo(
            serverId = item.id.toString(),
            kind = kind,
            title = item.name.orEmpty(),
            tmdbId = item.providerIds?.entries?.firstOrNull { it.key.equals("Tmdb", ignoreCase = true) }?.value?.toLongOrNull(),
            year = item.productionYear,
            // Jellyfin serves pictures without a sign-in, so this holds no token.
            posterUrl = poster?.let { "$address/Items/${item.id}/Images/Primary?maxWidth=400&tag=$it" },
            addedAtMs = item.dateCreated?.takeIf { it > EPOCH }?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli() ?: 0,
            showServerId = item.seriesId?.toString(),
            season = item.parentIndexNumber,
            episode = item.indexNumber,
            lastEpisode = item.indexNumberEnd,
        )
    }

    override suspend fun plan(serverId: String, quality: ServerQuality, audio: String?): PlayPlan? = asking {
        val answer = client.mediaInfoApi.getPostedPlaybackInfo(
            serverId.toUUID(),
            PlaybackInfoDto(
                userId = user,
                maxStreamingBitrate = bitrateOf(quality),
                deviceProfile = profileFor(formats(), quality),
                // Jellyfin heeds the track numbers only with the file named, by its item's id. Without a
                // subtitle ruled out, it would draw its default one into a converted picture for good.
                mediaSourceId = serverId.replace("-", ""),
                audioStreamIndex = audio?.substringAfter(':')?.toIntOrNull(),
                subtitleStreamIndex = -1,
                enableDirectPlay = true,
                enableTranscoding = true,
            ),
        ).content
        val source = answer.mediaSources.firstOrNull() ?: return@asking null
        val converted = source.transcodingUrl
        when {
            source.supportsDirectPlay -> PlayPlan(originalUrl(serverId, source), session = null, subtitlesOf(source))
            converted != null -> PlayPlan(address + converted, answer.playSessionId, subtitlesOf(source), audioOf(source, audio))
            else -> null
        }
    }

    private fun audioOf(source: MediaSourceInfo, asked: String?): List<MediaTrackOption> {
        val found = source.mediaStreams.orEmpty().filter { it.type == MediaStreamType.AUDIO }
        val sent = found.firstOrNull { audioId(it.index) == asked } ?: found.firstOrNull { it.index == source.defaultAudioStreamIndex } ?: found.firstOrNull()
        return found.mapIndexed { n, s ->
            val language = s.language?.takeIf { it.isNotBlank() && it != "und" }
            val name = language?.let { Locale.forLanguageTag(languageBase(it) ?: it).displayLanguage.ifBlank { it } }
            val label = listOfNotNull(name, s.title?.takeIf { it.isNotBlank() && it != name }).joinToString(" · ").ifEmpty { "Track ${n + 1}" }
            MediaTrackOption(audioId(s.index), label, language, selected = s === sent)
        }
    }

    private fun audioId(index: Int) = "server:$index"

    override suspend fun prepare(subtitle: StreamSubtitle) {
        asking {
            val (path, query) = subtitle.url.removePrefix(address).split('?', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            val parameters = query.split('&').filter { '=' in it }.associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            patient.request(HttpMethod.GET, path, queryParameters = parameters)
        }
    }

    // Text subtitles the server hands over as files: all of a converted video's, else only those not in the file.
    private fun subtitlesOf(source: MediaSourceInfo): List<StreamSubtitle> = source.mediaStreams.orEmpty()
        .filter { it.type == MediaStreamType.SUBTITLE && it.deliveryMethod == SubtitleDeliveryMethod.EXTERNAL && it.isExternalUrl != true }
        .mapNotNull { s ->
            val path = s.deliveryUrl ?: return@mapNotNull null
            val language = s.language?.takeIf { it.isNotBlank() && it != "und" }
            StreamSubtitle(
                address + path, "server:${s.index}", language, s.title?.ifBlank { null } ?: s.displayTitle ?: "Subtitles",
                forced = s.isForced, vtt = true,
            )
        }

    override suspend fun original(serverId: String): ServerFile? = asking {
        val source = client.mediaInfoApi.getPlaybackInfo(serverId.toUUID(), user).content.mediaSources.firstOrNull() ?: return@asking null
        val name = source.path?.substringAfterLast('/')?.substringAfterLast('\\') ?: source.container?.let { "video.${it.substringBefore(',')}" }
        ServerFile(originalUrl(serverId, source), name, source.size)
    }

    private fun originalUrl(serverId: String, source: MediaSourceInfo) = client.createUrl(
        "/Videos/{itemId}/stream",
        mapOf("itemId" to serverId),
        mapOf("static" to true, "mediaSourceId" to source.id, "deviceId" to deviceId, ApiClient.QUERY_ACCESS_TOKEN to token),
    )

    // Not in the SDK. Reporting playback stopped would end it too, but also mark the video watched.
    override suspend fun stopConversion(session: String) {
        asking {
            client.request(HttpMethod.DELETE, "/Videos/ActiveEncodings", queryParameters = mapOf("deviceId" to deviceId, "playSessionId" to session))
        }
    }

    // The SDK reads answers on the caller's thread, and Android refuses that on its main one.
    private suspend fun <T> asking(refused: String? = null, call: suspend () -> T): T = try {
        withContext(Dispatchers.IO) { call() }
    } catch (e: InvalidStatusException) {
        when (e.status) {
            401 -> throw ServerException(refused ?: "The server refused this sign-in.", ServerException.Reason.SignIn, e)
            403 -> throw ServerException(refused ?: "The server doesn't allow that for this user.", ServerException.Reason.Failed, e)
            502, 503, 504 -> throw ServerException("The server is starting or busy. Try again in a minute.", ServerException.Reason.Unreachable, e)
            404 -> throw ServerException(NOT_JELLYFIN, ServerException.Reason.Failed, e)
            else -> throw ServerException("The server answered with an error (${e.status}).", ServerException.Reason.Failed, e)
        }
    } catch (e: InvalidContentException) {
        throw ServerException(NOT_JELLYFIN, ServerException.Reason.Failed, e)
    } catch (e: SecureConnectionException) {
        throw ServerException("The server's security certificate isn't trusted on this device.", ServerException.Reason.Unreachable, e)
    } catch (e: ApiClientException) {
        throw ServerException("The server didn't answer. Check the address, and that you're on the same network.", ServerException.Reason.Unreachable, e)
    }

    private companion object {
        const val PAGE = 500
        const val NOT_JELLYFIN = "That address answered, but not as a Jellyfin server does."
        val EPOCH: LocalDateTime = LocalDateTime.of(1970, 1, 2, 0, 0)
    }
}
