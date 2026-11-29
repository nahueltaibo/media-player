package ca.taibo.mediaplayer.runtime

import ca.taibo.mediaplayer.plugin.Connection
import ca.taibo.mediaplayer.plugin.HostServices
import ca.taibo.mediaplayer.plugin.HttpRequest
import ca.taibo.mediaplayer.plugin.Permission
import ca.taibo.mediaplayer.plugin.PluginDatagram
import ca.taibo.mediaplayer.plugin.PluginException
import ca.taibo.mediaplayer.plugin.PluginJson
import ca.taibo.mediaplayer.plugin.PluginManifest
import ca.taibo.mediaplayer.plugin.PluginSocket
import ca.taibo.mediaplayer.plugin.allowsHost
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/**
 * The raw `__host` object. Every capability check happens here, on the Kotlin
 * side, so nothing a plugin does in JavaScript can skip it.
 */
internal class HostBindings(
    private val manifest: PluginManifest,
    private val services: HostServices,
    private val inbox: ReceiveChannel<String>,
    private val reply: (id: String, json: String) -> Unit,
) {
    private val id = manifest.id
    private val root = services.downloadDir(id)
    private val sockets = mutableMapOf<String, PluginSocket>()
    private val datagrams = mutableMapOf<String, PluginDatagram>()
    private var nextHandle = 0

    fun install(js: QuickJs) = js.define("__host") {
        asyncFunction("next") { inbox.receiveCatching().getOrNull() }
        function("reply") { args -> reply(args.string(0), args.string(1)) }

        asyncFunction("fetch") { args -> fetch(args.string(0), args.string(1)) }
        asyncFunction("fetchBytes") { args ->
            val response = send(args.string(0), args.string(1))
            listOf(response.status, PluginJson.encodeToString(MapSerializer(String.serializer(), String.serializer()), response.headers), response.bytes)
        }
        function("settings") { PluginJson.encodeToString(MapSerializer(String.serializer(), String.serializer()), services.settings(id)) }
        function("storageGet") { args -> services.storage(id).get(args.string(0)) }
        function("storageSet") { args -> services.storage(id).set(args.string(0), args.getOrNull(1) as String?) }
        function("log") { args -> services.log(id, args.string(0)) }
        function("connection") { services.connection.current().name.lowercase() }
        function("sha1") { args -> services.sha1(args.bytes(0)) }

        asyncFunction("tcpOpen") { args ->
            requireSockets()
            val socket = services.sockets.tcp(args.string(0), args.int(1))
            handle().also { sockets[it] = socket }
        }
        asyncFunction("tcpWrite") { args -> socket(args.string(0)).write(args.bytes(1)) }
        asyncFunction("tcpRead") { args -> socket(args.string(0)).read(args.int(1).coerceIn(1, 1 shl 20)) }
        asyncFunction("tcpClose") { args -> sockets.remove(args.string(0))?.close() }

        asyncFunction("udpOpen") {
            requireSockets()
            val datagram = services.sockets.udp()
            handle().also { datagrams[it] = datagram }
        }
        asyncFunction("udpSend") { args -> datagram(args.string(0)).send(args.string(1), args.int(2), args.bytes(3)) }
        asyncFunction("udpReceive") { args ->
            val packet = datagram(args.string(0)).receive()
            listOf(packet.host, packet.port, packet.bytes)
        }
        asyncFunction("udpClose") { args -> datagrams.remove(args.string(0))?.close() }

        asyncFunction("fileWrite") { args -> services.files.write(file(args.string(0)), args.long(1), args.bytes(2)) }
        asyncFunction("fileRead") { args -> services.files.read(file(args.string(0)), args.long(1), args.int(2)) }
        function("fileSize") { args -> services.files.size(file(args.string(0))).toDouble() }
        function("fileRemove") { args -> services.files.delete(file(args.string(0))) }
        function("fileList") {
            requireDownloads()
            PluginJson.encodeToString(ListSerializer(String.serializer()), services.files.list(root))
        }
    }

    suspend fun closeAll() {
        sockets.values.forEach { runCatching { it.close() } }
        datagrams.values.forEach { runCatching { it.close() } }
        sockets.clear()
        datagrams.clear()
    }

    private suspend fun send(url: String, optionsJson: String): ca.taibo.mediaplayer.plugin.HttpResponse {
        val host = hostOf(url) ?: throw PluginException("Only http(s) URLs can be fetched: $url")
        if (!manifest.allowsHost(host)) throw PluginException("$id may not call $host. Add it to the manifest's hosts.")
        val options = PluginJson.decodeFromString(FetchOptions.serializer(), optionsJson)
        return services.http.send(HttpRequest(url, options.method.uppercase(), options.headers, options.body))
    }

    private suspend fun fetch(url: String, optionsJson: String): String {
        val response = send(url, optionsJson)
        return PluginJson.encodeToString(
            FetchResult.serializer(),
            FetchResult(response.status, response.status in 200..299, response.headers, response.body),
        )
    }

    private fun requireSockets() {
        if (Permission.Sockets !in manifest.permissions) throw PluginException("$id didn't ask for the sockets permission")
        val allowed = when (services.connection.current()) {
            Connection.Wifi -> true
            Connection.Mobile -> services.connection.allowSocketsOnMobile()
            Connection.None -> false
        }
        if (!allowed) throw PluginException("Direct connections are off on this network")
    }

    private fun requireDownloads() {
        if (Permission.Downloads !in manifest.permissions) throw PluginException("$id didn't ask for the downloads permission")
    }

    private fun file(name: String): String {
        requireDownloads()
        return confinedPath(root, name)
    }

    private fun handle() = (nextHandle++).toString()
    private fun socket(handle: String) = sockets[handle] ?: throw PluginException("Socket $handle is closed")
    private fun datagram(handle: String) = datagrams[handle] ?: throw PluginException("Socket $handle is closed")

    @Serializable
    private data class FetchOptions(
        val method: String = "GET",
        val headers: Map<String, String> = emptyMap(),
        val body: String? = null,
    )

    @Serializable
    private data class FetchResult(val status: Int, val ok: Boolean, val headers: Map<String, String>, val body: String)
}

