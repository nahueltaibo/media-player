package ca.taibo.mediaplayer.cast

import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.QueueEntry
import ca.taibo.mediaplayer.playback.QueueSnapshot
import ca.taibo.mediaplayer.playback.RepeatMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun track(n: Int) = Track(MediaId("local:track:$n"), "T$n", null, "Artist", null, "Album", durationMs = 200_000)

private class LocalPlayer : Player {
    val mutable = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = mutable
    override val available = true
    val taken = mutableListOf<Pair<QueueSnapshot, Boolean>>()
    var stops = 0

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

    override fun take(snapshot: QueueSnapshot, play: Boolean) {
        taken += snapshot to play
    }

    override fun stop() {
        stops++
        mutable.value = PlayerState()
    }
}

private class FakeRenderer(override val device: CastDevice) : Renderer {
    override val host = "192.168.1.40"
    val log = mutableListOf<String>()
    var status = RendererStatus(RemoteState.Idle, 0, null, volume = 0.5f)
    var gone = false
    var failing = false

    override suspend fun load(media: RemoteMedia, startMs: Long, play: Boolean) {
        log += "load ${media.title} at $startMs play=$play"
        status = status.copy(state = if (play) RemoteState.Playing else RemoteState.Paused, positionMs = startMs)
    }

    override suspend fun play() {
        log += "play"
    }

    override suspend fun pause() {
        log += "pause"
    }

    override suspend fun seek(positionMs: Long) {
        log += "seek $positionMs"
    }

    override suspend fun setVolume(volume: Float) {
        log += "volume $volume"
    }

    override suspend fun status(): RendererStatus {
        if (gone) throw RendererGone("taken over")
        if (failing) throw IOException("no answer")
        return status
    }

    override suspend fun stop() {
        log += "stop"
    }
}

private class FakeFinder(private val renderer: FakeRenderer?, device: CastDevice) : DeviceFinder {
    override val kind = DeviceKind.Dlna
    override val devices = MutableStateFlow(listOf(device))
    var searching = false

    override fun startSearch() {
        searching = true
    }

    override fun stopSearch() {
        searching = false
    }

    override suspend fun connect(device: CastDevice): Renderer = renderer ?: throw IOException("unreachable")
}

private class FakePublisher : MediaPublisher {
    var openedFor: String? = null
    var closes = 0
    var videos = 0
    var hasVideo = true

    override fun open(deviceHost: String) {
        openedFor = deviceHost
    }

    override fun publish(track: Track) =
        RemoteMedia("http://lan/${track.title}", "audio/mpeg", track.title, track.artistName, track.albumTitle, null, track.durationMs)

    override fun publishVideo(id: MediaId, meta: VideoMeta, subtitles: List<SubtitleSource>): RemoteMedia? {
        if (!hasVideo) return null
        videos++
        val served = subtitles.mapIndexed { i, s -> RemoteSubtitle(i + 1L, s.id, "http://lan/sub$i.vtt", null, s.language, s.label) }
        return RemoteMedia("http://lan/${meta.title}", "video/mp4", meta.title, null, null, null, meta.durationMs, meta, served)
    }

