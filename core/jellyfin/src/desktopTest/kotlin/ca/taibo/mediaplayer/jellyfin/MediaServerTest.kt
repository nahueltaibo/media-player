package ca.taibo.mediaplayer.jellyfin

import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.jellyfin.ServerException.Reason
import ca.taibo.mediaplayer.playback.MediaTrackOption
import ca.taibo.mediaplayer.playback.StreamSubtitle
import ca.taibo.mediaplayer.streaming.SecretStore
import ca.taibo.mediaplayer.streaming.ServerFile
import ca.taibo.mediaplayer.streaming.TmdbIds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class Secrets(override val available: Boolean = true) : SecretStore {
    val saved = mutableMapOf<String, String>()

    override fun read(name: String) = saved[name]

    override fun write(name: String, value: String?) {
        if (value == null) saved.remove(name) else saved[name] = value
    }
}

private class FakeServer : ServerApi, ServerClient {
    var version = "12.2.0"
    var failure: ServerException? = null
    var hangs = false
    var videos = listOf<ServerVideo>()
    var plan: PlayPlan? = PlayPlan("http://homelab:8096/file", null)
    var approvedAfter = 0
    val connected = mutableListOf<Pair<String, String?>>()
    val devices = mutableSetOf<String>()
    val planned = mutableListOf<Pair<String, ServerQuality>>()
    val ended = mutableListOf<String>()
    var signedOut = 0
    var ready = CompletableDeferred(Unit)
    var listing = CompletableDeferred(Unit)
    val audioAsked = mutableListOf<String?>()

    override fun connect(address: String, deviceId: String, token: String?, userId: String?): ServerClient {
        connected += address to token
        devices += deviceId
        return this
    }

    private suspend fun <T> answer(value: () -> T): T {
        if (hangs) awaitCancellation()
        failure?.let { throw it }
        return value()
    }

    override suspend fun info() = answer { ServerInfo("Homelab", version) }

    override suspend fun signIn(name: String, password: String): SignedIn = answer {
        if (password != "right") throw ServerException("Wrong password.", Reason.SignIn)
        SignedIn("the-token", "user-1", name)
    }

    override suspend fun quickConnect() = answer { QuickConnect("123456", "secret") }

    override suspend fun quickConnected(secret: String) = answer {
        if (approvedAfter-- > 0) null else SignedIn("quick-token", "user-1", "nahuel")
    }

    override suspend fun signOut() = answer { signedOut++; Unit }

    override suspend fun videos(): List<ServerVideo> {
        listing.await()
        return answer { videos }
    }

    override suspend fun plan(serverId: String, quality: ServerQuality, audio: String?) = answer {
        planned += serverId to quality
        audioAsked += audio
        if (audio == null) plan else plan?.copy(url = "${plan?.url}?$audio", session = "session-$audio")
    }

    override suspend fun prepare(subtitle: StreamSubtitle) {
        ready.await()
        answer {}
    }

    override suspend fun original(serverId: String): ServerFile? = answer { ServerFile("http://homelab:8096/original/$serverId", "a.mkv", 5) }

    override suspend fun stopConversion(session: String) {
        ended += session
    }
}

class MediaServerTest {
    private val library = openMediaLibrary(null)
    private val secrets = Secrets()
    private val server = FakeServer()
    private val unmetered = MutableStateFlow(true)
    private val movie = TmdbIds.movie(10)

    private fun TestScope.media(secrets: SecretStore = this@MediaServerTest.secrets) =
        MediaServer(library, secrets, server, unmetered, backgroundScope)

    private suspend fun TestScope.signedIn(): MediaServer {
        server.videos = listOf(ServerVideo("m1", ServerVideoKind.Movie, "Movie", tmdbId = 10, addedAtMs = 5))
        return media().also { assertNull(it.signIn("homelab", "nahuel", "right")) }
    }

    private val gone = ServerException("Off.", Reason.Unreachable)

    @Test
    fun signingInKeepsTheTokenInTheKeyStoreAndNeverThePassword() = runTest {
        val media = signedIn()
        assertEquals(mapOf("jellyfin_token" to "the-token"), secrets.saved)
        assertEquals(ServerAccount("http://homelab:8096", "Homelab", "nahuel"), media.account.value)
        assertTrue(media.holds(movie))
        assertEquals(listOf(ServerTitle(10, false, "Movie", null, null)), media.recent.value)
        // The app starts again: still signed in, as the same device, and knows the movie before the server answers.
        val again = media()
        assertEquals("nahuel", again.account.value?.user)
        assertTrue(again.holds(movie))
        assertNull(again.refresh())
        assertEquals("http://homelab:8096" to "the-token", server.connected.last())
        assertEquals(1, server.devices.size)
    }

