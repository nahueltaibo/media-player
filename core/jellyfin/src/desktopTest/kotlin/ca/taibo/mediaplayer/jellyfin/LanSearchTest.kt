package ca.taibo.mediaplayer.jellyfin

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Searches this computer alone: its loopback network of one address, with a stand-in server on it. */
class LanSearchTest {
    private val here = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val udp = DatagramSocket(0, here)
    private val asked = ConcurrentLinkedQueue<String>()

    @AfterTest
    fun close() = udp.close()

    private fun answers(json: String) = thread(isDaemon = true) {
        runCatching {
            while (true) {
                val packet = DatagramPacket(ByteArray(256), 256)
                udp.receive(packet)
                asked += String(packet.data, 0, packet.length)
                udp.send(DatagramPacket(json.toByteArray(), json.toByteArray().size, packet.socketAddress))
            }
        }
    }

    private fun search(port: Int, info: (String) -> ServerInfo) = runBlocking {
        LanSearch(port, udp.localPort, { listOf(Lan(here, 32, here)) }, askMs = 700) { info(it) }.run().toList()
    }

    // Nothing listens there once it is closed.
    private fun closedPort() = ServerSocket(0).use { it.localPort }

    private val off = ServerException("Off.", ServerException.Reason.Unreachable)

    @Test
    fun aServerThatAnswersIsFoundAtTheAddressItGives() {
        answers("""{"Address":"http://192.168.1.5:8097/jf","Id":"abc","Name":"Homelab","EndpointAddress":null,"New":1}""")
        val lists = search(closedPort()) { ServerInfo("Homelab", "12.2.0", "abc") }
        assertEquals(listOf(listOf(FoundServer("Homelab", "http://192.168.1.5:8097/jf"))), lists)
        assertEquals("Who is JellyfinServer?", asked.first())
    }

    @Test
    fun anAddressOnlyItsContainerKnowsGivesWayToTheOneItAnsweredFrom() {
        answers("""{"Address":"http://172.17.0.2:8096","Id":"abc","Name":"Homelab"}""")
        val port = closedPort()
        val lists = search(port) { if ("172.17" in it) throw off else ServerInfo("Homelab", "12.2.0", "abc") }
        assertEquals(listOf(FoundServer("Homelab", "http://127.0.0.1:$port")), lists.last())
    }

    @Test
    fun aServerThatHearsNoQuestionIsFoundByItsPortOnce() = ServerSocket(0, 50, here).use { tcp ->
        val lists = search(tcp.localPort) { ServerInfo("Homelab", "12.2.0", "abc") }
        assertEquals(listOf(listOf(FoundServer("Homelab", "http://127.0.0.1:${tcp.localPort}"))), lists)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun somethingElseOnThePortIsLeftOut() = ServerSocket(0, 50, here).use { tcp ->
        assertEquals(emptyList(), search(tcp.localPort) { throw ServerException("Not Jellyfin.", ServerException.Reason.Failed) })
    }

    @Test
    fun anAnswerTheAppCouldNotUseIsNotAsked() {
        answers("""{"Address":"http://example.com:8096","Id":"abc","Name":"Homelab"}""")
        val tried = ConcurrentLinkedQueue<String>()
        search(closedPort()) { tried += it; throw off }
        assertTrue(tried.none { "example.com" in it }, "$tried")
        assertNull(LanSearch.addressIn("hello"))
    }

    @Test
    fun nearbyAddressesStayOnTheNetworkAndNumberAtMost254() {
        val own = byteArrayOf(192.toByte(), 168.toByte(), 1, 77)
        val all = LanSearch.near(own, 24)
        assertEquals(254, all.size)
        assertEquals("192.168.1.1" to "192.168.1.254", all.first() to all.last())
        assertEquals(all, LanSearch.near(own, 16))
        assertEquals(listOf("192.168.1.77", "192.168.1.78"), LanSearch.near(own, 30))
        assertEquals(listOf("192.168.1.77"), LanSearch.near(own, 32))
    }
}
