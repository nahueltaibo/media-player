package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.SpeechTrack
import ca.taibo.mediaplayer.engine.SubtitleSync
import ca.taibo.mediaplayer.engine.SubtitleTiming
import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A track that answers [answer] for every file and counts the audio it was fed. */
private class FakeTrack(val answer: SubtitleSync) : SpeechTrack {
    var bytes = 0
    var rate = 0

    override fun push(pcm: ByteArray, size: Int) {
        bytes += size
    }

    override val seconds: Double get() = bytes / 2.0 / rate

    override fun check(path: String): SubtitleSync = if (path.endsWith("bad.srt")) throw CatalogException("bad") else answer
}

/** Audio of [seconds] at 16 kHz mono, counting how often it was decoded and what was asked. */
private class FakeAudio(val seconds: Int = 600, val works: Boolean = true) : SpeechAudio {
    val asked = mutableListOf<Pair<String, Long>>()

    override fun decode(location: String, lengthMs: Long, sink: PcmSink): Boolean {
        asked += location to lengthMs
        if (!works) return false
        sink.format(16_000, 1)
        val second = ByteArray(32_000)
        repeat(seconds) { sink.pcm(second, second.size) }
        return true
    }
}

class SubtitleTimingFixerTest {
    private val late = SubtitleSync(SubtitleTiming.Fixable, 2.5, 1.0, 0.1, 0.6, 12.0)

    private fun fixer(audio: SpeechAudio, track: FakeTrack, retimed: MutableList<Triple<String, Double, Double>>, scope: TestDispatcher) =
        SubtitleTimingFixer(
            audio,
            locate = { id -> if (id.value == "stream") "http://127.0.0.1:1/s/x" else "/videos/${id.value}.mkv" },
            newTrack = { rate, _ -> track.also { it.rate = rate } },
            retime = { source, dest, scale, offset -> assertEquals(source, dest); retimed += Triple(dest, scale, offset) },
            io = scope,
        )

    @Test
    fun aFixableSubtitleIsRetimedAndTheSpeechKept() = runTest {
        val audio = FakeAudio()
        val retimed = mutableListOf<Triple<String, Double, Double>>()
        val fixer = fixer(audio, FakeTrack(late), retimed, StandardTestDispatcher(testScheduler))
        val fix = fixer.fix(MediaId("movie"), "/subs/a.srt")
        assertEquals(TimingFix(SubtitleTiming.Fixable, fixed = true, offsetSeconds = 2.5, scale = 1.0), fix)
        assertEquals(listOf(Triple("/subs/a.srt", 1.0, 2.5)), retimed)
        fixer.fix(MediaId("movie"), "/subs/b.srt")
        assertEquals(listOf("/videos/movie.mkv" to SubtitleTimingFixer.FILE_MS), audio.asked)
    }

    @Test
    fun aStreamDecodesLessAndAnInSyncFileIsLeftAlone() = runTest {
        val audio = FakeAudio()
        val retimed = mutableListOf<Triple<String, Double, Double>>()
        val fixer = fixer(audio, FakeTrack(late.copy(timing = SubtitleTiming.InSync)), retimed, StandardTestDispatcher(testScheduler))
        assertEquals(false, fixer.fix(MediaId("stream"), "/subs/a.srt")?.fixed)
        assertTrue(retimed.isEmpty())
        assertEquals(SubtitleTimingFixer.STREAM_MS, audio.asked.single().second)
    }

    @Test
    fun noAudioOrABadFileGivesNoAnswer() = runTest {
        val retimed = mutableListOf<Triple<String, Double, Double>>()
        val d = StandardTestDispatcher(testScheduler)
        assertNull(fixer(FakeAudio(works = false), FakeTrack(late), retimed, d).fix(MediaId("movie"), "/subs/a.srt"))
        assertNull(fixer(FakeAudio(seconds = 30), FakeTrack(late), retimed, d).fix(MediaId("movie"), "/subs/a.srt"))
        assertNull(fixer(FakeAudio(), FakeTrack(late), retimed, d).fix(MediaId("movie"), "/subs/bad.srt"))
        assertTrue(retimed.isEmpty())
    }

    @Test
    fun messagesSayWhatHappened() {
        assertEquals("Its timing matches the video.", timingMessage(TimingFix(SubtitleTiming.InSync, false, 0.1, 1.0)))
        assertEquals("Its timing was off by 2.5 s; it's fixed now.", timingMessage(TimingFix(SubtitleTiming.Fixable, true, -2.54, 1.0)))
        assertEquals(
            "Its timing was off (made for another frame rate); it's fixed now.",
            timingMessage(TimingFix(SubtitleTiming.Fixable, true, 1.0, 25 / 23.976)),
        )
        assertEquals("Its timing doesn't match this video; try another one.", timingMessage(TimingFix(SubtitleTiming.NoMatch, false, 0.0, 1.0)))
        assertEquals(
            "It was made for another cut of the film and drifts partway through; try another one.",
            timingMessage(TimingFix(SubtitleTiming.OtherCut, false, 4.0, 1.0)),
        )
        assertNull(timingMessage(null))
        assertNull(timingMessage(TimingFix(SubtitleTiming.TooFewLines, false, 0.0, 1.0)))
    }
}
