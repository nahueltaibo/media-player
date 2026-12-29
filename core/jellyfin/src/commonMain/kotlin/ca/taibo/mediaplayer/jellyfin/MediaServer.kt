package ca.taibo.mediaplayer.jellyfin

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.ServerItem
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.playback.MediaTrackOption
import ca.taibo.mediaplayer.playback.ServerStream
import ca.taibo.mediaplayer.playback.StreamSubtitle
import ca.taibo.mediaplayer.streaming.SecretStore
import ca.taibo.mediaplayer.streaming.ServerFile
import ca.taibo.mediaplayer.streaming.ServerSource
import ca.taibo.mediaplayer.streaming.TmdbIds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.random.Random

/** The server the user is signed in to, for Settings. */
data class ServerAccount(
    val address: String,
    val name: String,
    val user: String,
    /** False when it didn't answer last time. */
    val answers: Boolean = true,
    /** True once the server stopped taking the saved sign-in. */
    val signInAgain: Boolean = false,
)

/** A movie or show on the server, for the Watch row. */
data class ServerTitle(val tmdbId: Long, val isShow: Boolean, val title: String, val year: Int?, val posterUrl: String?)

/**
 * The user's Jellyfin server: the sign-in, what it holds and how its videos play. The token lives in
 * [secrets]; the password is never kept. What the server holds is matched by TMDB id and saved, so
 * pages know it at once. Nothing here changes or deletes anything on the server.
 */