    override fun close() {
        openedFor = null
        closes++
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CastingTest {
    private val tv = CastDevice("uuid:tv", "TV", DeviceKind.Dlna)
    private val local = LocalPlayer()
    private val renderer = FakeRenderer(tv)
    private val publisher = FakePublisher()

    private fun TestScope.casting(finder: FakeFinder = FakeFinder(renderer, tv)) = Casting(local, listOf(finder), publisher, backgroundScope)

    private fun playingHere() {
        local.mutable.value = PlayerState(
            listOf(QueueEntry(1, track(1)), QueueEntry(2, track(2)), QueueEntry(3, track(3))),
            index = 1,
            playing = true,
            positionMs = 30_000,
            repeat = RepeatMode.All,
        )
    }

    @Test
    fun connectingHandsTheQueueAndPositionToTheDevice() = runTest {
        playingHere()
        val casting = casting()
        runCurrent()
        assertEquals(listOf(tv), casting.devices.value)
        casting.connect(tv)
        runCurrent()
        assertEquals(CastSession.Connected(tv), casting.session.value)
        assertEquals("192.168.1.40", publisher.openedFor)
        assertEquals(1, local.stops)
        assertEquals(listOf("load T2 at 30000 play=true"), renderer.log)
        val state = casting.player.state.value
        assertEquals(listOf("T1", "T2", "T3"), state.queue.map { it.track.title })
        assertEquals(1, state.index)
        assertEquals(RepeatMode.All, state.repeat)
    }

    @Test
    fun controlsReachTheDevice() = runTest {
        playingHere()
        val casting = casting()
        casting.connect(tv)
        runCurrent()
        renderer.status = RendererStatus(RemoteState.Playing, 30_000, 200_000)
        advanceTimeBy(1_100)
        casting.player.seekTo(90_000)
        casting.player.playPause()
        casting.setVolume(0.8f)
        casting.player.next()
        runCurrent()
        assertEquals(listOf("load T2 at 30000 play=true", "seek 90000", "pause", "volume 0.8", "load T3 at 0 play=true"), renderer.log)
        assertEquals(0.8f, casting.volume.value)
        assertEquals(2, casting.player.state.value.index)
    }

    @Test
    fun theNextTrackPlaysWhenTheDeviceFinishesOne() = runTest {
        playingHere()
        val casting = casting()
        casting.connect(tv)
        runCurrent()
        renderer.status = RendererStatus(RemoteState.Playing, 12_000, 200_000)
        advanceTimeBy(1_100)
        assertEquals(12_000, casting.player.state.value.positionMs)
        assertTrue(casting.player.state.value.playing)
        renderer.status = RendererStatus(RemoteState.Ended, 0, 200_000)
        advanceTimeBy(1_000)
        assertEquals("load T3 at 0 play=true", renderer.log.last())
        assertEquals(2, casting.player.state.value.index)
    }

    @Test
    fun disconnectingBringsPlaybackBackHere() = runTest {
        playingHere()
        val casting = casting()
        casting.connect(tv)
        runCurrent()
        renderer.status = RendererStatus(RemoteState.Playing, 45_000, 200_000)
        advanceTimeBy(1_100)
        casting.disconnect()
        runCurrent()
        assertEquals(CastSession.Local, casting.session.value)
        assertEquals("stop", renderer.log.last())
        assertNull(publisher.openedFor)
        val (snapshot, play) = local.taken.single()
        assertEquals(listOf("T1", "T2", "T3"), snapshot.tracks.map { it.title })
        assertEquals(1, snapshot.index)
        assertEquals(45_000, snapshot.positionMs)
        assertTrue(play)
        assertEquals(local.state.value, casting.player.state.value)
    }

    @Test
    fun aDeviceThatDropsLeavesTheQueueHerePaused() = runTest {
        playingHere()
        val casting = casting()
        casting.connect(tv)
        runCurrent()
        renderer.gone = true
        advanceTimeBy(1_100)
        runCurrent()
        val lost = assertIs<CastSession.Lost>(casting.session.value)
        assertEquals("taken over", lost.message)
        assertEquals(1, publisher.closes)
        val (snapshot, play) = local.taken.single()
        assertEquals(1, snapshot.index)
        assertFalse(play)
        assertTrue("stop" !in renderer.log)
    }

    @Test
    fun aDeviceThatStopsAnsweringCountsAsGoneAfterAFewTries() = runTest {
        playingHere()
        val casting = casting()
        casting.connect(tv)
        runCurrent()
        renderer.failing = true
        advanceTimeBy(3_100)
        assertIs<CastSession.Connected>(casting.session.value)
        advanceTimeBy(3_000)
        runCurrent()
        assertIs<CastSession.Lost>(casting.session.value)
    }

    @Test
    fun aFailedConnectionKeepsPlayingHere() = runTest {
        playingHere()
        val casting = casting(FakeFinder(null, tv))
        casting.connect(tv)
        runCurrent()
        assertIs<CastSession.Lost>(casting.session.value)
        assertEquals(0, local.stops)
        assertNull(publisher.openedFor)
        assertTrue(casting.player.state.value.playing)
    }

    @Test
    fun searchingIsUpToThePicker() = runTest {
        val finder = FakeFinder(renderer, tv)
        val casting = casting(finder)
        casting.startSearch()
        assertTrue(finder.searching)
        casting.stopSearch()
        assertFalse(finder.searching)
    }
}