    @Test
    fun aWrongPasswordSaysSoAndSavesNothing() = runTest {
        val media = media()
        assertEquals("Wrong password.", media.signIn("homelab", "nahuel", "wrong"))
        assertNull(media.account.value)
        assertTrue(secrets.saved.isEmpty())
    }

    @Test
    fun anOlderJellyfinIsRefused() = runTest {
        server.version = "10.10.7"
        assertTrue(media().signIn("homelab", "nahuel", "right")!!.contains("10.10.7"))
    }

    @Test
    fun withoutAKeyStoreNothingIsSignedIn() = runTest {
        val media = media(Secrets(available = false))
        assertFalse(media.canSave)
        assertNotNull(media.signIn("homelab", "nahuel", "right"))
        assertNull(media.account.value)
    }

    @Test
    fun quickConnectShowsTheCodeAndWaitsForTheUser() = runTest {
        server.approvedAfter = 2
        val media = media()
        val codes = mutableListOf<String>()
        assertNull(media.quickConnect("homelab") { codes += it })
        assertEquals(listOf("123456"), codes)
        assertEquals("quick-token", secrets.saved["jellyfin_token"])
        assertEquals("nahuel", media.account.value?.user)
    }

    @Test
    fun aRefusedTokenAsksToSignInAgain() = runTest {
        val media = signedIn()
        server.failure = ServerException("No.", Reason.SignIn)
        assertNotNull(media.refresh())
        assertTrue(media.account.value!!.signInAgain)
        assertFalse(media.holds(movie))
        server.failure = null
        assertNull(media.signIn("homelab", "nahuel", "right"))
        assertFalse(media.account.value!!.signInAgain)
        assertTrue(media.holds(movie))
    }

    @Test
    fun aServerThatIsOffKeepsItsListAndGivesWay() = runTest {
        val media = signedIn()
        server.failure = gone
        assertFalse(media.answers(movie))
        assertFalse(media.holds(movie))
        assertFalse(media.account.value!!.answers)
        server.failure = null
        assertTrue(media.answers(movie))
        assertTrue(media.holds(movie))
    }

    @Test
    fun aSilentServerHoldsUpPlayForThreeSeconds() = runTest {
        val media = signedIn()
        server.hangs = true
        val before = currentTime
        assertFalse(media.answers(movie))
        assertEquals(3_000, currentTime - before)
    }

    @Test
    fun theOpenedVideoStaysTheServersWhenItGoesAway() = runTest {
        val media = signedIn()
        assertEquals("http://homelab:8096/file", media.open(movie))
        assertTrue(media.serves("http://homelab:8096/file"))
        assertTrue(media.owns("http://homelab:8096/original/m1"))
        assertFalse(media.owns("http://homelab:80960/original/m1"))
        assertFalse(media.owns("http://homelab:8096.example.com/a"))
        media.onPlaying(movie)
        server.failure = gone
        media.answers(movie)
        assertTrue(media.holds(movie))
        media.onPlaying(null)
        assertFalse(media.holds(movie))
    }

    @Test
    fun aConversionEndsOnceItsVideoCloses() = runTest {
        val media = signedIn()
        server.plan = PlayPlan("http://homelab:8096/hls", "session-1")
        media.open(movie)
        // The player still shows nothing, as it is about to open.
        media.onPlaying(null)
        runCurrent()
        assertEquals(emptyList(), server.ended)
        media.onPlaying(movie)
        media.onPlaying(null)
        runCurrent()
        assertEquals(listOf("session-1"), server.ended)
    }

    @Test
    fun theFirstListingOutlivesTheSignInScreen() = runBlocking {
        server.videos = listOf(ServerVideo("m1", ServerVideoKind.Movie, "Movie", tmdbId = 10))
        server.listing = CompletableDeferred()
        val app = CoroutineScope(Dispatchers.Default)
        val screen = CoroutineScope(Dispatchers.Default)
        try {
            val media = MediaServer(library, secrets, server, null, app)
            screen.launch { media.signIn("homelab", "nahuel", "right") }
            withTimeout(5_000) { media.account.first { it != null } }
            // The screen shows the account now, and the sign-in form and its calls are gone.
            screen.cancel()
            server.listing.complete(Unit)
            withTimeout(5_000) { media.recent.first { it.isNotEmpty() } }
            assertTrue(media.holds(movie))
        } finally {
            app.cancel()
        }
    }

