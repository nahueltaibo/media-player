package ca.taibo.mediaplayer.engine

import ca.taibo.mediaplayer.engine.ffi.AudioException
import ca.taibo.mediaplayer.engine.ffi.AudioOutput
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Plays through the real audio device. CI machines have none, so there it checks the refusal. */
class AudioOutputTest {
    private fun wav(seconds: Int): File {
        val rate = 8_000
        val samples = rate * seconds
        val file = File.createTempFile("tone", ".wav").apply { deleteOnExit() }
        val data = java.nio.ByteBuffer.allocate(44 + samples * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVE".toByteArray())
        data.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        data.put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { data.putShort((sin(2 * PI * 440 * it / rate) * 3000).toInt().toShort()) }
        file.writeBytes(data.array())
        return file
    }

    @Test
    fun playsSeeksAndReportsTheLength() {
        val output = try {
            AudioOutput()
        } catch (e: AudioException) {
            assertTrue(e.message.orEmpty().isNotBlank())
            return
        }
        output.setVolume(0f)
        output.load(wav(3).path, 0u)
        assertEquals(3_000uL, output.status().durationMs)
        output.play()
        Thread.sleep(600)
        val playing = output.status()
        assertTrue(playing.playing && playing.positionMs > 200u, playing.toString())
        output.seek(2_500u)
        Thread.sleep(1_000)
        assertTrue(output.status().finished)
    }

    @Test
    fun unreadableFilesAreRefused() {
        val output = try { AudioOutput() } catch (e: AudioException) { return }
        assertFailsWith<AudioException> { output.load("does-not-exist.mp3", 0u) }
    }
}
