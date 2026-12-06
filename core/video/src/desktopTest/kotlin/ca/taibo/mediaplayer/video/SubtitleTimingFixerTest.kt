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
    fun progressRisesToTheEndOverTheVideosLength() = runTest {
        val seen = mutableListOf<Float>()
        val fixer = fixer(FakeAudio(seconds = 600), FakeTrack(late), mutableListOf(), StandardTestDispatcher(testScheduler))
        // A 20-minute video: half of it decoded is half the bar, short of the check.
        fixer.fix(MediaId("movie"), "/subs/a.srt", durationMs = 1_200_000) { seen += it }
        assertEquals(seen.sorted(), seen)
        assertTrue(seen.any { it in 0.45f..0.5f })
        assertTrue(seen.none { it in 0.5f..0.94f })
        assertEquals(1f, seen.last())
    }

    @Test
    fun aDecoderThatWritesAsideFillsHalfTheBarFirst() = runTest {
        val seen = mutableListOf<Float>()
        val aside = SpeechAudio { _, _, sink ->
            (1..600).forEach { sink.decoded(it.toDouble()) }
            sink.format(16_000, 1)
            val second = ByteArray(32_000)
            repeat(600) { sink.pcm(second, second.size) }
            true
        }
        val fixer = fixer(aside, FakeTrack(late), mutableListOf(), StandardTestDispatcher(testScheduler))
        fixer.fix(MediaId("movie"), "/subs/a.srt", durationMs = 600_000) { seen += it }
        assertEquals(seen.sorted(), seen)
        assertTrue(seen.any { it in 0.45f..0.48f })
        assertTrue(seen.any { it in 0.7f..0.75f })
        assertEquals(1f, seen.last())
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

class SubtitleSyncerTest {
    private val late = SubtitleSync(SubtitleTiming.Fixable, 2.5, 1.0, 0.1, 0.6, 12.0)

    @Test
    fun aSyncRunsOnceShowsTheFixedFileAndIsKept() = runTest {
        val audio = FakeAudio()
        val d = StandardTestDispatcher(testScheduler)
        val fixer = SubtitleTimingFixer(
            audio, locate = { "/videos/${it.value}.mkv" }, newTrack = { rate, _ -> FakeTrack(late).also { it.rate = rate } },
            retime = { _, _, _, _ -> }, io = d,
        )
        val records = MemoryTimingRecords()
        val reloaded = mutableListOf<String>()
        val syncer = SubtitleSyncer(fixer, records, this, reload = { _, path -> reloaded += path })
        syncer.sync(MediaId("movie"), "/subs/a.srt", 600_000)
        assertEquals(false, syncer.status.value?.done, "${syncer.status.value}")
        // Asked again while it runs, it doesn't start over.
        syncer.sync(MediaId("movie"), "/subs/a.srt", 600_000)
        testScheduler.advanceUntilIdle()
        val done = syncer.status.value!!
        assertTrue(done.done && done.fits, "$done")
        assertEquals(listOf("/subs/a.srt"), reloaded)
        assertEquals(true, records.get("/subs/a.srt")?.fixed)
        // A second time only shows what the first found.
        syncer.dismiss()
        assertNull(syncer.status.value)
        syncer.sync(MediaId("movie"), "/subs/a.srt", 600_000)
        testScheduler.advanceUntilIdle()
        assertEquals(1, audio.asked.size)
        assertEquals(listOf("/subs/a.srt"), reloaded)
        assertTrue(syncer.status.value!!.fits, "${syncer.status.value}")
    }

    @Test
    fun aMismatchIsReportedAndNotReloaded() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val fixer = SubtitleTimingFixer(
            FakeAudio(), locate = { "/videos/${it.value}.mkv" },
            newTrack = { rate, _ -> FakeTrack(late.copy(timing = SubtitleTiming.NoMatch)).also { it.rate = rate } },
            retime = { _, _, _, _ -> error("not fixable") }, io = d,
        )
        val reloaded = mutableListOf<String>()
        val syncer = SubtitleSyncer(fixer, MemoryTimingRecords(), this, reload = { _, path -> reloaded += path })
        syncer.sync(MediaId("movie"), "/subs/a.srt", null)
        testScheduler.advanceUntilIdle()
        val done = syncer.status.value!!
        assertTrue(done.done && !done.fits, "$done")
        assertEquals(SubtitleTiming.NoMatch, done.fix?.timing)
        assertTrue(reloaded.isEmpty())
    }

    @Test
    fun stoppingClearsTheStatus() = runTest {
        val d = StandardTestDispatcher(testScheduler)
        val fixer = SubtitleTimingFixer(
            FakeAudio(), locate = { "/videos/${it.value}.mkv" }, newTrack = { rate, _ -> FakeTrack(late).also { it.rate = rate } },
            retime = { _, _, _, _ -> }, io = d,
        )
        val syncer = SubtitleSyncer(fixer, MemoryTimingRecords(), this, reload = { _, _ -> })
        syncer.sync(MediaId("movie"), "/subs/a.srt", null)
        syncer.stop()
        testScheduler.advanceUntilIdle()
        assertNull(syncer.status.value)
    }

    @Test
    fun onlySrtFilesSync() {
        assertTrue(syncable("/subs/a.en.SRT"))
        assertEquals(false, syncable("/subs/a.vtt"))
        assertEquals(false, syncable(null))
    }
}

class FileTimingRecordsTest {
    @Test
    fun aRecordHoldsUntilTheFileChanges() {
        val dir = java.nio.file.Files.createTempDirectory("records").toFile()
        try {
            val subtitle = java.io.File(dir, "a.srt").apply { writeText("1\n00:00:01,000 --> 00:00:02,000\nHi\n") }
            val records = FileTimingRecords(java.io.File(dir, "timing.properties"))
            val fix = TimingFix(SubtitleTiming.Fixable, fixed = true, offsetSeconds = -1.25, scale = 25 / 23.976)
            records.put(subtitle.path, fix)
            assertEquals(fix, FileTimingRecords(java.io.File(dir, "timing.properties")).get(subtitle.path))
            subtitle.appendText("\n2\n00:00:03,000 --> 00:00:04,000\nBye\n")
            assertNull(records.get(subtitle.path))
            assertNull(records.get(java.io.File(dir, "other.srt").path))
        } finally {
            dir.deleteRecursively()
        }
    }
}
