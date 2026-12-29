package ca.taibo.mediaplayer.jellyfin

import ca.taibo.mediaplayer.playback.MediaTrackOption
import ca.taibo.mediaplayer.playback.StreamSubtitle
import ca.taibo.mediaplayer.streaming.ServerFile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Why the server didn't do as asked. [message] is a sentence to show. */
class ServerException(message: String, val reason: Reason, cause: Throwable? = null) : Exception(message, cause) {
    enum class Reason {
        /** No answer: it is off, or this device is on another network. */
        Unreachable,

        /** It no longer knows this sign-in, or refused the name and password. */
        SignIn,

        /** It answered, but with an error. */
        Failed,
    }
}

data class ServerInfo(val name: String, val version: String, val id: String? = null)

/** A Jellyfin server that answered on this device's network. */
data class FoundServer(val name: String, val address: String)

data class SignedIn(val token: String, val userId: String, val userName: String) {
    override fun toString() = "SignedIn($userName)"
}

/** The [code] the user types into Jellyfin, and the secret that asks whether they did. */
data class QuickConnect(val code: String, val secret: String) {
    override fun toString() = "QuickConnect"
}

enum class ServerVideoKind { Movie, Show, Episode }

/** A movie, show or episode as the server lists it. */
data class ServerVideo(
    val serverId: String,
    val kind: ServerVideoKind,
    val title: String,
    val tmdbId: Long? = null,
    val year: Int? = null,
    val posterUrl: String? = null,
    val addedAtMs: Long = 0,
    /** For an episode: its show on the server, its season and number, and the last number of a file that holds several. */
    val showServerId: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val lastEpisode: Int? = null,
)

/**
 * How the server plays one video on this device. [url] holds the user's token: never log it.
 * [session] names the conversion to end once the video closes; null when the file comes unchanged.
 * [audio] is what a conversion can send, the one it does selected; empty when the file comes unchanged.
 */
data class PlayPlan(
    val url: String,
    val session: String?,
    val subtitles: List<StreamSubtitle> = emptyList(),
    val audio: List<MediaTrackOption> = emptyList(),
) {
    override fun toString() = "PlayPlan(${if (session == null) "original" else "converted"}, ${subtitles.size} subtitles)"
}

/** Opens connections to servers. */
fun interface ServerApi {
    /** A client for the server at [address], signed in when there is a [token]. Asks nothing yet. */
    fun connect(address: String, deviceId: String, token: String?, userId: String?): ServerClient

    /** Looks for servers on this device's network: the list so far each time one answers. Ends within seconds. */
    fun search(deviceId: String): Flow<List<FoundServer>> = emptyFlow()
}

/** What the app asks of one server. Every call may throw [ServerException]. */
interface ServerClient {
    /** Works without signing in. */
    suspend fun info(): ServerInfo

    suspend fun signIn(name: String, password: String): SignedIn

    suspend fun quickConnect(): QuickConnect

    /** Null while the user hasn't typed the code. */
    suspend fun quickConnected(secret: String): SignedIn?

    /** Ends this sign-in on the server. */
    suspend fun signOut()

    /** Every movie, show and episode the user may watch. */
    suspend fun videos(): List<ServerVideo>

    /** Null when the server has no way to play it here. [audio] is the id of the track to convert, else the server picks. */
    suspend fun plan(serverId: String, quality: ServerQuality, audio: String? = null): PlayPlan?

    /**
     * Asks for [subtitle] once, so players get it at once later. The server may read the whole video to
     * take it out, which can take minutes.
     */
    suspend fun prepare(subtitle: StreamSubtitle)

    suspend fun original(serverId: String): ServerFile?

    suspend fun stopConversion(session: String)
}
