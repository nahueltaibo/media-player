package ca.taibo.mediaplayer.ui.app

import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.streaming.VideoTarget
import ca.taibo.mediaplayer.video.VideoAvailability
import ca.taibo.mediaplayer.video.VideoResolver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamPlayTest {
    private val target = VideoTarget(42, null)
    private val id = TmdbIds.idOf(target)!!
    private val movie = Movie(id, "Movie")
    private val library = openMediaLibrary(null)

    private class Resolver(var answer: () -> VideoAvailability?) : VideoResolver {
        var gate: CompletableDeferred<Unit>? = null
        var resolves = 0

        override fun known(target: VideoTarget): VideoAvailability? = null

        override suspend fun resolve(target: VideoTarget): VideoAvailability? {
            resolves++
            gate?.await()
            return answer()
        }
    }

    private val opened = mutableListOf<Pair<Playable, Long>>()
    private var playing: MediaId? = null

    private fun TestScope.stream(resolver: VideoResolver) = StreamPlay(
        target, resolver, library, this, { playing }, { item, at -> opened += item to at }, StandardTestDispatcher(testScheduler),
    )

    @Test
    fun playOpensTheVideoOnceASourceIsFound() = runTest {
        val stream = stream(Resolver { VideoAvailability.ReadyToStream })
        stream.play(5_000) { movie }
        advanceUntilIdle()
        assertEquals(listOf<Pair<Playable, Long>>(movie to 5_000L), opened)
        assertFalse(stream.failed)
        assertFalse(stream.finding)
        assertEquals(1, stream.revision)
    }

    @Test
    fun playOpensWhatTheServerHas() = runTest {
        val stream = stream(Resolver { VideoAvailability.OnServer })
        stream.play(0) { movie }
        advanceUntilIdle()
        assertEquals(1, opened.size)
        assertFalse(stream.failed)
    }

    @Test
    fun nothingFoundShowsNotAvailable() = runTest {
        val stream = stream(Resolver { VideoAvailability.NotFound })
        assertNull(stream.badge(null))
        stream.play(0) { movie }
        advanceUntilIdle()
        assertTrue(opened.isEmpty())
        assertEquals(VideoAvailability.NotFound, stream.badge(null))
        assertEquals(VideoAvailability.ReadyToStream, stream.badge(VideoAvailability.ReadyToStream))
    }

    @Test
    fun aResolverThatThrowsCountsAsNothingFound() = runTest {
        val stream = stream(Resolver { throw IllegalStateException("offline") })
        stream.play(0) { movie }
        advanceUntilIdle()
        assertTrue(stream.failed)
        assertFalse(stream.finding)
    }

    @Test
    fun aSecondTapWhileFindingIsIgnored() = runTest {
        val resolver = Resolver { VideoAvailability.Downloaded }.apply { gate = CompletableDeferred() }
        val stream = stream(resolver)
        stream.play(0) { movie }
        runCurrent()
        assertTrue(stream.finding)
        stream.play(0) { movie }
        resolver.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, resolver.resolves)
        assertEquals(1, opened.size)
    }

    @Test
    fun refreshReadsWhereTheVideoStopped() = runTest {
        val stream = stream(Resolver { null })
        stream.refresh()
        assertNull(stream.resumeMs)
        library.saveProgress(id, PlaybackProgress(600_000, 6_000_000, played = false, updatedAtMs = 1))
        stream.refresh()
        assertEquals(600_000, stream.resumeMs)
        assertFalse(stream.hasVersions)
    }

    @Test
    fun playingFollowsThePlayersVideo() = runTest {
        val stream = stream(Resolver { null })
        assertFalse(stream.playing)
        playing = MediaId("local:other")
        assertFalse(stream.playing)
        playing = id
        assertTrue(stream.playing)
    }
}
