package ca.taibo.mediaplayer.cast

import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.QueueEntry
import ca.taibo.mediaplayer.playback.QueueSnapshot
import ca.taibo.mediaplayer.playback.RepeatMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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

    val played = mutableListOf<Playable>()

    override fun play(item: Playable, startMs: Long, speed: Float) {
        played += item
        mutable.value = PlayerState(listOf(QueueEntry(99, item)), 0, playing = true, positionMs = startMs, speed = speed)
    }

    override fun playParts(parts: List<BookPart>, startMs: Long, speed: Float) {
        played += parts
        mutable.value = PlayerState(parts.mapIndexed { i, p -> QueueEntry(100L + i, p) }, 0, playing = true, speed = speed)
    }

    override fun seekToEntry(entry: QueueEntry, positionMs: Long) = Unit
    override fun updatePartDuration(id: MediaId, durationMs: Long) = Unit
    override fun pauseAtEndOfItem(on: Boolean) = Unit
    override fun skip(deltaMs: Long) = Unit
    override fun setSpeed(speed: Float) = Unit
    override fun setSkipSilence(on: Boolean) = Unit
    override val speedSupported = true
    override val skipSilenceSupported = true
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

    override suspend fun detach() {
        log += "detach"
    }
}

private class FakeFinder(private val renderer: FakeRenderer?, device: CastDevice) : DeviceFinder {
    override val kind = DeviceKind.Dlna
    override val devices = MutableStateFlow(listOf(device))
    var searching = false
    var rescans = 0

    override fun startSearch() {
        searching = true
    }

    override fun stopSearch() {
        searching = false
    }