    @Test
    fun aRetryWhileTheServerIsAwayWaitsForItAndTheConversionGoesOn() = runTest {
        val media = signedIn()
        server.plan = PlayPlan("http://homelab:8096/hls", "session-1")
        media.open(movie)
        media.onPlaying(movie)
        server.failure = gone
        assertNull(media.open(movie))
        assertTrue(media.keeps(movie))
        runCurrent()
        assertEquals(emptyList(), server.ended)
        server.failure = null
        assertEquals("http://homelab:8096/hls", media.open(movie))
    }

    @Test
    fun anotherAudioTrackIsAnotherConversion() = runTest {
        val media = signedIn()
        val audio = listOf(MediaTrackOption("server:1", "Arabic", "ara", true), MediaTrackOption("server:2", "English", "eng", false))
        server.plan = PlayPlan("http://homelab:8096/hls", "session-1", audio = audio)
        val url = media.open(movie)!!
        media.onPlaying(movie)
        assertEquals(audio, media.audio(url))
        assertEquals("http://homelab:8096/hls?server:2", media.withAudio(url, "server:2"))
        runCurrent()
        assertEquals(listOf(null, "server:2"), server.audioAsked.toList())
        assertEquals(listOf("session-1"), server.ended)
        assertFalse(media.serves(url))
        assertTrue(media.serves("http://homelab:8096/hls?server:2"))
        assertNull(media.withAudio(url, "server:1"))
    }

    @Test
    fun subtitlesComeOnceTheServerHasThemReady() = runTest {
        val media = signedIn()
        val subtitle = StreamSubtitle("http://homelab:8096/2.vtt", "server:2", "eng", "English", forced = false, vtt = true)
        server.plan = PlayPlan("http://homelab:8096/hls", "session-1", listOf(subtitle))
        server.ready = CompletableDeferred()
        val seen = mutableListOf<List<StreamSubtitle>>()
        backgroundScope.launch { media.subtitles(movie).collect { seen += it } }
        media.open(movie)
        runCurrent()
        assertEquals(emptyList(), seen.toList())
        server.ready.complete(Unit)
        runCurrent()
        assertEquals(listOf(listOf(subtitle)), seen.toList())
    }

    @Test
    fun aVideoTheServerCantPlayIsLeftToATorrentUntilTheNextRefresh() = runTest {
        val media = signedIn()
        server.plan = null
        assertNull(media.open(movie))
        assertFalse(media.holds(movie))
        media.refresh()
        assertTrue(media.holds(movie))
    }

    @Test
    fun theNetworkPicksTheQuality() = runTest {
        val media = signedIn()
        media.open(movie)
        unmetered.value = false
        media.open(movie)
        media.setQuality(ServerNetwork.Mobile, ServerQuality.P480)
        media.open(movie)
        assertEquals(listOf(ServerQuality.Original, ServerQuality.P720, ServerQuality.P480), server.planned.map { it.second })
        assertEquals(ServerQuality.P480, media().quality(ServerNetwork.Mobile))
    }

    @Test
    fun signingOutForgetsEverything() = runTest {
        val media = signedIn()
        media.signOut()
        runCurrent()
        assertEquals(1, server.signedOut)
        assertTrue(secrets.saved.isEmpty())
        assertNull(media.account.value)
        assertFalse(media.holds(movie))
        assertTrue(media.recent.value.isEmpty())
        assertNull(media().account.value)
    }

    @Test
    fun episodesAreMatchedByTheirShow() {
        fun episode(id: String, show: String, season: Int?, number: Int?, last: Int? = null, added: Long = 0) =
            ServerVideo(id, ServerVideoKind.Episode, "Episode", showServerId = show, season = season, episode = number, lastEpisode = last, addedAtMs = added)
        val items = MediaServer.itemsOf(
            listOf(
                ServerVideo("s1", ServerVideoKind.Show, "Show", tmdbId = 20),
                ServerVideo("s2", ServerVideoKind.Show, "Unknown show"),
                ServerVideo("s3", ServerVideoKind.Show, "Empty show", tmdbId = 30),
                episode("e1", "s1", 1, 1, added = 3),
                episode("e2", "s1", 1, 2, last = 3, added = 9),
                episode("e3", "s1", null, 4),
                episode("e4", "s2", 1, 1),
                ServerVideo("m0", ServerVideoKind.Movie, "No id"),
            ),
        ).associateBy { it.id }
        assertEquals(
            setOf(TmdbIds.show(20), TmdbIds.episode(20, 1, 1), TmdbIds.episode(20, 1, 2), TmdbIds.episode(20, 1, 3)), items.keys,
        )
        assertEquals("e2", items.getValue(TmdbIds.episode(20, 1, 3)).serverId)
        assertEquals(9, items.getValue(TmdbIds.show(20)).addedAtMs)
    }
}
