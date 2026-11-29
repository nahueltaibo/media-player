package ca.taibo.mediaplayer.host

import ca.taibo.mediaplayer.plugin.ConnectionMonitor
import ca.taibo.mediaplayer.plugin.Datagram
import ca.taibo.mediaplayer.plugin.FileAccess
import ca.taibo.mediaplayer.plugin.HostServices
import ca.taibo.mediaplayer.plugin.HttpGateway
import ca.taibo.mediaplayer.plugin.HttpResponse
import ca.taibo.mediaplayer.plugin.KeyValueStore
import ca.taibo.mediaplayer.plugin.PluginDatagram
import ca.taibo.mediaplayer.plugin.PluginException
import ca.taibo.mediaplayer.plugin.PluginSocket
import ca.taibo.mediaplayer.plugin.SocketFactory
import io.ktor.client.HttpClient
import io.ktor.client.request.headers
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpMethod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Properties

/**
 * [HostServices] for Android and desktop, which both run on the JVM.
 * [dataDir] holds plugin downloads and storage; the platform supplies connectivity.
 */
class JvmHostServices(
    private val dataDir: File,
    override val connection: ConnectionMonitor,
    private val client: HttpClient = HttpClient(),
) : HostServices {

    private val _logs = MutableStateFlow<Map<String, List<String>>>(emptyMap())

    /** Recent log lines per plugin, newest last, for the plugin log screen. */
    val logs: StateFlow<Map<String, List<String>>> = _logs.asStateFlow()

    override val http = HttpGateway { request ->
        val response = client.request(request.url) {
            method = HttpMethod.parse(request.method)
            headers { request.headers.forEach { (k, v) -> append(k, v) } }
            request.body?.let { setBody(it) }
        }
        HttpResponse(
            status = response.status.value,
            headers = response.headers.entries().associate { it.key.lowercase() to it.value.joinToString(", ") },
            bytes = response.readRawBytes(),
        )
    }

    override val sockets = object : SocketFactory {
        override suspend fun tcp(host: String, port: Int): PluginSocket = withContext(Dispatchers.IO) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = READ_TIMEOUT_MS
            } catch (e: Exception) {
                socket.close()
                throw PluginException("Couldn't connect to $host:$port: ${e.message}", e)
            }
            JvmSocket(socket)
        }

        override suspend fun udp(): PluginDatagram = withContext(Dispatchers.IO) { JvmDatagram(DatagramSocket()) }
    }

    override val files = object : FileAccess {
        override suspend fun write(path: String, offset: Long, bytes: ByteArray) = withContext(Dispatchers.IO) {
            File(path).parentFile?.mkdirs()
            RandomAccessFile(path, "rw").use {
                it.seek(offset)
                it.write(bytes)
            }
        }

        override suspend fun read(path: String, offset: Long, length: Int): ByteArray = withContext(Dispatchers.IO) {
            RandomAccessFile(path, "r").use {
                it.seek(offset)
                val out = ByteArray(minOf(length.toLong(), (it.length() - offset).coerceAtLeast(0)).toInt())
                it.readFully(out)
                out
            }
        }

        override fun size(path: String) = File(path).length()
        override fun delete(path: String) {
            File(path).delete()
        }

        override fun list(dir: String): List<String> {
            val root = File(dir)
            return root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.toList()
        }
    }

    override fun downloadDir(pluginId: String) = File(dataDir, "plugins/$pluginId/files").also { it.mkdirs() }.absolutePath

    override fun storage(pluginId: String): KeyValueStore = PropertiesStore(File(dataDir, "plugins/$pluginId/storage.properties"))

    /** Replaced by the plugin registry, which owns settings. */
    override fun settings(pluginId: String): Map<String, String> = emptyMap()

    override fun log(pluginId: String, line: String) {
        _logs.update { all -> all + (pluginId to (all[pluginId].orEmpty() + line).takeLast(MAX_LOG_LINES)) }
    }

    override fun sha1(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(bytes)

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 60_000
        const val MAX_LOG_LINES = 300
    }
}

private class JvmSocket(private val socket: Socket) : PluginSocket {
    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        socket.getOutputStream().write(bytes)
        socket.getOutputStream().flush()
    }

    override suspend fun read(max: Int): ByteArray = withContext(Dispatchers.IO) {
        val buffer = ByteArray(max)
        val n = try {
            socket.getInputStream().read(buffer)
        } catch (e: java.net.SocketTimeoutException) {
            throw PluginException("Read timed out", e)
        }
        if (n <= 0) ByteArray(0) else buffer.copyOf(n)
    }

    override suspend fun close() = withContext(Dispatchers.IO) { socket.close() }
}

private class JvmDatagram(private val socket: DatagramSocket) : PluginDatagram {
    init {
        socket.soTimeout = 15_000
    }

    override suspend fun send(host: String, port: Int, bytes: ByteArray) = withContext(Dispatchers.IO) {
        socket.send(DatagramPacket(bytes, bytes.size, InetSocketAddress(host, port)))
    }

    override suspend fun receive(): Datagram = withContext(Dispatchers.IO) {
        val buffer = ByteArray(65_535)
        val packet = DatagramPacket(buffer, buffer.size)
        try {
            socket.receive(packet)
        } catch (e: java.net.SocketTimeoutException) {
            throw PluginException("No UDP reply", e)
        }
        Datagram(packet.address.hostAddress, packet.port, buffer.copyOf(packet.length))
    }

    override suspend fun close() = withContext(Dispatchers.IO) { socket.close() }
}

private class PropertiesStore(private val file: File) : KeyValueStore {
    @Synchronized
    override fun get(key: String): String? = load().getProperty(key)

    @Synchronized
    override fun set(key: String, value: String?) {
        val props = load()
        if (value == null) props.remove(key) else props.setProperty(key, value)
        file.parentFile?.mkdirs()
        file.outputStream().use { props.store(it, null) }
    }

    private fun load() = Properties().apply { if (file.exists()) file.inputStream().use { load(it) } }
}

/** Streams a URL to a file through a `.part` sibling, so a failed download leaves nothing behind. */
suspend fun downloadToFile(url: String, headers: Map<String, String>, toPath: String) = withContext(Dispatchers.IO) {
    val target = File(toPath)
    target.parentFile?.mkdirs()
    val connection = java.net.URI(url).toURL().openConnection() as java.net.HttpURLConnection
    headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
    connection.connectTimeout = 15_000
    connection.readTimeout = 60_000
    try {
        if (connection.responseCode !in 200..299) throw PluginException("HTTP ${connection.responseCode} from $url")
        connection.inputStream.use { input -> target.outputStream().use { input.copyTo(it) } }
    } catch (e: Exception) {
        target.delete()
        throw e
    } finally {
        connection.disconnect()
    }
}
