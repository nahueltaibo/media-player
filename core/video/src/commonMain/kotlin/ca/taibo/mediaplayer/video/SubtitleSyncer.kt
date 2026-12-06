package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.engine.SubtitleTiming
import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.jvm.Synchronized

/** What earlier syncs found, per subtitle file, so a file is synced once. */
interface TimingRecords {
    /** What syncing [path] found, or null when it wasn't synced, or the file changed since. */
    fun get(path: String): TimingFix?

    fun put(path: String, fix: TimingFix)
}

/** Records kept only while the app runs, for tests and where nothing is saved. */
class MemoryTimingRecords : TimingRecords {
    private val kept = mutableMapOf<String, TimingFix>()

    @Synchronized
    override fun get(path: String): TimingFix? = kept[path]

    @Synchronized
    override fun put(path: String, fix: TimingFix) {
        kept[path] = fix
    }
}

/** A subtitle's sync as the player shows it. */
data class SubtitleSyncStatus(
    val id: MediaId,
    val path: String,
    /** From 0 to 1 while it runs. */
    val progress: Float,
    /** What it found, once [done]; null when it couldn't check. */
    val fix: TimingFix? = null,
    val done: Boolean = false,
) {
    /** True once done and the subtitle fits the video, as it is or fixed. */
    val fits: Boolean get() = done && fix != null && (fix.timing == SubtitleTiming.InSync || fix.fixed)
}

/**
 * Syncs a subtitle file to the video's voices in the background, while the video keeps playing:
 * the video's audio is decoded on the side, the file re-timed when it's off, and [reload] shows it
 * again in place. A file is synced once; its result is kept in [records].
 */
class SubtitleSyncer(
    private val fixer: SubtitleTimingFixer,
    private val records: TimingRecords,
    private val scope: CoroutineScope,
    /** Shows the re-timed file at the path in place of the old one, if that video still plays. */
    private val reload: suspend (MediaId, String) -> Unit,
    private val log: (String) -> Unit = {},
) {
    private val _status = MutableStateFlow<SubtitleSyncStatus?>(null)

    /** The sync under way or just done; null when there's none to show. */
    val status: StateFlow<SubtitleSyncStatus?> = _status

    private var job: Job? = null

    /** What an earlier sync of [path] found; null when it wasn't synced. */
    fun synced(path: String): TimingFix? = runCatching { records.get(path) }.getOrNull()

    /**
     * Syncs the subtitle at [path] for the video [id], which is [durationMs] long when known. Does
     * nothing while that file syncs already; a file synced before only shows its result again.
     */
    fun sync(id: MediaId, path: String, durationMs: Long?) {
        val now = _status.value
        if (now != null && now.path == path && !now.done) return
        synced(path)?.let {
            job?.cancel()
            _status.value = SubtitleSyncStatus(id, path, 1f, it, done = true)
            return
        }
        job?.cancel()
        _status.value = SubtitleSyncStatus(id, path, 0f)
        job = scope.launch {
            val fix = try {
                fixer.fix(id, path, durationMs) { p ->
                    _status.update { s -> if (s != null && s.path == path && !s.done && p > s.progress) s.copy(progress = p) else s }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Sync of $path failed: ${e.message}")
                null
            }
            // One that couldn't be saved fixed may be tried again.
            if (fix != null && (fix.timing != SubtitleTiming.Fixable || fix.fixed)) runCatching { records.put(path, fix) }.onFailure { log("Couldn't keep the sync of $path: ${it.message}") }
            if (fix?.fixed == true) runCatching { reload(id, path) }.onFailure { log("Couldn't show $path again: ${it.message}") }
            _status.value = SubtitleSyncStatus(id, path, 1f, fix, done = true)
        }
    }

    /** Hides a finished sync's result. */
    fun dismiss() {
        _status.update { if (it?.done == true) null else it }
    }

    /** Stops a sync under way and forgets the video's speech, as when the video closes. */
    fun stop() {
        job?.cancel()
        job = null
        _status.value = null
        scope.launch { fixer.forget() }
    }
}

/** Whether the sync can work on the subtitle at [path]: SRT files only, as it writes SRT. */
fun syncable(path: String?): Boolean = path != null && path.lowercase().endsWith(".srt")
