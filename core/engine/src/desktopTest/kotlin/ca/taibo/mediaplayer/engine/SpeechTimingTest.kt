package ca.taibo.mediaplayer.engine

import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SpeechTimingTest {
    private val dir = Files.createTempDirectory("timing").toFile()

    /** Thirty lines, one every 7 s, each 2-4 s long. */
    private val lines = (0 until 60).map { i -> (5.0 + i * 7.0) to (5.0 + i * 7.0 + 2.0 + (i % 3)) }

    private fun srt(name: String, shift: Double): File = File(dir, name).apply {
        writeText(
            lines.mapIndexed { i, (a, b) -> "${i + 1}\n${time(a - shift)} --> ${time(b - shift)}\nLine $i\n" }.joinToString("\n"),
        )
    }

    private fun time(s: Double): String {
        val ms = (s * 1000).toLong()
        return "%02d:%02d:%02d,%03d".format(ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
    }

    /** 16 kHz mono: a voice-band tone with a syllable rhythm during each line, quiet hum between. */
    private fun speech(): SpeechTrack {
        val track = speechTrack(16_000, 1)
        val seconds = 440
        val pcm = ByteArray(16_000 * 2)
        for (sec in 0 until seconds) {
            for (i in 0 until 16_000) {
                val t = sec + i / 16_000.0
                val talking = lines.any { (a, b) -> t in a..b }
                val v = if (talking) 0.3 * (0.5 + 0.5 * sin(2 * PI * 4 * t)) * sin(2 * PI * 800 * t) else 0.01 * sin(2 * PI * 60 * t)
                val s = (v * 32767).toInt()
                pcm[2 * i] = s.toByte()
                pcm[2 * i + 1] = (s shr 8).toByte()
            }
            track.push(pcm)
        }
        return track
    }

    @Test
    fun aShiftedSubtitleIsFoundAndFixed() {
        val track = speech()
        assertEquals(440.0, track.seconds, 0.1)
        assertEquals(SubtitleTiming.InSync, track.check(srt("good.srt", 0.0).path).timing)
        val late = srt("late.srt", 3.5)
        val found = track.check(late.path)
        assertEquals(SubtitleTiming.Fixable, found.timing)
        assertEquals(3.5, found.offsetSeconds, 0.1)
        assertEquals(1.0, found.scale)
        retimeSubtitle(late.path, late.path, found.scale, found.offsetSeconds)
        assertEquals(SubtitleTiming.InSync, track.check(late.path).timing)
    }

    @Test
    fun badFilesFailWithAMessage() {
        val track = speechTrack(16_000, 1)
        assertFailsWith<CatalogException> { track.check(File(dir, "missing.srt").path) }
        val junk = File(dir, "junk.srt").apply { writeText("not a subtitle") }
        assertFailsWith<CatalogException> { retimeSubtitle(junk.path, junk.path, 1.0, 1.0) }
        assertTrue(track.seconds == 0.0)
    }
}
