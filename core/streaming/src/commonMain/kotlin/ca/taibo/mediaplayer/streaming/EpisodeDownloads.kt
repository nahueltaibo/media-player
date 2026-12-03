package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.engine.DownloadCancelledException
import ca.taibo.mediaplayer.engine.DownloadFailedException
import ca.taibo.mediaplayer.engine.FileDownload
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.PodcastEpisode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.jvm.Synchronized

/** Where an episode's download is. A finished one is simply in the cache, and has no state. */
sealed interface EpisodeDownload {
    /** Behind another download. */
    data object Queued : EpisodeDownload

    /** The gate is closed: on mobile data, or another download or stream has the network. */
    data object WaitingForWifi : EpisodeDownload

    /** [fraction] once the host says how big the file is. */
    data class Downloading(val fraction: Float?) : EpisodeDownload

    data class Failed(val message: String) : EpisodeDownload
}

/**
 * Downloads podcast episodes into the cache, one at a time, while [allowed] is true: an episode
 * the user asked for stays pinned, one fetched to play on desktop isn't. [scope]'s dispatcher
 * must allow blocking, as each download blocks a thread. [enforce] keeps the cache under its
 * limit after each new file, without the engine as well.
 */
class EpisodeDownloads(
    private val library: MediaLibrary,
    private val cache: MediaCache,
    private val dir: String,
    private val allowed: Flow<Boolean>,
    private val start: (url: String, destPath: String) -> FileDownload,
    private val scope: CoroutineScope,
    private val enforce: suspend () -> Unit = { cache.enforce(null, null) },
    private val log: (String) -> Unit = {},
) {
    private val _states = MutableStateFlow<Map<MediaId, EpisodeDownload>>(emptyMap())

    /** Downloads queued, waiting, running or failed, by episode. */
    val states: StateFlow<Map<MediaId, EpisodeDownload>> = _states.asStateFlow()

    private val lane = Mutex()
    private val jobs = mutableMapOf<MediaId, Job>()
    private val running = mutableMapOf<MediaId, FileDownload>()

    /** Downloads [episode] unless it is downloading already; the job ends once it is in the cache or failed. */
    @Synchronized
    fun download(episode: PodcastEpisode, pinned: Boolean = true): Job {
        jobs[episode.id]?.takeIf { it.isActive }?.let { return it }
        set(episode.id, EpisodeDownload.Queued)
        val job = scope.launch {
            try {
                if (!allowed.first()) set(episode.id, EpisodeDownload.WaitingForWifi)
                lane.withLock {
                    if (!allowed.first()) set(episode.id, EpisodeDownload.WaitingForWifi)
                    allowed.first { it }
                    fetch(episode, pinned)
                }
            } catch (e: CancellationException) {
                set(episode.id, null)
                throw e
            } catch (e: Exception) {
                // Nothing escapes into the app's scope, where it would close the app.
                log("Download of ${episode.id} failed: $e")
                set(episode.id, EpisodeDownload.Failed("Couldn't download: ${e.message ?: "something went wrong"}"))
            } finally {
                forgetJob(episode.id)
            }
        }
        jobs[episode.id] = job
        return job
    }

    /** Stops [id]'s download; what came so far is kept for the next try. */
    @Synchronized
    fun cancel(id: MediaId) {
        running[id]?.cancel()
        jobs.remove(id)?.cancel()
        set(id, null)
    }

    /** Cancels any download of [id] and deletes its downloaded file, and any partial one. */
    fun remove(id: MediaId) {
        cancel(id)
        enclosureOf(id, null)?.let { deletePartial(destOf(id, it)) }
        cache.forget(id, null)
        log("Removed the download of $id")
    }

    /** True when [id]'s file is in the cache. */
    fun isDownloaded(id: MediaId): Boolean = library.sources(id).any { it.source is MediaSource.CachedFile }

    @Synchronized
    private fun track(id: MediaId, download: FileDownload) {
        running[id] = download
    }

    @Synchronized
    private fun forgetJob(id: MediaId) {
        jobs.remove(id)
        running.remove(id)
    }

    private fun set(id: MediaId, state: EpisodeDownload?) =
        _states.update { if (state == null) it - id else it + (id to state) }

    private suspend fun fetch(episode: PodcastEpisode, pinned: Boolean) {
        val id = episode.id
        if (isDownloaded(id)) {
            set(id, null)
            return
        }
        val enclosure = enclosureOf(id, episode)
        if (enclosure == null) {
            set(id, EpisodeDownload.Failed("This episode has no audio file"))
            return
        }
        val remote = PlaySource.Remote(enclosure)
        val dest = destOf(id, enclosure)
        val download = try {
            start(remote.uri(), dest)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Couldn't start the download of $id: $e")
            set(id, EpisodeDownload.Failed("Couldn't download: ${e.message ?: "the downloader didn't start"}"))
            return
        }
        track(id, download)
        // A cancel between starting and tracking found nothing to stop.
        if (!currentCoroutineContext().isActive) {
            download.cancel()
            set(id, null)
            return
        }
        set(id, EpisodeDownload.Downloading(null))
        log("Downloading $id from ${remote.uri()}")
        val progress = scope.launch {
            while (isActive) {
                val p = download.progress()
                val fraction = p.totalBytes?.takeIf { it > 0 }?.let { (p.bytes.toFloat() / it).coerceIn(0f, 1f) }
                set(id, EpisodeDownload.Downloading(fraction))
                delay(PROGRESS_MS)
            }
        }
        val failure: EpisodeDownload? = try {
            download.run()
            null
        } catch (e: DownloadCancelledException) {
            deletePartial(dest)
            EpisodeDownload.Queued
        } catch (e: DownloadFailedException) {
            log("Download of $id failed: ${e.message}")
            // An HTTP error won't be resumed, so what came so far goes.
            if (e.status != null) deletePartial(dest)
            // An http enclosure whose https connection itself failed: only cleartext might reach it.
            val insecure = remote.upgraded && e.connection && e.status == null
            EpisodeDownload.Failed(if (insecure) PlaySource.INSECURE_MESSAGE else "Couldn't download: ${e.message}")
        } finally {
            // Joined, so a last progress tick can't land after the outcome.
            withContext(NonCancellable) { progress.cancelAndJoin() }
        }
        if (failure != null) {
            set(id, failure.takeIf { it is EpisodeDownload.Failed })
            return
        }
        // Cancelled while it finished: it never shows as downloaded.
        if (!currentCoroutineContext().isActive) {
            cache.files.delete(dest)
            set(id, null)
            return
        }
        val admitted = try {
            cache.admit(id, dest, pinned)
        } catch (e: Exception) {
            log("Couldn't keep the download of $id: $e")
            cache.files.delete(dest)
            set(id, EpisodeDownload.Failed("Couldn't save the download: ${e.message ?: "the disk refused it"}"))
            return
        }
        if (!admitted) cache.files.delete(dest)
        set(id, null)
        log("Downloaded $id")
        runCatching { enforce() }
    }

    private fun enclosureOf(id: MediaId, episode: PodcastEpisode?): String? =
        library.sources(id).firstNotNullOfOrNull { it.source as? MediaSource.Remote }?.url
            ?: episode?.enclosureUrl ?: (library.item(id) as? PodcastEpisode)?.enclosureUrl

    private fun destOf(id: MediaId, enclosure: String) = "$dir/${fileName(id, enclosure)}"

    // The engine's downloader keeps a partial file beside the destination to resume from.
    private fun deletePartial(dest: String) = runCatching { cache.files.delete("$dest.part") }

    private companion object {
        const val PROGRESS_MS = 500L

        fun fileName(id: MediaId, url: String): String {
            val extension = url.substringBefore('?').substringAfterLast('/').substringAfterLast('.', "")
                .lowercase().takeIf { it.length in 1..5 && it.all(Char::isLetterOrDigit) } ?: "audio"
            return id.value.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".download.$extension"
        }
    }
}
