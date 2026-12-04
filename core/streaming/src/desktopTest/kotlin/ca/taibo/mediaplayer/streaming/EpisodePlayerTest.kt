package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.DownloadProgress
import ca.taibo.mediaplayer.engine.FileDownload
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.playback.ListenSettings
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.QueueEntry
import ca.taibo.mediaplayer.playback.QueueSnapshot
import ca.taibo.mediaplayer.playback.RepeatMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

internal class RecordingPlayer : Player {
    val plays = mutableListOf<Triple<Playable, Long, Float>>()
    val mutable = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = mutable
    override val available = true
    override fun play(item: Playable, startMs: Long, speed: Float) {
        plays += Triple(item, startMs, speed)
    }
    override fun playAll(tracks: List<Track>, start: Int, shuffle: Boolean) = Unit
    override fun restore(tracks: List<Track>, index: Int, positionMs: Long, shuffle: Boolean, repeat: RepeatMode) = Unit
    override fun playPause() = Unit
    override fun next() = Unit
    override fun previous() = Unit
    override fun seekTo(positionMs: Long) = Unit
    override fun skipTo(entry: QueueEntry) = Unit
    override fun setShuffle(on: Boolean) = Unit
    override fun setRepeat(mode: RepeatMode) = Unit
    override fun playNext(tracks: List<Track>) = Unit
    override fun addToQueue(tracks: List<Track>) = Unit
    override fun move(entry: QueueEntry, to: Int) = Unit
    override fun remove(entry: QueueEntry) = Unit
    override fun reload() = Unit
    override fun take(snapshot: QueueSnapshot, play: Boolean) = Unit
    override fun stop() = Unit
    val partPlays = mutableListOf<Triple<List<BookPart>, Long, Float>>()
    override fun playParts(parts: List<BookPart>, startMs: Long, speed: Float) {
        partPlays += Triple(parts, startMs, speed)
    }
    override fun seekToEntry(entry: QueueEntry, positionMs: Long) = Unit
    override fun pauseAtEndOfItem(on: Boolean) = Unit
    override fun skip(deltaMs: Long) = Unit
    override fun setSpeed(speed: Float) = Unit
    override fun setSkipSilence(on: Boolean) = Unit
    override val speedSupported = false
    override val skipSilenceSupported = false
}

class EpisodePlayerTest {
    private val library = openMediaLibrary(null)
    private val files = FakeFiles()
    private val cache = MediaCache(library, null, files, { 1 })
    private val allowed = MutableStateFlow(false)
    private val downloads = EpisodeDownloads(
        library, cache, "/cache/downloads", allowed,
        { _, dest ->
            object : FileDownload {
                override fun run() {
                    files.files[dest] = 100
                }
                override fun progress() = DownloadProgress(0, null)
                override fun cancel() = Unit
            }
        },
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
    )
    private val player = RecordingPlayer()
    private val episodes = EpisodePlayer(library, player, downloads, downloadFirst = true)

    private fun episode(n: Int) = PodcastEpisode(MediaId("pod:ep:$n"), "E$n", MediaId("pod:1"), enclosureUrl = "https://cdn/$n.mp3")
        .also { library.upsert(it, 1) }

    @Test
    fun aNewerTapSupersedesAnEpisodeStillDownloading() = runBlocking {
        val a = episode(1)
        val b = episode(2)
        val first = async(Dispatchers.Default) { episodes.play(a) }
        withTimeout(5_000) { downloads.states.first { it[a.id] != null } }
        val second = async(Dispatchers.Default) { episodes.play(b) }
        withTimeout(5_000) { downloads.states.first { it[b.id] != null } }
        allowed.value = true
        assertEquals(false, first.await())
        assertEquals(true, second.await())
        assertEquals(listOf<Playable>(b), player.plays.map { it.first })
    }

    @Test
    fun aDoubleTapPlaysOnceFromWhereItStoppedAtThePodcastsSpeed() = runBlocking {
        val a = episode(3)
        library.saveProgress(a.id, PlaybackProgress(60_000, null, false, 1))
        ListenSettings(library).setSpeed(a.podcastId, 1.5f)
        val first = async(Dispatchers.Default) { episodes.play(a) }
        withTimeout(5_000) { downloads.states.first { it[a.id] != null } }
        val second = async(Dispatchers.Default) { episodes.play(a) }
        allowed.value = true
        first.await()
        second.await()
        assertEquals(listOf(Triple<Playable, Long, Float>(a, 57_000, 1.5f)), player.plays)
    }

