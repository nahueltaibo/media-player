package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.DownloadFailedException
import ca.taibo.mediaplayer.engine.DownloadProgress
import ca.taibo.mediaplayer.engine.FileDownload
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.PodcastEpisode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EpisodeDownloadsTest {
    private val library = openMediaLibrary(null)
    private val files = FakeFiles()
    // No torrent engine: podcasts work without it.
    private val cache = MediaCache(library, null, files, { 1 }, limitBytes = 250)
    private val allowed = MutableStateFlow(true)
    private val fetched = mutableListOf<String>()
    // Each failing address and how: an HTTP status, or a connection that failed.
    private val failing = mutableMapOf<String, DownloadFailedException>()
    private var enforced = 0

    private inner class FakeDownload(private val url: String, private val dest: String) : FileDownload {
        override fun run() {
            fetched += url
            failing[url]?.let { throw it }
            files.files[dest] = 100
        }

        override fun progress() = DownloadProgress(0, null)

        override fun cancel() = Unit
    }

    private val downloads = EpisodeDownloads(
        library, cache, "/cache/downloads", allowed, { url, dest -> FakeDownload(url, dest) },
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        enforce = {
            enforced++
            cache.enforce(null, null)
        },
    )

    private fun episode(n: Int, url: String = "https://cdn.example.com/$n.mp3"): PodcastEpisode {
        val e = PodcastEpisode(MediaId("pod:ep:$n"), "Episode $n", MediaId("pod:1"), enclosureUrl = url)
        library.upsert(e, 1)
        return e
    }

    @Test
    fun aDownloadLandsInTheCachePinnedAndPlaysFromThere() = runBlocking {
        val e = episode(1, "http://cdn.example.com/1.mp3")
        downloads.download(e).join()
        assertEquals(listOf("https://cdn.example.com/1.mp3"), fetched)
        val cached = library.sources(e.id).first { it.source is MediaSource.CachedFile }
        assertTrue(cached.pinned)
        assertTrue(downloads.isDownloaded(e.id))
        assertEquals(PlaySource.Local((cached.source as MediaSource.CachedFile).path), SourceResolver(library, null, files) { 1 }.playable(e.id))
        assertEquals(emptyMap(), downloads.states.value)
        assertEquals(1, enforced)
    }

    @Test
    fun itWaitsForWifi() = runBlocking {
        allowed.value = false
        val e = episode(2)
        val job = downloads.download(e)
        withTimeout(5_000) { downloads.states.first { it[e.id] == EpisodeDownload.WaitingForWifi } }
        assertTrue(fetched.isEmpty())
        allowed.value = true
        job.join()
        assertTrue(downloads.isDownloaded(e.id))
    }

    @Test
    fun aFailingHttpsUpgradeSaysItNeedsAnInsecureConnection() = runBlocking {
        val insecure = episode(3, "http://old.example.com/3.mp3")
        failing["https://old.example.com/3.mp3"] = DownloadFailedException("refused", null, connection = true)
        downloads.download(insecure).join()
        assertEquals(EpisodeDownload.Failed("This episode needs an insecure connection"), downloads.states.value[insecure.id])
        val gone = episode(4)
        failing["https://cdn.example.com/4.mp3"] = DownloadFailedException("connection refused", null, connection = true)
        downloads.download(gone).join()
        assertEquals(EpisodeDownload.Failed("Couldn't download: connection refused"), downloads.states.value[gone.id])
        assertFalse(downloads.isDownloaded(gone.id))
    }

    @Test
    fun anUpgradedEnclosureThatIsMissingOrOfflineKeepsItsOwnMessage() = runBlocking {
        val missing = episode(7, "http://old.example.com/7.mp3")
        failing["https://old.example.com/7.mp3"] = DownloadFailedException("The host refused the download (404).", 404)
        downloads.download(missing).join()
        assertEquals(EpisodeDownload.Failed("Couldn't download: The host refused the download (404)."), downloads.states.value[missing.id])
        val offline = episode(8, "http://old.example.com/8.mp3")
        failing["https://old.example.com/8.mp3"] = DownloadFailedException("The host didn't answer. Check the connection.", null)
        downloads.download(offline).join()
        assertEquals(
            EpisodeDownload.Failed("Couldn't download: The host didn't answer. Check the connection."),
            downloads.states.value[offline.id],
        )
    }

    @Test
    fun removingDeletesTheFileAndItsSource() = runBlocking {
        val e = episode(5)
        downloads.download(e).join()
        val path = (library.sources(e.id).first { it.source is MediaSource.CachedFile }.source as MediaSource.CachedFile).path
        downloads.remove(e.id)
        assertFalse(path in files.files)
        assertFalse(downloads.isDownloaded(e.id))
        assertEquals(listOf(MediaSource.Remote(e.enclosureUrl!!)), library.sources(e.id).map { it.source })
    }

    @Test
    fun withoutTheEngineTheCacheCountsFilesAndEvictsUnpinnedOnes() = runBlocking {
        val streamed = MediaId("pod:ep:old")
        files.files["/cache/old"] = 200
        library.addSource(streamed, StoredSource(MediaSource.CachedFile("/cache/old"), 200, pinned = false, addedAtMs = 0))
        downloads.download(episode(6)).join()
        // 300 bytes against 250: the unpinned file goes, the pinned download stays.
        assertEquals(100, cache.usedBytes())
        assertFalse("/cache/old" in files.files)
        cache.clear(null, null)
        assertEquals(100, cache.usedBytes())
    }

    private fun downloadsWith(start: (String, String) -> FileDownload) = EpisodeDownloads(
        library, cache, "/cache/downloads", allowed, start, CoroutineScope(SupervisorJob() + Dispatchers.IO),
    )

    @Test
    fun aDownloaderThatWontStartOrADiskThatRefusesFailsTheRow() = runBlocking {
        val broken = downloadsWith { _, _ -> throw IllegalStateException("The streaming engine didn't load") }
        val e = episode(9)
        broken.download(e).join()
        assertEquals(EpisodeDownload.Failed("Couldn't download: The streaming engine didn't load"), broken.states.value[e.id])
        val full = object : CacheFiles by files {
            override fun moveIn(from: String, name: String): String = throw java.io.IOException("No space left on device")
        }
        val fullCache = MediaCache(library, null, full, { 1 })
        val refusing = EpisodeDownloads(
            library, fullCache, "/cache/downloads", allowed, { url, dest -> FakeDownload(url, dest) },
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
        refusing.download(e).join()
        assertEquals(EpisodeDownload.Failed("Couldn't save the download: No space left on device"), refusing.states.value[e.id])
        assertFalse(refusing.isDownloaded(e.id))
    }

    @Test
    fun aCancelledDownloadNeverShowsAsDownloadedAndLeavesNoPartialFile() = runBlocking {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var cancelled = false
        val slow = downloadsWith { _, dest ->
            object : FileDownload {
                override fun run() {
                    files.files["$dest.part"] = 50
                    started.countDown()
                    release.await()
                    // A native download that finished just as it was cancelled.
                    files.files.remove("$dest.part")
                    files.files[dest] = 100
                    if (cancelled) throw ca.taibo.mediaplayer.engine.DownloadCancelledException()
                }
                override fun progress() = DownloadProgress(50, 100)
                override fun cancel() {
                    cancelled = true
                }
            }
        }
        val e = episode(10)
        val job = slow.download(e)
        started.await()
        slow.cancel(e.id)
        release.countDown()
        job.join()
        assertTrue(cancelled)
        assertFalse(slow.isDownloaded(e.id))
        assertEquals(emptyMap(), slow.states.value)
        assertTrue(files.files.keys.none { it.endsWith(".part") })
    }

    @Test
    fun anHttpErrorOrRemoveDeletesThePartialFile() = runBlocking {
        val e = episode(11)
        val dest = "/cache/downloads/pod_ep_11.download.mp3"
        files.files["$dest.part"] = 40
        failing["https://cdn.example.com/11.mp3"] = DownloadFailedException("The host refused the download (410).", 410)
        downloads.download(e).join()
        assertFalse("$dest.part" in files.files)
        files.files["$dest.part"] = 40
        downloads.remove(e.id)
        assertFalse("$dest.part" in files.files)
    }

    @Test
    fun aDownloadWhoseScopeEndsLeavesNoState() = runBlocking {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ending = EpisodeDownloads(
            library, cache, "/cache/downloads", allowed,
            { _, dest ->
                object : FileDownload {
                    override fun run() {
                        started.countDown()
                        release.await()
                        files.files[dest] = 100
                    }
                    override fun progress() = DownloadProgress(0, null)
                    override fun cancel() = Unit
                }
            },
            scope,
        )
        val e = episode(12)
        val job = ending.download(e)
        started.await()
        job.cancel()
        release.countDown()
        job.join()
        assertEquals(emptyMap(), ending.states.value)
        assertFalse(ending.isDownloaded(e.id))
    }
}