class MediaServer(
    private val library: MediaLibrary,
    private val secrets: SecretStore,
    private val api: ServerApi,
    /** False on mobile data; null where the device can't tell. */
    private val unmetered: StateFlow<Boolean>?,
    /** Runs what nobody waits for, such as ending a conversion. */
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = {},
) : ServerSource, ServerStream {
    private class Opened(
        val id: MediaId,
        val serverId: String,
        val quality: ServerQuality,
        val client: ServerClient,
        val plan: PlayPlan,
        @Volatile var played: Boolean,
    )

    private val lock = Mutex()
    private val _account = MutableStateFlow(savedAccount())
    private val _recent = MutableStateFlow<List<ServerTitle>>(emptyList())
    private val opened = MutableStateFlow<Opened?>(null)

    /** Null while no server is set up. */
    val account: StateFlow<ServerAccount?> = _account.asStateFlow()

    /** The movies and shows added last, newest first. */
    val recent: StateFlow<List<ServerTitle>> = _recent.asStateFlow()

    /** False where the system has no key store the app trusts: a sign-in then can't be saved. */
    val canSave get() = secrets.available

    /** False where the device can't tell mobile data from Wi-Fi: only [ServerNetwork.Wifi] then counts. */
    val detectsMobileData get() = unmetered != null

    @Volatile
    private var signedIn: ServerClient? = null

    @Volatile
    private var index: Map<MediaId, String>? = null

    // What the player shows, so an opened video that closes ends its conversion.
    @Volatile
    private var playing: MediaId? = null

    // What the server said it can't play, until the next refresh: a torrent plays instead.
    @Volatile
    private var unplayable: Set<MediaId> = emptySet()

    /**
     * Refreshes now and every [REFRESH_MS], or as soon as a server that was away answers, and ends a
     * conversion once [video] is no longer the one playing.
     */
    fun follow(video: Flow<MediaId?>) {
        scope.launch { video.distinctUntilChanged().collect(::onPlaying) }
        scope.launch(Dispatchers.IO) {
            publishRecent(library.serverItems())
            while (isActive) {
                if (_account.value != null) refresh()
                var waited = 0L
                while (waited < REFRESH_MS) {
                    delay(LOOK_AGAIN_MS)
                    waited += LOOK_AGAIN_MS
                    val account = _account.value
                    if (account != null && !account.answers && !account.signInAgain && reach()) break
                }
            }
        }
    }

    // Signing in

    /** Jellyfin servers on this network, as they answer. Finds none away from home or over Tailscale. */
    fun search(): Flow<List<FoundServer>> = flow { emitAll(api.search(deviceId())) }.flowOn(Dispatchers.IO)

    /** Signs in and reads what the server holds. Null once done, else a sentence to show. */
    suspend fun signIn(typed: String, name: String, password: String): String? = telling {
        val (address, info) = find(typed)
        save(address, info, api.connect(address, deviceId(), null, null).signIn(name.trim(), password))
    }

    /** As [signIn], with a code the user approves in Jellyfin; [onCode] shows it. Waits for them. */
    suspend fun quickConnect(typed: String, onCode: (String) -> Unit): String? = telling {
        val (address, info) = find(typed)
        val client = api.connect(address, deviceId(), null, null)
        val request = client.quickConnect()
        onCode(request.code)
        repeat(QUICK_CONNECT_TRIES) {
            delay(QUICK_CONNECT_EVERY_MS)
            client.quickConnected(request.secret)?.let { return@telling save(address, info, it) }
        }
        throw ServerException("Nobody approved the code in time. Try again.", ServerException.Reason.Failed)
    }

    /** Forgets the server and ends the sign-in there, if it answers. */
    suspend fun signOut() {
        val client = client()
        lock.withLock {
            signedIn = null
            index = emptyMap()
            listOf(ADDRESS, NAME, USER, USER_ID).forEach { library.saveSetting(it, null) }
            runCatching { secrets.write(TOKEN, null) }
            library.saveServerItems(emptyList())
        }
        close()
        _account.value = null
        _recent.value = emptyList()
        scope.launch { withTimeoutOrNull(ANSWER_MS) { runCatching { client?.signOut() } } }
    }

    /** Asks the server for everything again. Null when it worked, else a sentence to show. */
    suspend fun refresh(): String? = telling {
        lock.withLock {
            val client = client() ?: throw signInAgain()
            val items = itemsOf(watching { client.videos() })
            library.saveServerItems(items)
            index = items.associate { it.id to it.serverId }
            unplayable = emptySet()
            publishRecent(items)
            log("The server holds ${items.size} titles with a TMDB id")
        }
    }

    private suspend fun find(typed: String): Pair<String, ServerInfo> {
        if (!secrets.available) throw ServerException("This system has no secure key store for the app, so a sign-in can't be saved.", ServerException.Reason.Failed)
        var failure: ServerException? = null
        for (address in ServerAddress.candidates(typed)) {
            val info = try {
                api.connect(address, deviceId(), null, null).info()
            } catch (e: ServerException) {
                // An answer that isn't Jellyfin's says more than no answer.
                if (failure == null || e.reason != ServerException.Reason.Unreachable) failure = e
                continue
            }
            val major = info.version.substringBefore('.').toIntOrNull()
            if (major != null && major < MIN_MAJOR) {
                throw ServerException("This server runs Jellyfin ${info.version}. The app needs version $MIN_MAJOR or later.", ServerException.Reason.Failed)
            }
            return address to info
        }
        throw failure!!
    }

    private suspend fun save(address: String, info: ServerInfo, user: SignedIn) {
        lock.withLock {
            secrets.write(TOKEN, user.token)
            library.saveSetting(ADDRESS, address)
            library.saveSetting(NAME, info.name)
            library.saveSetting(USER, user.userName)
            library.saveSetting(USER_ID, user.userId)
            // Another server or user holds other videos.
            library.saveServerItems(emptyList())
            index = emptyMap()
            _recent.value = emptyList()
            signedIn = api.connect(address, deviceId(), user.token, user.userId)
        }
        close()
        _account.value = ServerAccount(address, info.name, user.userName)
        // On its own scope: the sign-in screen goes away once there is an account, and its call with it.
        // The sign-in stands even if the first listing fails; it is tried again later.
        scope.launch(Dispatchers.IO) { refresh()?.let { log("First refresh failed: $it") } }.join()
    }

    private suspend fun telling(block: suspend () -> Unit): String? = try {
        block()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: ServerException) {
        e.message
    } catch (e: IllegalArgumentException) {
        e.message
    } catch (e: Exception) {
        log("Server call failed: ${e::class.simpleName}")
        "That didn't work. Try again."
    }

    // Playing

    override fun holds(id: MediaId): Boolean {
        // What plays from the server stays there if the server stops answering: a torrent never takes over alone.
        if (keeps(id)) return true
        val account = _account.value ?: return false
        return account.answers && !account.signInAgain && id in index() && id !in unplayable
    }

    override fun keeps(id: MediaId): Boolean = opened.value?.id == id

    override suspend fun answers(id: MediaId): Boolean {
        val account = _account.value ?: return false
        if (account.signInAgain || id !in index() || id in unplayable) return false
        return reach()
    }

    override fun open(id: MediaId): String? {
        val serverId = index()[id] ?: return null
        return runBlocking {
            if (!answers(id)) {
                // The one playing stays open, so a retry asks the server again.
                if (!keeps(id)) close()
                return@runBlocking null
            }
            close()
            val client = client() ?: return@runBlocking null
            val quality = quality(if (unmetered?.value == false) ServerNetwork.Mobile else ServerNetwork.Wifi)
            val plan = asking { client.plan(serverId, quality) }
            if (plan == null) {
                log("The server can't play $id now")
                // One that stopped answering may play it later.
                if (_account.value?.answers == true) unplayable = unplayable + id
                return@runBlocking null
            }
            log("Playing $id from the server: $plan, up to ${quality.label}")
            opened.value = Opened(id, serverId, quality, client, plan, played = id == playing)
            plan.url
        }
    }

    override fun original(id: MediaId): ServerFile? {
        val serverId = index()[id] ?: return null
        return runBlocking { client()?.let { c -> asking { c.original(serverId) } } }
    }

    override fun serves(url: String): Boolean = at(url) != null

    override fun audio(url: String): List<MediaTrackOption> = at(url)?.plan?.audio.orEmpty()

    override fun withAudio(url: String, id: String): String? {
        val o = at(url) ?: return null
        return runBlocking {
            val plan = asking { o.client.plan(o.serverId, o.quality, id) } ?: return@runBlocking null
            opened.value = Opened(o.id, o.serverId, o.quality, o.client, plan, o.played)
            end(o)
            plan.url
        }
    }

    private fun at(url: String): Opened? = opened.value?.takeIf { it.plan.url == url }

    /** Whether [url] is an address on the server the user is signed in to. */
    fun owns(url: String): Boolean = _account.value?.let { url.startsWith(it.address + "/") } == true

    /**
     * The subtitle files the server has for [id], once it is opened from there and they are ready:
     * a player would stop and wait for one that isn't. All at once, as some players reload for each.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun subtitles(id: MediaId): Flow<List<StreamSubtitle>> =
        opened.filterNotNull().filter { it.id == id }.distinctUntilChangedBy { it.plan.subtitles }
            .mapLatest { o -> o.plan.subtitles.filter { prepared(o.client, it) } }

    private suspend fun prepared(client: ServerClient, subtitle: StreamSubtitle): Boolean {
        repeat(PREPARE_TRIES) { n ->
            if (n > 0) delay(PREPARE_AGAIN_MS)
            try {
                client.prepare(subtitle)
                return true
            } catch (e: ServerException) {
                log("${subtitle.id} isn't ready: ${e.message}")
            }
        }
        return false
    }

    fun quality(network: ServerNetwork): ServerQuality =
        ServerQuality.entries.firstOrNull { it.name == library.setting(network.key) } ?: network.default

    fun setQuality(network: ServerNetwork, quality: ServerQuality) = library.saveSetting(network.key, quality.name)

    internal fun onPlaying(id: MediaId?) {
        playing = id
        val o = opened.value ?: return
        // A video is opened a moment before its player shows it.
        if (id == o.id) o.played = true else if (o.played) close()
    }

    private fun close() {
        val o = opened.value ?: return
        opened.value = null
        end(o)
    }

    private fun end(o: Opened) {
        val session = o.plan.session ?: return
        scope.launch { withTimeoutOrNull(CALL_MS) { runCatching { o.client.stopConversion(session) } } }
    }

    // The server's connection

    private suspend fun reach(): Boolean {
        val client = client() ?: return false
        val answered = withTimeoutOrNull(ANSWER_MS) {
            try {
                client.info()
                true
            } catch (_: ServerException) {
                false
            }
        } ?: false
        setAnswers(answered)
        return answered
    }

    // Null when the server didn't manage it, in time or at all.
    private suspend fun <T> asking(call: suspend () -> T?): T? = try {
        withTimeoutOrNull(CALL_MS) { watching(call) }
    } catch (e: ServerException) {
        log("The server didn't answer as asked: ${e.message}")
        null
    }

    /** Runs [call], noting what it says of the connection and the sign-in. */
    private suspend fun <T> watching(call: suspend () -> T): T {
        try {
            return call().also {
                setAnswers(true)
                _account.value = _account.value?.copy(signInAgain = false)
            }
        } catch (e: ServerException) {
            when (e.reason) {
                ServerException.Reason.Unreachable -> setAnswers(false)
                ServerException.Reason.SignIn -> {
                    _account.value = _account.value?.copy(signInAgain = true)
                    throw signInAgain()
                }
                ServerException.Reason.Failed -> Unit
            }
            throw e
        }
    }

    private fun signInAgain() = ServerException("The server no longer accepts this sign-in. Sign in again.", ServerException.Reason.SignIn)

    private fun setAnswers(answers: Boolean) {
        _account.value = _account.value?.copy(answers = answers)
    }

    /** The signed-in client; null when nobody is signed in or the token can't be read. */
    private fun client(): ServerClient? {
        signedIn?.let { return it }
        val address = library.setting(ADDRESS) ?: return null
        val token = runCatching { secrets.read(TOKEN) }.getOrNull()
        if (token == null) {
            _account.value = _account.value?.copy(signInAgain = true)
            return null
        }
        return api.connect(address, deviceId(), token, library.setting(USER_ID)).also { signedIn = it }
    }

    private fun savedAccount(): ServerAccount? = library.setting(ADDRESS)?.let {
        ServerAccount(it, library.setting(NAME).orEmpty(), library.setting(USER).orEmpty())
    }

    // Jellyfin keeps one sign-in per device id.
    private fun deviceId(): String = library.setting(DEVICE_ID) ?: Random.nextBytes(16).joinToString("") { b ->
        (b.toInt() and 0xff).toString(16).padStart(2, '0')
    }.also { library.saveSetting(DEVICE_ID, it) }

    private fun index(): Map<MediaId, String> =
        index ?: library.serverItems().associate { it.id to it.serverId }.also { index = it }

    private fun publishRecent(items: List<ServerItem>) {
        _recent.value = items.filter { it.title.isNotEmpty() }.sortedByDescending { it.addedAtMs }.take(RECENT).mapNotNull {
            val (_, kind, tmdb) = it.id.value.split(':')
            ServerTitle(tmdb.toLongOrNull() ?: return@mapNotNull null, kind == "show", it.title, it.year, it.posterUrl)
        }
    }

    internal companion object {
        const val REFRESH_MS = 15 * 60_000L

        /** How often a server that doesn't answer is asked again. */
        const val LOOK_AGAIN_MS = 20_000L
        const val PREPARE_TRIES = 3
        const val PREPARE_AGAIN_MS = 10_000L

        /** How long a server that doesn't answer holds up Play before a torrent takes over. */
        const val ANSWER_MS = 3_000L

        // Once it answered, the server may still wake a disk before it knows how to play a file.
        const val CALL_MS = 15_000L
        const val QUICK_CONNECT_EVERY_MS = 3_000L
        const val QUICK_CONNECT_TRIES = 100
        const val MIN_MAJOR = 12
        const val RECENT = 20
        const val ADDRESS = "server.address"
        const val NAME = "server.name"
        const val USER = "server.user"
        const val USER_ID = "server.user_id"
        const val DEVICE_ID = "server.device_id"
        const val TOKEN = "jellyfin_token"

        /**
         * [videos] by the ids streamed videos use. An episode is known by its show's TMDB id, its season
         * and its number, since servers rarely know the episode's own. A show counts as added when its
         * newest episode was, and one with no episodes is left out.
         */
        fun itemsOf(videos: List<ServerVideo>): List<ServerItem> {
            val shows = videos.filter { it.kind == ServerVideoKind.Show && it.tmdbId != null }.associateBy { it.serverId }
            val added = mutableMapOf<String, Long>()
            val items = linkedMapOf<MediaId, ServerItem>()
            fun add(id: MediaId, v: ServerVideo, title: String, addedAtMs: Long) {
                if (id !in items) items[id] = ServerItem(id, v.serverId, title, v.year, v.posterUrl, addedAtMs)
            }
            for (v in videos) {
                if (v.kind == ServerVideoKind.Movie) v.tmdbId?.let { add(TmdbIds.movie(it), v, v.title.ifEmpty { "Movie" }, v.addedAtMs) }
                if (v.kind != ServerVideoKind.Episode) continue
                val show = shows[v.showServerId] ?: continue
                val season = v.season ?: continue
                val first = v.episode ?: continue
                for (n in first..(v.lastEpisode ?: first).coerceIn(first, first + MAX_EPISODES_IN_FILE)) {
                    add(TmdbIds.episode(show.tmdbId!!, season, n), v, "", v.addedAtMs)
                }
                added[show.serverId] = maxOf(added[show.serverId] ?: 0, v.addedAtMs)
            }
            for (show in shows.values) {
                val last = added[show.serverId] ?: continue
                add(TmdbIds.show(show.tmdbId!!), show, show.title.ifEmpty { "Show" }, last)
            }
            return items.values.toList()
        }

        private const val MAX_EPISODES_IN_FILE = 20
    }
}
