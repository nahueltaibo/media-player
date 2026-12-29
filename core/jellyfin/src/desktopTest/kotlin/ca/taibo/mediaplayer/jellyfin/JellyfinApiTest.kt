package ca.taibo.mediaplayer.jellyfin

import ca.taibo.mediaplayer.jellyfin.ServerException.Reason
import ca.taibo.mediaplayer.playback.StreamSubtitle
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val USER = "11111111-1111-1111-1111-111111111111"
private const val ITEM = "22222222-2222-2222-2222-222222222222"
private const val SHOW = "33333333-3333-3333-3333-333333333333"

/** The client against a local server that answers as Jellyfin 12 does. */
class JellyfinApiTest {
    private class Asked(val method: String, val path: String, val query: String, val authorization: String, val body: String)

    private val asked = CopyOnWriteArrayList<Asked>()
    private val answers = mutableMapOf<String, Pair<Int, String>>()
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes().decodeToString()
            val path = exchange.requestURI.path
            asked += Asked(exchange.requestMethod, path, exchange.requestURI.rawQuery.orEmpty(), exchange.requestHeaders.getFirst("Authorization").orEmpty(), body)
            val (status, json) = answers[path] ?: (404 to "")
            exchange.responseHeaders.add("Content-Type", "application/json")
            val bytes = json.encodeToByteArray()
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
            exchange.close()
        }
        start()
    }
    private val address = "http://127.0.0.1:${http.address.port}"

    private fun client(formats: List<VideoFormat>? = null, token: String? = "the-token") =
        JellyfinApi("Test", "0.2.0") { formats }.connect(address, "device-1", token, USER)

    @AfterTest
    fun stop() = http.stop(0)

    private fun source(directPlay: Boolean, more: String = "") = """{"MediaSources":[{
        "Protocol":"File","Id":"src","Type":"Default","Container":"mkv","Path":"/media/movies/A Movie.mkv","Size":1234,"IsRemote":false,
        "ReadAtNativeFramerate":false,"IgnoreDts":false,"IgnoreIndex":false,"GenPtsInput":false,"SupportsTranscoding":true,
        "SupportsDirectStream":$directPlay,"SupportsDirectPlay":$directPlay,"IsInfiniteStream":false,"RequiresOpening":false,
        "RequiresClosing":false,"RequiresLooping":false,"SupportsProbing":true,"TranscodingSubProtocol":"hls","HasSegments":false$more
        }],"PlaySessionId":"session-1"}"""

    private fun subtitle(index: Int, delivery: String, url: String?) = """{"Codec":"subrip","Language":"eng","DisplayTitle":"English",
        "IsInterlaced":false,"IsDefault":false,"IsForced":false,"IsHearingImpaired":false,"IsOriginal":false,"Type":"Subtitle","Index":$index,
        "IsExternal":false,"IsTextSubtitleStream":true,"SupportsExternalStream":true,"DeliveryMethod":"$delivery","IsExternalUrl":false
        ${url?.let { ""","DeliveryUrl":"$it"""" }.orEmpty()}}"""

    private fun audio(index: Int, language: String, title: String?) = """{"Codec":"aac","Language":"$language",
        "IsInterlaced":false,"IsDefault":false,"IsForced":false,"IsHearingImpaired":false,"IsOriginal":false,"Type":"Audio","Index":$index,
        "IsExternal":false,"IsTextSubtitleStream":false,"SupportsExternalStream":false
        ${title?.let { ""","Title":"$it"""" }.orEmpty()}}"""

    @Test
    fun infoIsReadWithoutASignIn() = runBlocking {
        answers["/System/Info/Public"] = 200 to """{"ServerName":"Homelab","Version":"12.2.0","ProductName":"Jellyfin Server","Id":"abc"}"""
        assertEquals(ServerInfo("Homelab", "12.2.0", "abc"), client(token = null).info())
    }

    @Test
    fun somethingElseAtTheAddressIsNotJellyfin() = runBlocking {
        answers["/System/Info/Public"] = 200 to "<html>A router</html>"
        assertEquals(Reason.Failed, assertFailsWith<ServerException> { client(token = null).info() }.reason)
        // As Emby says it.
        answers["/System/Info/Public"] = 200 to """{"ServerName":"Homelab","Version":"4.9.1.80","Id":"abc"}"""
        assertEquals(Reason.Failed, assertFailsWith<ServerException> { client(token = null).info() }.reason)
        answers.clear()
        assertEquals(Reason.Failed, assertFailsWith<ServerException> { client(token = null).info() }.reason)
    }

    @Test
    fun aServerThatIsOffIsUnreachable() = runBlocking {
        http.stop(0)
        assertEquals(Reason.Unreachable, assertFailsWith<ServerException> { client().info() }.reason)
    }

    @Test
    fun signingInGivesTheTokenAndARefusalSaysSo() = runBlocking {
        answers["/Users/AuthenticateByName"] = 200 to """{"User":{"Name":"nahuel","Id":"$USER"},"AccessToken":"new-token","ServerId":"abc"}"""
        val user = client(token = null).signIn("nahuel", "right")
        assertEquals("new-token", user.token)
        assertEquals("nahuel", user.userName)
        assertFalse("new-token" in user.toString())
        assertTrue("right" in asked.last().body)
        answers["/Users/AuthenticateByName"] = 401 to ""
        val refused = assertFailsWith<ServerException> { client(token = null).signIn("nahuel", "wrong") }
        assertEquals(Reason.SignIn, refused.reason)
        assertFalse("wrong" in refused.message.orEmpty())
    }

    @Test
    fun videosCarryWhatMatchesThem() = runBlocking {
        answers["/Items"] = 200 to """{"Items":[
            {"Name":"A Movie","Id":"$ITEM","Type":"Movie","MediaType":"Video","ProductionYear":1999,"ProviderIds":{"Tmdb":"603","Imdb":"tt1"},
             "DateCreated":"2026-12-01T10:00:00.0000000Z","ImageTags":{"Primary":"tag1"}},
            {"Name":"Pilot","Id":"$USER","Type":"Episode","MediaType":"Video","SeriesId":"$SHOW","ParentIndexNumber":1,"IndexNumber":2,"IndexNumberEnd":3,
             "ProviderIds":{},"ImageTags":{"Primary":"tag2"}}
            ],"TotalRecordCount":2,"StartIndex":0}"""
        val (movie, episode) = client().videos()
        assertEquals(603, movie.tmdbId)
        assertEquals(1999, movie.year)
        assertTrue(movie.addedAtMs > 0)
        assertTrue(movie.posterUrl!!.startsWith("$address/Items/"))
        assertFalse("the-token" in movie.posterUrl!!)
        assertEquals(listOf(1, 2, 3), listOf(episode.season, episode.episode, episode.lastEpisode))
        assertEquals(SHOW, episode.showServerId)
        assertNull(episode.posterUrl)
        assertTrue("the-token" in asked.last().authorization)
        assertFalse("the-token" in asked.last().query)
    }

    @Test
    fun aFileThisDevicePlaysComesUnchanged() = runBlocking {
        answers["/Items/$ITEM/PlaybackInfo"] = 200 to source(directPlay = true, ""","MediaStreams":[${subtitle(2, "Embed", null)}]""")
        val plan = client().plan(ITEM, ServerQuality.Original)!!
        assertNull(plan.session)
        assertTrue(plan.url.startsWith("$address/Videos/$ITEM/stream?"))
        assertTrue("static=true" in plan.url && "the-token" in plan.url)
        assertTrue(plan.subtitles.isEmpty())
        assertFalse("the-token" in plan.toString())
        // With no limit named, Jellyfin would take the network for a slow one.
        assertTrue("\"MaxStreamingBitrate\":1000000000" in asked.last().body)
    }

    @Test
    fun aConvertedVideoHasASessionToEndAndItsSubtitlesBeside() = runBlocking {
        answers["/Items/$ITEM/PlaybackInfo"] = 200 to source(
            directPlay = false,
            ""","TranscodingUrl":"/videos/$ITEM/master.m3u8?ApiKey=k","MediaStreams":[${subtitle(2, "External", "/Videos/$ITEM/src/Subtitles/2/0/Stream.vtt?ApiKey=k")}]""",
        )
        answers["/Videos/ActiveEncodings"] = 204 to ""
        val client = client(listOf(VideoFormat("h264", maxWidth = 1920)))
        val plan = assertNotNull(client.plan(ITEM, ServerQuality.P720))
        assertEquals("$address/videos/$ITEM/master.m3u8?ApiKey=k", plan.url)
        assertEquals("session-1", plan.session)
        assertEquals(listOf("$address/Videos/$ITEM/src/Subtitles/2/0/Stream.vtt?ApiKey=k"), plan.subtitles.map { it.url })
        assertTrue("\"MaxStreamingBitrate\":5000000" in asked.last().body)
        // Else Jellyfin draws its default subtitle into the picture, for good.
        assertTrue("\"SubtitleStreamIndex\":-1" in asked.last().body)
        assertTrue("\"MediaSourceId\":\"${ITEM.replace("-", "")}\"" in asked.last().body)
        client.stopConversion("session-1")
        assertEquals("DELETE", asked.last().method)
        assertTrue("playSessionId=session-1" in asked.last().query && "deviceId=device-1" in asked.last().query)
    }

    @Test
    fun aConvertedVideoOffersItsAudioAndSendsTheOneAskedFor() = runBlocking {
        answers["/Items/$ITEM/PlaybackInfo"] = 200 to source(
            directPlay = false,
            ""","TranscodingUrl":"/videos/$ITEM/master.m3u8?ApiKey=k","DefaultAudioStreamIndex":1,"MediaStreams":[${audio(1, "ara", null)},${audio(2, "eng", "Commentary")},${audio(3, "fra", null)}]""",
        )
        val plan = client().plan(ITEM, ServerQuality.P720)!!
        assertEquals(listOf("Arabic", "English · Commentary", "French"), plan.audio.map { it.label })
        assertEquals("server:1", plan.audio.single { it.selected }.id)
        val english = client().plan(ITEM, ServerQuality.P720, "server:2")!!
        assertEquals("server:2", english.audio.single { it.selected }.id)
        assertTrue("\"AudioStreamIndex\":2" in asked.last().body)
    }

    @Test
    fun preparingASubtitleAsksForItOnce() = runBlocking {
        answers["/Videos/$ITEM/2/Stream.vtt"] = 200 to "WEBVTT"
        client().prepare(StreamSubtitle("$address/Videos/$ITEM/2/Stream.vtt?ApiKey=a%2Bk", "server:2", "eng", "English", forced = false, vtt = true))
        assertEquals("ApiKey=a%2Bk", asked.single().query)
    }

    @Test
    fun theCallersThreadIsFreeWhileTheServerAnswers() {
        // As Android's main thread must be. The answer's body comes late, after its headers.
        val slow = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val answering = thread {
            slow.accept().use {
                it.getInputStream().read(ByteArray(4096))
                it.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\n".toByteArray()); flush() }
                Thread.sleep(1_000)
                it.getOutputStream().write("WEBVTT".toByteArray())
            }
        }
        val at = "http://127.0.0.1:${slow.localPort}"
        val client = JellyfinApi("Test", "0.2.0") { null }.connect(at, "device-1", "the-token", USER)
        var ticks = 0
        runBlocking {
            val ticking = launch { while (true) { delay(20); ticks++ } }
            client.prepare(StreamSubtitle("$at/2.vtt", "server:2", "eng", "English", forced = false, vtt = true))
            ticking.cancel()
        }
        answering.join()
        slow.close()
        assertTrue(ticks > 25, "ticked $ticks times")
    }

    @Test
    fun theOriginalFileKeepsItsNameAndSize() = runBlocking {
        answers["/Items/$ITEM/PlaybackInfo"] = 200 to source(directPlay = true)
        val file = client().original(ITEM)!!
        assertEquals("A Movie.mkv", file.name)
        assertEquals(1234, file.sizeBytes)
        assertFalse("the-token" in file.toString())
    }

    @Test
    fun aTokenTheServerForgotAsksToSignIn() = runBlocking {
        answers["/Items"] = 401 to ""
        assertEquals(Reason.SignIn, assertFailsWith<ServerException> { client().videos() }.reason)
    }
}