    @Test
    fun musicStartedWhileAnEpisodeDownloadsKeepsPlaying() = runBlocking {
        val a = episode(4)
        val song = Track(MediaId("local:track:1"), "Song", null, null, null, null)
        player.mutable.value = PlayerState(listOf(QueueEntry(1, song), QueueEntry(2, song)), 0, playing = true)
        val request = async(Dispatchers.Default) { episodes.play(a) }
        withTimeout(5_000) { downloads.states.first { it[a.id] != null } }
        // The queue moving on doesn't count; a new queue does.
        player.mutable.value = player.mutable.value.copy(index = 1)
        player.mutable.value = PlayerState(listOf(QueueEntry(7, song)), 0, playing = true)
        allowed.value = true
        assertEquals(false, request.await())
        assertEquals(emptyList(), player.plays)
    }

    @Test
    fun theQueueMovingOnDoesntDropTheEpisode() = runBlocking {
        val a = episode(5)
        val song = Track(MediaId("local:track:1"), "Song", null, null, null, null)
        player.mutable.value = PlayerState(listOf(QueueEntry(1, song), QueueEntry(2, song)), 0, playing = true)
        val request = async(Dispatchers.Default) { episodes.play(a) }
        withTimeout(5_000) { downloads.states.first { it[a.id] != null } }
        player.mutable.value = player.mutable.value.copy(index = 1)
        allowed.value = true
        assertEquals(true, request.await())
    }
}

class BookPlayerTest {
    private val library = openMediaLibrary(null)
    private val player = RecordingPlayer()
    private val books = BookPlayer(library, player)
    private val bookId = MediaId("local:book:1")
    private val book = Book(bookId, "Book", null, listOf(Chapter("One", 0), Chapter("Two", 20_000), Chapter("Three", 40_000)), 60_000)
    private val parts = (0..2).map { BookPart(MediaId("local:part:$it"), "Part $it", bookId, "Book", null, it, 20_000) }

    init {
        library.upsert(book, 1)
        parts.reversed().forEach { library.upsert(it, 1) }
    }

    @Test
    fun aBookResumesALittleBeforeWhereItStoppedAtItsSpeed() = runBlocking {
        library.saveProgress(bookId, PlaybackProgress(45_000, 60_000, false, 1))
        ListenSettings(library).setSpeed(bookId, 1.5f)
        assertEquals(true, books.play(bookId))
        assertEquals(listOf(Triple(parts, 42_000L, 1.5f)), player.partPlays)
    }

    @Test
    fun aFinishedBookStartsOver() = runBlocking {
        library.setPlayed(bookId, true, 5)
        books.play(bookId)
        assertEquals(0L, player.partPlays.single().second)
    }

    @Test
    fun aChapterStartsTheBookThereOrMovesThereWhenQueued() = runBlocking {
        books.playChapter(book, 2)
        assertEquals(40_000L, player.partPlays.single().second)
        assertEquals(false, books.play(MediaId("local:book:none")))
    }
}

class FinishedBookTest {
    private val library = openMediaLibrary(null)
    private val player = RecordingPlayer()
    private val books = BookPlayer(library, player)
    private val bookId = MediaId("local:book:2")
    private val book = Book(bookId, "Book", null, listOf(Chapter("One", 0), Chapter("Two", 20_000)), 40_000)
    private val parts = (0..1).map { BookPart(MediaId("local:part:b$it"), "Part $it", bookId, "Book", null, it, 20_000) }

    init {
        library.upsert(book, 1)
        parts.forEach { library.upsert(it, 1) }
    }

    @Test
    fun aChapterOfABookThatEndedStartsItAgainRatherThanSeekingTheEndedQueue() = runBlocking {
        player.mutable.value = PlayerState(parts.mapIndexed { i, p -> QueueEntry(i.toLong(), p) }, 1, positionMs = 20_000, ended = true)
        books.playChapter(book, 0)
        assertEquals(listOf(Triple(parts, 0L, 1f)), player.partPlays)
    }
}
