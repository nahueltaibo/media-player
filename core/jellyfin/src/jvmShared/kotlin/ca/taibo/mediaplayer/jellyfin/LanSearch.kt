package ca.taibo.mediaplayer.jellyfin

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException

/** One of this device's networks: its address there, and where a broadcast to it goes. */
internal class Lan(val own: Inet4Address, val prefix: Int, val broadcast: InetAddress?)

/**
 * Finds Jellyfin servers on this device's networks. It asks them all at once, as Jellyfin's own apps
 * do, and also tries Jellyfin's usual port on each nearby address: a server in Docker often doesn't
 * hear the question, or its answer gets lost. [info] asks one address, and only what it confirms counts.
 */
internal class LanSearch(
    private val port: Int = JELLYFIN_PORT,
    private val askPort: Int = ASK_PORT,
    private val lans: () -> List<Lan> = ::ownLans,
    private val askMs: Long = ASK_MS,
    private val info: suspend (address: String) -> ServerInfo,
) {
    fun run(): Flow<List<FoundServer>> = channelFlow {
        val lock = Mutex()
        // By server id, as one server may answer at several addresses.
        val found = linkedMapOf<String, FoundServer>()

        suspend fun check(address: String): Boolean {
            val info = withTimeoutOrNull(INFO_MS) {
                try {
                    info(address)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Whatever answered, it isn't a server the app can use.
                    null
                }
            } ?: return false
            lock.withLock {
                if (found.putIfAbsent(info.id ?: address, FoundServer(info.name, address)) == null) send(found.values.toList())
            }
            return true
        }

        val lans = runCatching(lans).getOrDefault(emptyList())
        launch {
            ask(lans) { said, from ->
                // The address it gives may be one only its container knows.
                launch { said?.takeIf(::usable)?.let { check(it) } == true || check("http://$from:$port") }
            }
        }
        val connections = Semaphore(CONNECTIONS)
        for (host in lans.flatMap { near(it.own.address, it.prefix) }.distinct()) {
            launch { if (connections.withPermit { listens(host) }) check("http://$host:$port") }
        }
    }.flowOn(Dispatchers.IO)

    /** Asks every network at once; [onAnswer] gets the address a server gives, and the one it answered from. */
    private fun ask(lans: List<Lan>, onAnswer: (said: String?, from: String) -> Unit) {
        val question = "Who is JellyfinServer?".toByteArray(Charsets.US_ASCII)
        val everywhere = lans.mapNotNull { it.broadcast } + InetAddress.getByName("255.255.255.255")
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                // UDP drops packets, so it asks twice. A network that can't be asked doesn't stop the others.
                repeat(2) {
                    for (to in everywhere) runCatching { socket.send(DatagramPacket(question, question.size, to, askPort)) }
                }
                val end = System.nanoTime() + askMs * 1_000_000
                val answered = mutableSetOf<Pair<String?, String>>()
                while (true) {
                    val left = (end - System.nanoTime()) / 1_000_000
                    if (left <= 0) break
                    socket.soTimeout = left.toInt()
                    val packet = DatagramPacket(ByteArray(2048), 2048)
                    socket.receive(packet)
                    val from = packet.address.hostAddress ?: continue
                    if (!ServerAddress.isHome(from)) continue
                    val said = addressIn(String(packet.data, 0, packet.length, Charsets.UTF_8))
                    if (answered.size < MAX_ANSWERS && answered.add(said to from)) onAnswer(said, from)
                }
            }
        } catch (_: SocketTimeoutException) {
            // Everyone who wanted to has answered.
        } catch (_: IOException) {
            // Nothing to ask through; the port is still tried.
        }
    }

    private fun listens(host: String): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), CONNECT_MS) }
        true
    } catch (_: IOException) {
        false
    }

    internal companion object {
        const val JELLYFIN_PORT = 8096
        const val ASK_PORT = 7359
        private const val ASK_MS = 3_000L
        private const val INFO_MS = 5_000L
        private const val CONNECT_MS = 600
        private const val CONNECTIONS = 48
        private const val MAX_ANSWERS = 16
        private const val MAX_LANS = 4

        private val ADDRESS = Regex(""""Address"\s*:\s*"([^"\\]+)"""")

        /** The address in a server's [answer], such as `{"Address":"http://192.168.1.10:8096","Id":"…","Name":"…"}`. */
        fun addressIn(answer: String): String? = ADDRESS.find(answer)?.groupValues?.get(1)?.trimEnd('/')

        /** Whether the app would take [address] if the user typed it, and as it is. */
        private fun usable(address: String): Boolean = runCatching { address in ServerAddress.candidates(address) }.getOrDefault(false)

        /** The other addresses on the network of [own], or the 254 around it when that is larger. This device's own too. */
        fun near(own: ByteArray, prefix: Int): List<String> {
            val bits = 32 - prefix.coerceIn(24, 32)
            val number = own.fold(0L) { n, b -> (n shl 8) or (b.toLong() and 0xff) }
            val first = number shr bits shl bits
            val all = first until first + (1L shl bits)
            // The first names the network and the last is its broadcast, where there is room for them.
            val hosts = if (bits >= 2) all.drop(1).dropLast(1) else all.toList()
            return hosts.map { n -> (24 downTo 0 step 8).joinToString(".") { ((n shr it) and 0xff).toString() } }
        }

        /** Home networks only: no VPN such as Tailscale, whose range isn't one, and nothing public. */
        private fun ownLans(): List<Lan> = NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
            .flatMap { it.interfaceAddresses }
            .mapNotNull { a ->
                val own = a.address as? Inet4Address
                if (own?.isSiteLocalAddress == true) Lan(own, a.networkPrefixLength.toInt(), a.broadcast) else null
            }
            .take(MAX_LANS).toList()
    }
}
