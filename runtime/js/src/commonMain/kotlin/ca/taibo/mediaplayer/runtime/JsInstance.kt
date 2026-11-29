package ca.taibo.mediaplayer.runtime

import ca.taibo.mediaplayer.plugin.HostServices
import ca.taibo.mediaplayer.plugin.PluginException
import ca.taibo.mediaplayer.plugin.PluginJson
import ca.taibo.mediaplayer.plugin.PluginManifest
import com.dokar.quickjs.ModuleContent
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.moduleLoader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration

/**
 * One warm QuickJS runtime per plugin. Calls are queued as messages for the
 * bootstrap loop, so they can overlap. A call that times out restarts the
 * runtime, since a plugin stuck in a loop can't answer anything else.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class JsInstance(
    private val manifest: PluginManifest,
    private val source: String,
    private val services: HostServices,
) {
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lifecycle = Mutex()
    private val pending = mutableMapOf<String, CompletableDeferred<JsonElement>>()
    private var nextId = 0L

    private var requests = Channel<String>(Channel.UNLIMITED)
    private var job: Job? = null
    private var host: HostBindings? = null

    suspend fun call(method: String, argsJson: String, timeout: Duration): JsonElement {
        val reply = CompletableDeferred<JsonElement>()
        val id = lifecycle.withLock {
            ensureRunning()
            (nextId++).toString().also { pending[it] = reply }
        }
        val message = buildJsonObject {
            put("id", id)
            put("method", method)
            put("args", PluginJson.parseToJsonElement(argsJson))
        }.toString()
        requests.send(message)
        val raw = try {
            withTimeout(timeout) { reply.await() }
        } catch (e: TimeoutCancellationException) {
            lifecycle.withLock { pending.remove(id) }
            restart("$method() took longer than $timeout")
            throw PluginException("${manifest.name}: $method() took longer than $timeout", e)
        }
        val obj = raw as? JsonObject ?: throw PluginException("${manifest.name}: malformed reply from $method()")
        obj["error"]?.let { throw PluginException("${manifest.name}: ${it.jsonPrimitive.contentOrNull ?: it}") }
        return obj["ok"] ?: throw PluginException("${manifest.name}: malformed reply from $method()")
    }

    suspend fun stop() = lifecycle.withLock { shutdown(PluginException("${manifest.name} was stopped")) }

    private suspend fun restart(reason: String) = lifecycle.withLock {
        services.log(manifest.id, "Restarting: $reason")
        shutdown(PluginException("${manifest.name} restarted: $reason"))
    }

    private suspend fun shutdown(cause: Exception) {
        requests.close()
        job?.cancelAndJoin()
        job = null
        host?.closeAll()
        host = null
        pending.values.forEach { it.completeExceptionally(cause) }
        pending.clear()
    }

    private fun ensureRunning() {
        if (job?.isActive == true) return
        requests = Channel(Channel.UNLIMITED)
        val inbox = requests
        val bindings = HostBindings(manifest, services, inbox, ::deliver).also { host = it }
        val loader = moduleLoader {
            normalize { _, requested -> requested }
            load { name -> if (name == "plugin") ModuleContent.Source(source) else null }
        }
        job = scope.launch {
            val js = QuickJs.create(dispatcher, loader)
            try {
                bindings.install(js)
                js.evaluate<Any?>(BOOTSTRAP, "bootstrap.js", asModule = true)
                failPending(PluginException("${manifest.name} stopped serving requests"))
            } catch (e: Exception) {
                services.log(manifest.id, "Crashed: ${e.message}")
                failPending(PluginException("${manifest.name} crashed: ${e.message}", e))
            } finally {
                js.close()
            }
        }
    }

    private fun deliver(id: String, replyJson: String) {
        scope.launch {
            val reply = runCatching { PluginJson.parseToJsonElement(replyJson) }.getOrNull()
            lifecycle.withLock { pending.remove(id) }?.complete(reply ?: JsonObject(emptyMap()))
        }
    }

    private fun failPending(cause: Exception) {
        scope.launch {
            lifecycle.withLock {
                pending.values.forEach { it.completeExceptionally(cause) }
                pending.clear()
            }
        }
    }
}
