package ca.taibo.mediaplayer.plugin

/**
 * What the app gives a plugin runtime. Each platform supplies these;
 * the runtime applies the manifest's limits before calling them.
 */
interface HostServices {
    val http: HttpGateway
    val sockets: SocketFactory
    val connection: ConnectionMonitor
    val files: FileAccess

    /** Absolute folder a plugin may write into. */
    fun downloadDir(pluginId: String): String

    fun storage(pluginId: String): KeyValueStore
    fun settings(pluginId: String): Map<String, String>
    fun log(pluginId: String, line: String)
    fun sha1(bytes: ByteArray): ByteArray
}

/** Random-access file I/O on absolute paths. The runtime confines plugins to their own folder. */
interface FileAccess {
    suspend fun write(path: String, offset: Long, bytes: ByteArray)
    suspend fun read(path: String, offset: Long, length: Int): ByteArray
    fun size(path: String): Long
    fun delete(path: String)

    /** Paths of files under [dir], relative to it. */
    fun list(dir: String): List<String>
}

data class HttpRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
)

class HttpResponse(val status: Int, val headers: Map<String, String>, val bytes: ByteArray) {
    constructor(status: Int, headers: Map<String, String>, body: String) : this(status, headers, body.encodeToByteArray())

    val body: String get() = bytes.decodeToString()
}

fun interface HttpGateway {
    suspend fun send(request: HttpRequest): HttpResponse
}

interface SocketFactory {
    suspend fun tcp(host: String, port: Int): PluginSocket
    suspend fun udp(): PluginDatagram
}

interface PluginSocket {
    suspend fun write(bytes: ByteArray)

    /** Up to [max] bytes; empty when the peer closed the connection. */
    suspend fun read(max: Int): ByteArray
    suspend fun close()
}

class Datagram(val host: String, val port: Int, val bytes: ByteArray)

interface PluginDatagram {
    suspend fun send(host: String, port: Int, bytes: ByteArray)
    suspend fun receive(): Datagram
    suspend fun close()
}

enum class Connection { Wifi, Mobile, None }

interface ConnectionMonitor {
    fun current(): Connection

    /** User setting: may plugins use sockets on mobile data. */
    fun allowSocketsOnMobile(): Boolean
}

interface KeyValueStore {
    fun get(key: String): String?
    fun set(key: String, value: String?)
}
