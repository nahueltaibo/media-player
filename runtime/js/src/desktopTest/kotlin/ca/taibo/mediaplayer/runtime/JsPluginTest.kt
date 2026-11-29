package ca.taibo.mediaplayer.runtime

import ca.taibo.mediaplayer.model.SearchQuery
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.model.Source
import ca.taibo.mediaplayer.plugin.Connection
import ca.taibo.mediaplayer.plugin.ConnectionMonitor
import ca.taibo.mediaplayer.plugin.FileAccess
import ca.taibo.mediaplayer.plugin.TransportStatus
import ca.taibo.mediaplayer.plugin.HostServices
import ca.taibo.mediaplayer.plugin.HttpGateway
import ca.taibo.mediaplayer.plugin.HttpResponse
import ca.taibo.mediaplayer.plugin.KeyValueStore
import ca.taibo.mediaplayer.plugin.PLUGIN_API_VERSION
import ca.taibo.mediaplayer.plugin.Permission
import ca.taibo.mediaplayer.plugin.PluginDatagram
import ca.taibo.mediaplayer.plugin.PluginException
import ca.taibo.mediaplayer.plugin.PluginKind
import ca.taibo.mediaplayer.plugin.PluginManifest
import ca.taibo.mediaplayer.plugin.PluginSocket
import ca.taibo.mediaplayer.plugin.SettingField
import ca.taibo.mediaplayer.plugin.SettingType
import ca.taibo.mediaplayer.plugin.SocketFactory
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class FakeServices(
    var connectionNow: Connection = Connection.Wifi,
    private val respond: suspend (ca.taibo.mediaplayer.plugin.HttpRequest) -> HttpResponse = { HttpResponse(404, emptyMap(), "") },
) : HostServices {
    val fileData = mutableMapOf<String, ByteArray>()
    val logs = mutableListOf<String>()
    private val kv = mutableMapOf<String, String>()

    override val http = HttpGateway { respond(it) }
    override val sockets = object : SocketFactory {
        override suspend fun tcp(host: String, port: Int): PluginSocket = throw PluginException("no network in tests")
        override suspend fun udp(): PluginDatagram = throw PluginException("no network in tests")
    }
    override val connection = object : ConnectionMonitor {
        override fun current() = connectionNow
        override fun allowSocketsOnMobile() = false
    }
    override val files = object : FileAccess {
        override suspend fun write(path: String, offset: Long, bytes: ByteArray) {
            val old = fileData[path] ?: ByteArray(0)
            val out = old.copyOf(maxOf(old.size, (offset + bytes.size).toInt()))
            bytes.copyInto(out, offset.toInt())
            fileData[path] = out
        }
        override suspend fun read(path: String, offset: Long, length: Int) =
            fileData.getValue(path).copyOfRange(offset.toInt(), offset.toInt() + length)
        override fun size(path: String) = fileData[path]?.size?.toLong() ?: 0
        override fun delete(path: String) { fileData.remove(path) }
        override fun list(dir: String) = fileData.keys.map { it.removePrefix("$dir/") }
    }

    override fun downloadDir(pluginId: String) = "/data/$pluginId"
    override fun storage(pluginId: String) = object : KeyValueStore {
        override fun get(key: String) = kv["$pluginId/$key"]
        override fun set(key: String, value: String?) {
            if (value == null) kv.remove("$pluginId/$key") else kv["$pluginId/$key"] = value
        }
    }
    override fun settings(pluginId: String) = mapOf("greeting" to "hi")
    override fun log(pluginId: String, line: String) { logs += line }
    override fun sha1(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(bytes)
}

class JsPluginTest {

    private fun manifest(vararg kinds: PluginKind, permissions: Set<Permission> = emptySet()) = PluginManifest(
        id = "test",
        name = "Test",
        version = "1",
        apiVersion = PLUGIN_API_VERSION,
        provides = kinds.toSet(),
        hosts = listOf("api.example.com"),
        permissions = permissions,
        transports = if (PluginKind.Transport in kinds) setOf("torrent") else emptySet(),
    )

    @Test
    fun searchRunsTheModuleAndTagsResults() = runBlocking {
        val services = FakeServices(respond = { HttpResponse(200, emptyMap(), """[{"name":"Song A","by":"Band"}]""") })
        val plugin = JsPlugin(
            manifest(PluginKind.Catalog), """
            export default {
              async search(query) {
                const res = await host.fetch("https://api.example.com/s?q=" + encodeURIComponent(query.text));
                const items = JSON.parse(res.body);
                return { songs: items.map(i => ({ id: i.name, title: i.name + " " + host.settings.greeting, artist: i.by })) };
              },
            };
            """.trimIndent(), services,
        )
        val results = plugin.search(SearchQuery("band"))
        assertEquals("Song A hi", results.songs.single().title)
        assertEquals("test", results.songs.single().pluginId)
        plugin.close()
    }

    @Test
    fun slowCallsDontBlockOthers() = runBlocking {
        val services = FakeServices(respond = { r ->
            if ("slow" in r.url) kotlinx.coroutines.delay(800)
            HttpResponse(200, emptyMap(), r.url)
        })
        val plugin = JsPlugin(
            manifest(PluginKind.Catalog), """
            export default {
              async search(q) { const r = await host.fetch("https://api.example.com/" + q.text); return { songs: [{ id: "1", title: r.body }] }; },
            };
            """.trimIndent(), services,
        )
        val slow = async { plugin.search(SearchQuery("slow")) }
        val start = System.currentTimeMillis()
        assertContains(plugin.search(SearchQuery("fast")).songs.single().title, "fast")
        assertTrue(System.currentTimeMillis() - start < 700, "fast call waited for the slow one")
        slow.await()
        plugin.close()
    }

    @Test
    fun undeclaredHostsAreRefused() = runBlocking {
        val plugin = JsPlugin(
            manifest(PluginKind.Catalog),
            """export default { async search() { await host.fetch("https://evil.example.org/"); return {}; } };""",
            FakeServices(),
        )
        val error = assertFailsWith<PluginException> { plugin.search(SearchQuery("x")) }
        assertContains(error.message.orEmpty(), "evil.example.org")
        plugin.close()
    }

    @Test
    fun hungPluginIsRestarted() = runBlocking {
        val plugin = JsPlugin(
            manifest(PluginKind.Catalog), """
            export default {
              async search(q) { if (q.text === "hang") { while (true) {} } return { songs: [{ id: "1", title: "ok" }] }; },
            };
            """.trimIndent(), FakeServices(), callTimeout = 500.milliseconds,
        )
        assertFailsWith<PluginException> { plugin.search(SearchQuery("hang")) }
        assertEquals("ok", plugin.search(SearchQuery("fine")).songs.single().title)
        plugin.close()
    }

    @Test
    fun socketsNeedThePermission() = runBlocking {
        val plugin = JsPlugin(
            manifest(PluginKind.Catalog),
            """export default { async search() { await host.net.tcp("1.2.3.4", 6881); return {}; } };""",
            FakeServices(),
        )
        val error = assertFailsWith<PluginException> { plugin.search(SearchQuery("x")) }
        assertContains(error.message.orEmpty(), "sockets permission")
        plugin.close()
    }

    @Test
    fun socketsFollowTheMobileDataRule() = runBlocking {
        val plugin = JsPlugin(
            manifest(PluginKind.Catalog, permissions = setOf(Permission.Sockets)),
            """export default { async search() { await host.net.tcp("1.2.3.4", 6881); return {}; } };""",
            FakeServices(connectionNow = Connection.Mobile),
        )
        val error = assertFailsWith<PluginException> { plugin.search(SearchQuery("x")) }
        assertContains(error.message.orEmpty(), "off on this network")
        plugin.close()
    }

    @Test
    fun filesAreConfinedAndBytesRoundTrip() = runBlocking {
        val services = FakeServices()
        val plugin = JsPlugin(
            manifest(PluginKind.Catalog, permissions = setOf(Permission.Downloads)), """
            export default {
              async search(q) {
                if (q.text === "escape") { await host.files.write("../x", 0, new Uint8Array([1])); }
                await host.files.write("a/b.bin", 2, new Uint8Array([7, 8, 9]));
                const back = await host.files.read("a/b.bin", 2, 3);
                const hash = host.crypto.sha1(new Uint8Array([97, 98, 99]));
                return { songs: [{ id: "1", title: Array.from(back).join(",") + "|" + Array.from(hash).slice(0, 2).join(",") }] };
              },
            };
            """.trimIndent(), services,
        )
        // sha1("abc") starts with a9 99
        assertEquals("7,8,9|169,153", plugin.search(SearchQuery("ok")).songs.single().title)
        assertTrue("/data/test/a/b.bin" in services.fileData)
        assertFailsWith<PluginException> { plugin.search(SearchQuery("escape")) }
        plugin.close()
    }

    @Test
    fun typedArrayViewsCrossTheBridgeIntact() = runBlocking {
        val plugin = JsPlugin(
            manifest(PluginKind.Catalog), """
            export default {
              async search() {
                const view = new Uint8Array([0, 97, 98, 99, 0]).subarray(1, 4);
                return { songs: [{ id: "1", title: Array.from(host.crypto.sha1(view)).slice(0, 2).join(",") }] };
              },
            };
            """.trimIndent(), FakeServices(),
        )
        assertEquals("169,153", plugin.search(SearchQuery("x")).songs.single().title)
        plugin.close()
    }

    @Test
    fun transportSessionsReportProgress() = runBlocking {
        val plugin = JsPlugin(
            manifest(PluginKind.Transport, permissions = setOf(Permission.Downloads)), """
            const sessions = {};
            export default {
              async open(source) { sessions.s1 = 4096; return { session: "s1", file: source.infoHash + ".mp3", size: 10000 }; },
              async available(session, offset) { return Math.max(0, sessions[session] - offset); },
              async close(session) { delete sessions[session]; },
            };
            """.trimIndent(), FakeServices(),
        )
        val session = plugin.open(Source.Transported("torrent", JsonObject(mapOf("infoHash" to JsonPrimitive("abc")))))
        assertEquals("/data/test/abc.mp3", session.path)
        assertEquals(10000, session.sizeBytes)
        assertEquals(1096, session.available(3000))
        assertEquals(TransportStatus(), session.status(), "a plugin without status() reports nothing")
        session.close()
        plugin.close()
    }

    @Test
    fun enrichKeepsTheSongsIdentity() = runBlocking {
        val plugin = JsPlugin(
            manifest(PluginKind.Metadata),
            """export default { async enrich(song) { return { ...song, id: "other", genre: "Jazz" }; } };""",
            FakeServices(),
        )
        val song = plugin.enrich(Song(id = "s", pluginId = "local", title = "T"))
        assertEquals(Song(id = "s", pluginId = "local", title = "T", genre = "Jazz"), song)
        plugin.close()
    }
}

class RegistryTest {

    private val manifest = PluginManifest(
        id = "radio", name = "Radio", version = "1", apiVersion = PLUGIN_API_VERSION,
        provides = setOf(PluginKind.Catalog),
        settings = listOf(SettingField("key", "API key", SettingType.Secret), SettingField("region", "Region", default = "CA")),
    )

    @Test
    fun persistsInstallsTogglesAndSettings() = runBlocking {
        val store = InMemoryPluginStateStore()
        val downloader = PluginDownloader { HttpResponse(404, emptyMap(), "") }
        PluginRegistry(emptyList(), store, FakeServices(), downloader).apply {
            install(InstalledPlugin("https://x/manifest.json", manifest, "export default {};"))
            setEnabled("radio", false)
            setSettings("radio", mapOf("key" to "secret!"))
        }
        val reloaded = PluginRegistry(emptyList(), store, FakeServices(), downloader)
        assertEquals(false, reloaded.entries.value.single().enabled)
        assertEquals(mapOf("region" to "CA", "key" to "secret!"), reloaded.settings("radio"))
        assertEquals(emptyMap(), store.load().withoutSecrets().settings.getValue("radio"))
    }

    @Test
    fun updatesListWhatNeedsApproval() = runBlocking {
        val next = manifest.copy(version = "2", hosts = listOf("new.example.com"), permissions = setOf(Permission.Sockets))
        val files = mapOf(
            "https://x/manifest.json" to ca.taibo.mediaplayer.plugin.PluginJson.encodeToString(PluginManifest.serializer(), next),
            "https://x/plugin.js" to "export default {};",
        )
        val downloader = PluginDownloader { r -> files[r.url]?.let { HttpResponse(200, emptyMap(), it) } ?: HttpResponse(404, emptyMap(), "") }
        val registry = PluginRegistry(emptyList(), InMemoryPluginStateStore(), FakeServices(), downloader)
        registry.install(InstalledPlugin("https://x/manifest.json", manifest, "export default {};"))
        val update = registry.checkUpdate("radio")!!
        assertEquals(listOf("new.example.com"), update.changes.newHosts)
        assertEquals(setOf(Permission.Sockets), update.changes.newPermissions)
        assertTrue(update.changes.needsApproval)
    }

    @Test
    fun relativeEntries() {
        assertEquals("https://a.com/p/x.js", resolveRelative("https://a.com/p/manifest.json", "x.js"))
        assertEquals("https://a.com/x.js", resolveRelative("https://a.com/p/manifest.json", "/x.js"))
    }
}
