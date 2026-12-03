package ca.taibo.mediaplayer.desktop

import ca.taibo.mediaplayer.engine.ffi.AudioException
import ca.taibo.mediaplayer.engine.ffi.AudioOutput
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.playback.QueueSnapshot
import ca.taibo.mediaplayer.playback.RepeatMode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Drives the real audio device with short silent files; skipped where there's no device. */
class DesktopPlayerTest {
    private val files = mutableMapOf<MediaId, String>()

    private fun track(n: Int, ms: Int): Track {
        val rate = 8_000
        val samples = rate * ms / 1000
        val file = File.createTempFile("track$n", ".wav").apply { deleteOnExit() }
        val b = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(samples * 2)
        file.writeBytes(b.array())
        val t = Track(MediaId("local:track:$n"), "T$n", null, null, null, null)
        files[t.id] = file.path
        return t
    }

    private fun player(): DesktopPlayer? = try {
        DesktopPlayer(AudioOutput().apply { setVolume(0f) }) { files[it.id]?.let(AudioSource::File) }
    } catch (e: AudioException) {
        null
    }

    private fun waitFor(timeoutMs: Long = 4_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!check() && System.currentTimeMillis() < end) Thread.sleep(50)
    }

    @Test
    fun playsThroughTheQueueAndStopsAtTheEnd() {
        val player = player() ?: return
        player.playAll(listOf(track(1, 600), track(2, 600)))
        waitFor { player.state.value.index == 1 }
        assertEquals(1, player.state.value.index)
        waitFor { !player.state.value.playing }
        assertEquals(1, player.state.value.index)
        assertEquals(null, player.state.value.error)
    }

    @Test
    fun repeatAllWrapsAround() {
        val player = player() ?: return
        player.setRepeat(RepeatMode.All)
        player.playAll(listOf(track(3, 500), track(4, 500)))
        waitFor { player.state.value.index == 1 }
        waitFor { player.state.value.index == 0 }
        assertEquals(0, player.state.value.index)
        assertTrue(player.state.value.playing)
    }

    @Test
    fun aMissingFileShowsAnError() {
        val player = player() ?: return
        val ghost = Track(MediaId("local:track:gone"), "Gone", null, null, null, null)
        player.playAll(listOf(ghost))
        waitFor { player.state.value.error != null }
        assertTrue(player.state.value.error.orEmpty().isNotBlank())
    }

    @Test
    fun takesAHandedOverQueuePausedAtItsPosition() {
        val player = player() ?: return
        val tracks = listOf(track(5, 2_000), track(6, 2_000))
        player.take(QueueSnapshot(tracks, 1, 500, shuffle = false, repeat = RepeatMode.One, playing = true), play = false)
        waitFor { player.state.value.index == 1 && player.state.value.positionMs >= 400 }
        val state = player.state.value
        assertEquals(listOf("T5", "T6"), state.queue.map { it.item.title })
        assertEquals(1, state.index)
        assertEquals(RepeatMode.One, state.repeat)
        assertTrue(state.positionMs in 400..600)
        assertTrue(!state.playing)
    }

    @Test
    fun anEpisodeStopsAtItsEndAndSkipsWithinIt() {
        val player = player() ?: return
        val file = track(7, 3_000)
        val episode = PodcastEpisode(MediaId("pod:ep:7"), "Episode", MediaId("pod:1"))
        files[episode.id] = files.getValue(file.id)
        player.play(episode, 500, 1.5f)
        waitFor { player.state.value.playing }
        assertEquals(1f, player.state.value.speed)
        player.skip(-15_000)
        waitFor { player.state.value.positionMs < 400 }
        assertTrue(player.state.value.positionMs < 400)
        player.skip(30_000)
        waitFor { player.state.value.ended }
        val state = player.state.value
        assertTrue(state.ended && !state.playing)
        assertEquals(0, state.index)
        // Play after the end starts it again.
        player.playPause()
        waitFor { player.state.value.playing }
        assertTrue(player.state.value.playing && !player.state.value.ended)
    }

    @Test
    fun anOpusEpisodeSaysItsFormatIsntSupported() {
        val player = player() ?: return
        val opus = File("../engine/crates/mediaplayer-ffi/testdata/audio/tone.opus")
        val episode = PodcastEpisode(MediaId("pod:ep:opus"), "Opus", MediaId("pod:1"))
        files[episode.id] = opus.absolutePath
        player.play(episode, 0, 1f)
        waitFor { player.state.value.error != null }
        assertEquals("This episode's format isn't supported here", player.state.value.error)
    }

    @Test
    fun anM4aEpisodePlays() {
        val player = player() ?: return
        val m4a = File("../engine/crates/mediaplayer-ffi/testdata/audio/tone.m4a")
        val episode = PodcastEpisode(MediaId("pod:ep:m4a"), "M4A", MediaId("pod:1"))
        files[episode.id] = m4a.absolutePath
        player.play(episode, 0, 1f)
        waitFor { player.state.value.playing || player.state.value.error != null }
        assertEquals(null, player.state.value.error)
    }
}
