package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.plugin.PluginJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlinx.serialization.Serializable

/** What the cache knows about a key. */
sealed interface CachedArt {
    class Hit(val bytes: ByteArray) : CachedArt

    /** Looked up recently and nothing was found. */
    data object Missing : CachedArt

    data object Unknown : CachedArt
}

/**
 * Artwork bytes on disk, keyed by strings like `album:artist|title`. Least recently used
 * images go first once the folder passes [maxBytes]. "Nothing found" is remembered for
 * [missingTtlMs] so a rescan or a scroll doesn't ask the network again.
 */
class ArtworkCache(
    dir: String,
    private val maxBytes: Long = 64L * 1024 * 1024,
    private val missingTtlMs: Long = 7L * 24 * 60 * 60 * 1000,
    private val now: () -> Long,
) {
    private val root = Path(dir)
    private val indexPath = Path(dir, INDEX)
    private val mutex = Mutex()
    private var index: MutableMap<String, Entry>? = null

    val sizeBytes: Long get() = index?.values?.sumOf { it.size } ?: 0

    suspend fun get(key: String): CachedArt = locked { entries ->
        val entry = entries[key] ?: return@locked CachedArt.Unknown
        when {
            entry.file == null && now() - entry.at < missingTtlMs -> CachedArt.Missing
            entry.file == null -> CachedArt.Unknown.also { entries.remove(key) }
            else -> {
                val bytes = runCatching { SystemFileSystem.source(Path(root, entry.file)).buffered().use { it.readByteArray() } }.getOrNull()
                if (bytes == null) {
                    entries.remove(key)
                    CachedArt.Unknown
                } else {
                    entries[key] = entry.copy(at = now())
                    CachedArt.Hit(bytes)
                }
            }
        }
    }

    suspend fun put(key: String, bytes: ByteArray) = locked { entries ->
        val file = fileName(key)
        SystemFileSystem.sink(Path(root, file)).buffered().use { it.write(bytes) }
        entries[key] = Entry(file, bytes.size.toLong(), now())
        evict(entries, keep = key)
        save(entries)
    }

    suspend fun putMissing(key: String) = locked { entries ->
        entries.remove(key)?.file?.let { delete(it) }
        entries[key] = Entry(null, 0, now())
        save(entries)
    }

    private fun evict(entries: MutableMap<String, Entry>, keep: String) {
        var total = entries.values.sumOf { it.size }
        val oldest = entries.entries.filter { it.value.file != null && it.key != keep }.sortedBy { it.value.at }
        for ((key, entry) in oldest) {
            if (total <= maxBytes) break
            entries.remove(key)
            delete(entry.file!!)
            total -= entry.size
        }
    }

    private suspend fun <T> locked(block: (MutableMap<String, Entry>) -> T): T = mutex.withLock {
        withContext(Dispatchers.IO) { block(index ?: load().also { index = it }) }
    }

    private fun load(): MutableMap<String, Entry> {
        SystemFileSystem.createDirectories(root)
        val entries = runCatching {
            SystemFileSystem.source(indexPath).buffered().use { PluginJson.decodeFromString(Index.serializer(), it.readString()) }.entries
        }.getOrDefault(emptyMap()).toMutableMap()
        // Images written just before a crash have no index entry; nothing would ever evict them.
        val known = entries.values.mapNotNull { it.file }.toSet() + INDEX
        SystemFileSystem.list(root).filter { it.name !in known }.forEach { runCatching { SystemFileSystem.delete(it) } }
        return entries
    }

    private fun save(entries: Map<String, Entry>) {
        val tmp = Path(root, "$INDEX.tmp")
        SystemFileSystem.sink(tmp).buffered().use { it.writeString(PluginJson.encodeToString(Index.serializer(), Index(entries))) }
        SystemFileSystem.atomicMove(tmp, indexPath)
    }

    private fun delete(file: String) {
        runCatching { SystemFileSystem.delete(Path(root, file), mustExist = false) }
    }

    @Serializable
    private data class Entry(val file: String?, val size: Long, val at: Long)

    @Serializable
    private data class Index(val entries: Map<String, Entry>)

    private companion object {
        const val INDEX = "index.json"

        /** FNV-1a, so names stay the same across runs and platforms. */
        fun fileName(key: String): String {
            var hash = -0x340d631b7bdddcdbL
            key.encodeToByteArray().forEach { hash = (hash xor (it.toLong() and 0xff)) * 0x100000001b3L }
            return hash.toULong().toString(16).padStart(16, '0') + ".img"
        }
    }
}