private fun Array<Any?>.string(i: Int) = getOrNull(i) as? String ?: throw PluginException("Argument ${i + 1} must be text")
private fun Array<Any?>.long(i: Int) = (getOrNull(i) as? Number)?.toLong() ?: throw PluginException("Argument ${i + 1} must be a number")
private fun Array<Any?>.int(i: Int) = long(i).toInt()
@OptIn(ExperimentalUnsignedTypes::class)
private fun Array<Any?>.bytes(i: Int) = when (val v = getOrNull(i)) {
    is ByteArray -> v
    is UByteArray -> v.asByteArray()
    else -> throw PluginException("Argument ${i + 1} must be a Uint8Array")
}

internal fun hostOf(url: String): String? {
    val rest = when {
        url.startsWith("https://", ignoreCase = true) -> url.substring(8)
        url.startsWith("http://", ignoreCase = true) -> url.substring(7)
        else -> return null
    }
    val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
    return authority.substringAfterLast('@').substringBefore(':').takeIf { it.isNotEmpty() }
}

/** Joins [name] under [root], refusing anything that could escape it. */
internal fun confinedPath(root: String, name: String): String {
    val parts = name.split('/')
    val bad = name.isEmpty() || name.startsWith("/") || '\\' in name || ':' in name ||
        parts.any { it.isEmpty() || it == "." || it == ".." }
    if (bad) throw PluginException("File names must stay inside the plugin's folder: $name")
    return root.trimEnd('/', '\\') + "/" + name
}

/** Whether a URL a plugin hands back, such as an image, is http(s) on one of its declared hosts. */
fun PluginManifest.mayFetch(url: String): Boolean = hostOf(url)?.let { allowsHost(it) } == true