    override fun rescan() {
        rescans++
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

private class Listener : VideoCastListener {
    var controller: RemoteVideoController? = null
    var media: RemoteMedia? = null
    val states = mutableListOf<RemoteVideoState>()
    val returned = mutableListOf<Triple<Long, Boolean, String?>>()

    override fun onStarted(controller: RemoteVideoController, media: RemoteMedia) {
        this.controller = controller
        this.media = media
    }

    override fun onState(state: RemoteVideoState) {
        states += state
    }

    override fun onReturned(positionMs: Long, playing: Boolean, message: String?) {
        returned += Triple(positionMs, playing, message)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CastingTest {
    private val tv = CastDevice("uuid:tv", "TV", DeviceKind.Dlna)
    private val local = LocalPlayer()
    private val renderer = FakeRenderer(tv)
    private val publisher = FakePublisher()

    private fun TestScope.casting(finder: DeviceFinder = FakeFinder(renderer, tv)) = Casting(local, listOf(finder), publisher, backgroundScope)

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
        assertEquals(listOf("T1", "T2", "T3"), state.queue.map { it.item.title })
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

    @Test
    fun refreshAsksTheNetworkAgain() = runTest {
        val finder = FakeFinder(renderer, tv)
        val casting = casting(finder)
        casting.startSearch()
        casting.rescan()
        assertEquals(1, finder.rescans)
    }

    @Test
    fun aDeviceFoundBeforeHoldsItsPlaceUntilItAnswers() = runTest {
        val finder = FakeFinder(renderer, tv)
        val casting = casting(finder)
        runCurrent()
        casting.stopSearch()
        finder.devices.value = emptyList()
        casting.startSearch()
        runCurrent()
        assertEquals(listOf(tv), casting.missing.value)
        finder.devices.value = listOf(tv)
        runCurrent()
        assertEquals(emptyList(), casting.missing.value)
    }

    @Test
    fun aDeviceThatNeverAnswersDropsOff() = runTest {
        val finder = FakeFinder(renderer, tv)
        val casting = casting(finder)
        runCurrent()
        finder.devices.value = emptyList()
        casting.startSearch()
        advanceTimeBy(14_000)
        assertEquals(listOf(tv), casting.missing.value)
        advanceTimeBy(2_000)
        assertEquals(emptyList(), casting.missing.value)
        casting.rescan()
        runCurrent()
        assertEquals(listOf(tv), casting.missing.value)
        casting.stopSearch()
        runCurrent()
        assertEquals(emptyList(), casting.missing.value)
    }

    private val sintel = VideoMeta("Sintel", 888_000)
    private val subtitle = SubtitleSource("/videos/sintel.en.srt", "/videos/sintel.en.srt", "en", "File", vtt = false)

    private fun videoCast(listener: Listener, startMs: Long = 120_000, play: Boolean = true) =
        VideoCast(MediaId("local:movie:1"), sintel, listOf(subtitle), startMs, play, subtitle = subtitle.id, listener = listener)

    @Test
    fun aVideoPlaysOnTheDeviceFromWhereItWas() = runTest {
        val casting = casting()
        val listener = Listener()
        casting.castVideo(tv, videoCast(listener))
        runCurrent()
        assertEquals(VideoCastState.Casting(tv), casting.videoCast.value)
        assertEquals(listOf("load Sintel at 120000 play=true"), renderer.log)
        assertEquals("192.168.1.40", publisher.openedFor)
        // The chosen subtitle shows from the start.
        assertEquals(listOf(1L), listener.media?.activeTrackIds)
        renderer.status = RendererStatus(RemoteState.Playing, 125_000, 888_000)
        advanceTimeBy(1_100)
        val state = listener.states.last()
        assertEquals(125_000, state.positionMs)
        assertEquals(888_000, state.durationMs)
        assertTrue(state.playing)
        listener.controller!!.seekTo(300_000)
        listener.controller!!.playPause()
        runCurrent()
        assertEquals(listOf("seek 300000", "pause"), renderer.log.drop(1))
    }

    @Test
    fun endingTheVideoCastReturnsItAtTheDevicesPosition() = runTest {
        val casting = casting()
        val listener = Listener()
        casting.castVideo(tv, videoCast(listener))
        runCurrent()
        renderer.status = RendererStatus(RemoteState.Playing, 400_000, 888_000)
        advanceTimeBy(1_100)
        casting.endVideo()
        runCurrent()
        assertEquals(VideoCastState.Local, casting.videoCast.value)
        assertEquals("stop", renderer.log.last())
        assertNull(publisher.openedFor)
        assertEquals(Triple(400_000L, true, null), listener.returned.single())
    }

    @Test
    fun aDroppedDeviceReturnsTheVideoPaused() = runTest {
        val casting = casting()
        val listener = Listener()
        casting.castVideo(tv, videoCast(listener))
        runCurrent()
        renderer.status = RendererStatus(RemoteState.Playing, 200_000, 888_000)
        advanceTimeBy(1_100)
        renderer.gone = true
        advanceTimeBy(1_000)
        runCurrent()
        val lost = assertIs<VideoCastState.Lost>(casting.videoCast.value)
        assertEquals("taken over", lost.message)
        assertEquals(Triple(200_000L, false, "taken over"), listener.returned.single())
        assertTrue("stop" !in renderer.log)
        assertEquals(1, publisher.closes)
    }

    @Test
    fun aVideoTheDeviceCantPlayComesBackWithAMessage() = runTest {
        val casting = casting()
        val listener = Listener()
        casting.castVideo(tv, videoCast(listener))
        runCurrent()
        renderer.status = RendererStatus(RemoteState.Buffering, 120_000, null)
        advanceTimeBy(1_100)
        renderer.status = RendererStatus(RemoteState.Error, 0, null, error = "TV couldn't play this video")
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(VideoCastState.Lost(tv, "TV couldn't play this video"), casting.videoCast.value)
        val (position, playing, message) = listener.returned.single()
        assertEquals(120_000, position)
        assertTrue(playing)
        assertEquals("TV couldn't play this video", message)
        assertEquals("stop", renderer.log.last())
    }

    @Test
    fun anIdleDeviceCountsOnlyOnceItStartedOrAfterTwentySeconds() = runTest {
        val casting = casting()
        val listener = Listener()
        casting.castVideo(tv, videoCast(listener))
        runCurrent()
        // Google Cast reports Idle until the load lands.
        renderer.status = RendererStatus(RemoteState.Idle, 0, null)
        advanceTimeBy(10_100)
        assertEquals(VideoCastState.Casting(tv), casting.videoCast.value)
        advanceTimeBy(10_000)
        runCurrent()
        assertIs<VideoCastState.Lost>(casting.videoCast.value)
        assertEquals("TV can't play this video", listener.returned.single().third)
    }

    @Test
    fun aVideoCastLeavesTheMusicSessionAlone() = runTest {
        val casting = casting()
        casting.castVideo(tv, videoCast(Listener()))
        runCurrent()
        assertEquals(CastSession.Local, casting.session.value)
        assertEquals(0, local.stops)
        assertTrue(local.taken.isEmpty())
    }

    @Test
    fun musicCantCastWhileAVideoDoes() = runTest {
        playingHere()
        val casting = casting()
        casting.castVideo(tv, videoCast(Listener()))
        runCurrent()
        casting.connect(tv)
        runCurrent()
        assertEquals(CastSession.Local, casting.session.value)
        assertEquals(listOf("load Sintel at 120000 play=true"), renderer.log)
        assertEquals(VideoCastState.Casting(tv), casting.videoCast.value)
    }

    @Test
    fun castingAVideoBringsCastMusicBackPaused() = runTest {
        playingHere()
        val casting = casting()
        casting.connect(tv)
        runCurrent()
        casting.castVideo(tv, videoCast(Listener()))
        runCurrent()
        assertEquals(CastSession.Local, casting.session.value)
        val (snapshot, play) = local.taken.single()
        assertEquals(1, snapshot.index)
        assertFalse(play)
        assertEquals(VideoCastState.Casting(tv), casting.videoCast.value)
        assertEquals("load Sintel at 120000 play=true", renderer.log.last())
    }

    @Test
    fun aVideoWithNoSourceStaysHere() = runTest {
        publisher.hasVideo = false
        val casting = casting()
        val listener = Listener()
        casting.castVideo(tv, videoCast(listener, startMs = 5_000, play = false))
        runCurrent()
        assertIs<VideoCastState.Lost>(casting.videoCast.value)
        assertEquals(Triple(5_000L, false, "this video has no source to cast"), listener.returned.single())
        assertNull(publisher.openedFor)
    }

    @Test
    fun aDeviceStillBufferingIsntTimedOut() = runTest {
        val casting = casting()
        val listener = Listener()
        casting.castVideo(tv, videoCast(listener))
        runCurrent()
        // A cold torrent: the device waits on this phone, which waits on peers.
        renderer.status = RendererStatus(RemoteState.Buffering, 120_000, null)
        advanceTimeBy(40_100)
        assertEquals(VideoCastState.Casting(tv), casting.videoCast.value)
        assertTrue(listener.returned.isEmpty())
        renderer.status = RendererStatus(RemoteState.Playing, 121_000, 888_000)
        advanceTimeBy(1_000)
        assertTrue(listener.states.last().playing)
    }

    @Test
    fun anErrorCountsEvenBeforeTheDeviceStarted() = runTest {
        val casting = casting()
        val listener = Listener()
        casting.castVideo(tv, videoCast(listener))
        runCurrent()
        renderer.status = RendererStatus(RemoteState.Error, 0, null, error = "TV can't play this video")
        advanceTimeBy(1_100)
        runCurrent()
        assertEquals(VideoCastState.Lost(tv, "TV can't play this video"), casting.videoCast.value)
        assertEquals("TV can't play this video", listener.returned.single().third)
    }

    @Test
    fun theNextVideoOnTheSameDeviceKeepsItsSession() = runTest {
        val casting = casting()
        val first = Listener()
        casting.castVideo(tv, videoCast(first))
        runCurrent()
        val next = Listener()
        casting.castVideo(tv, videoCast(next, startMs = 0))
        runCurrent()
        assertEquals(listOf("load Sintel at 120000 play=true", "detach", "load Sintel at 0 play=true"), renderer.log)
        assertTrue(first.returned.isEmpty())
        assertEquals(VideoCastState.Casting(tv), casting.videoCast.value)
    }

    private val book = Book(MediaId("local:book:1"), "Dune", "Frank Herbert", durationMs = 3_600_000)

    @Test
    fun aBookDoesntCastAndSaysWhy() = runTest {
        val casting = casting()
        val notices = mutableListOf<String>()
        backgroundScope.launch { casting.notices.collect { notices += it } }
        casting.player.play(book, 0, 1.5f)
        runCurrent()
        casting.connect(tv)
        runCurrent()
        assertEquals(CastSession.Local, casting.session.value)
        assertEquals(listOf("Casting audiobooks isn't supported yet"), notices)
        assertEquals(0, local.stops)
        assertNull(publisher.openedFor)
        assertTrue(renderer.log.isEmpty())
    }

    @Test
    fun aSingleBookEndsTheMusicCastAndPlaysHere() = runTest {
        playingHere()
        val casting = casting()
        casting.connect(tv)
        runCurrent()
        casting.player.play(book, 60_000, 1.5f)
        runCurrent()
        assertEquals(CastSession.Local, casting.session.value)
        assertEquals("stop", renderer.log.last())
        assertEquals(listOf<Playable>(book), local.played)
        // The cast music doesn't come back over the book.
        assertTrue(local.taken.isEmpty())
        assertEquals(book, casting.player.state.value.current?.item)
        assertNull(casting.player.state.value.snapshot())
    }

    @Test
    fun aBookEndsTheMusicCastAndPlaysHere() = runTest {
        playingHere()
        val casting = casting()
        casting.connect(tv)
        runCurrent()
        val parts = (0..1).map { BookPart(MediaId("local:part:$it"), "P$it", MediaId("local:book:1"), "Dune", null, it, 20_000) }
        casting.player.playParts(parts, 25_000, 1.5f)
        runCurrent()
        assertEquals(CastSession.Local, casting.session.value)
        assertEquals("stop", renderer.log.last())
        assertEquals<List<Playable>>(parts, local.played)
        assertTrue(local.taken.isEmpty())
        assertEquals(parts.first(), casting.player.state.value.current?.item)
    }

    @Test
    fun aBookCancelsAConnectionInProgress() = runTest {
        playingHere()
        val slow = object : DeviceFinder {
            override val kind = DeviceKind.Dlna
            override val devices = MutableStateFlow(listOf(tv))
            override fun startSearch() = Unit
            override fun stopSearch() = Unit
            override suspend fun connect(device: CastDevice): Renderer {
                delay(5_000)
                return renderer
            }
        }
        val casting = casting(slow)
        casting.connect(tv)
        runCurrent()
        assertEquals(CastSession.Connecting(tv), casting.session.value)
        casting.player.play(book, 0, 1f)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(CastSession.Local, casting.session.value)
        assertEquals(0, local.stops)
        assertTrue(renderer.log.isEmpty())
        assertEquals(book, local.state.value.current?.item)
    }

    @Test
    fun aBookThatEndedNoLongerHoldsMusicBack() = runTest {
        val casting = casting()
        casting.player.play(book, 0, 1f)
        runCurrent()
        local.mutable.value = local.mutable.value.copy(playing = false, ended = true)
        casting.connect(tv)
        runCurrent()
        assertEquals(CastSession.Connected(tv), casting.session.value)
    }
}
