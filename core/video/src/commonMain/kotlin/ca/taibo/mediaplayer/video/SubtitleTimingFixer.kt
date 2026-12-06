package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.engine.SpeechTrack
import ca.taibo.mediaplayer.engine.SubtitleSync
import ca.taibo.mediaplayer.engine.SubtitleTiming
import ca.taibo.mediaplayer.engine.retimeSubtitle
import ca.taibo.mediaplayer.engine.speechTrack
import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Where decoded audio goes: [format] once, then [pcm] with interleaved signed 16-bit little-endian samples. */
interface PcmSink {
    fun format(sampleRate: Int, channels: Int)

    /** The first [size] bytes of [bytes]; the array may be reused after the call. */
    fun pcm(bytes: ByteArray, size: Int)

    /**
     * How many seconds of audio are decoded so far, for a decoder that writes them elsewhere before
     * passing them on. False asks it to stop, and then it returns false.
     */
    fun decoded(seconds: Double): Boolean = true
}

/** Decodes a video's audio on this platform: mpv on the desktop, MediaCodec on Android. */
fun interface SpeechAudio {
    /**
     * Decodes the first audio track of [location], a file path or a loopback stream URL, from its
     * start for at most [lengthMs], into [sink]. False when it can't decode it. Blocks.
     */
    fun decode(location: String, lengthMs: Long, sink: PcmSink): Boolean
}

/** What checking a subtitle's timing found and did. */
data class TimingFix(
    /** The verdict before any fix. */
    val timing: SubtitleTiming,
    /** True when the file was re-timed, by [offsetSeconds] and [scale]. */
    val fixed: Boolean,
    val offsetSeconds: Double,
    /** 1 unless the subtitle was made for another frame rate. */
    val scale: Double,
)

/**
 * Checks a subtitle's timing against the video's speech and fixes the file when it is off by a
 * constant shift or a frame-rate mistake. The speech comes from the whole of a file, so a subtitle
 * for another cut shows up wherever it drifts, or the first [STREAM_MS] of a stream (which still
 * has to download). It's decoded once per video and kept.
 */
class SubtitleTimingFixer(
    private val audio: SpeechAudio,
    /** Where the video plays from: a path or a loopback stream URL. */
    private val locate: (MediaId) -> String?,
    private val newTrack: (sampleRate: Int, channels: Int) -> SpeechTrack = { rate, channels -> speechTrack(rate, channels) },
    private val retime: (source: String, dest: String, scale: Double, offsetSeconds: Double) -> Unit = ::retimeSubtitle,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit = {},
) {
    private val lock = Mutex()
    private var cached: Pair<MediaId, SpeechTrack>? = null

    /**
     * Checks the subtitle at [path] for [id] and re-times the file in place when it is fixable.
     * Null when the video's audio couldn't be decoded or the file couldn't be read. [progress] hears
     * how far it is, from 0 to 1, out of [durationMs] (the video's length, when known).
     */
    suspend fun fix(id: MediaId, path: String, durationMs: Long? = null, progress: (Float) -> Unit = {}): TimingFix? = lock.withLock {
        val job = currentCoroutineContext()[Job]
        withContext(io) {
            val track = speechOf(id, durationMs, job, progress) ?: return@withContext null
            progress(CHECKING)
            val sync = runCatching { track.check(path) }.getOrElse {
                log("Couldn't check $path: ${it.message}")
                return@withContext null
            }
            log("Timing of $path: $sync after ${track.seconds.toInt()} s of audio")
            val fixed = sync.timing == SubtitleTiming.Fixable && runCatching { retime(path, path, sync.scale, sync.offsetSeconds) }
                .onFailure { log("Couldn't re-time $path: ${it.message}") }.isSuccess
            progress(1f)
            TimingFix(sync.timing, fixed, sync.offsetSeconds, sync.scale)
        }
    }

    private fun speechOf(id: MediaId, durationMs: Long?, job: Job?, progress: (Float) -> Unit): SpeechTrack? {
        cached?.takeIf { it.first == id }?.let { return it.second }
        val location = runCatching { locate(id) }.getOrNull() ?: return null
        val stream = location.startsWith("http://") || location.startsWith("https://")
        val lengthMs = if (stream) STREAM_MS else FILE_MS
        // Decoding is most of the work, so it fills the bar up to the check.
        val expected = minOf(lengthMs, durationMs?.takeIf { it > 0 } ?: lengthMs) / 1000.0
        var shown = 0f
        // A decoder that writes the audio aside first (mpv) reports that as the first half; reading
        // it into the speech detector takes about as long.
        var aside = false
        fun report(seconds: Double, reading: Boolean) {
            val done = (seconds / expected).toFloat().coerceIn(0f, 1f)
            val p = CHECKING * when {
                !aside -> done
                reading -> 0.5f + done / 2
                else -> done / 2
            }
            if (p >= shown + STEP) {
                shown = p
                progress(p)
            }
        }
        var track: SpeechTrack? = null
        var bytesPerSecond = 0.0
        var received = 0L
        val ok = runCatching {
            audio.decode(
                location, lengthMs,
                object : PcmSink {
                    override fun format(sampleRate: Int, channels: Int) {
                        track = newTrack(sampleRate, channels)
                        bytesPerSecond = 2.0 * sampleRate * channels
                    }

                    override fun pcm(bytes: ByteArray, size: Int) {
                        // A sync stopped, as when the video closed, stops decoding too.
                        if (job?.isActive == false) throw CancellationException("Stopped")
                        track?.push(bytes, size)
                        received += size
                        if (bytesPerSecond > 0) report(received / bytesPerSecond, reading = true)
                    }

                    override fun decoded(seconds: Double): Boolean {
                        aside = true
                        report(seconds, reading = false)
                        return job?.isActive != false
                    }
                },
            )
        }.onFailure { log("Couldn't decode the audio: ${it.message}") }.getOrDefault(false)
        val heard = track?.takeIf { ok && it.seconds >= MIN_SECONDS } ?: return null
        cached = id to heard
        return heard
    }

    /** Forgets the kept speech, as when the video closes. */
    suspend fun forget() = lock.withLock { cached = null }

    companion object {
        /** All of a file: longer than any film. A two-hour film decodes in under a minute. */
        const val FILE_MS = 6 * 3600_000L

        /** Ten minutes of a stream: enough for most films, without downloading far ahead. */
        const val STREAM_MS = 10 * 60_000L

        /** Less audio than this can't tell anything. */
        const val MIN_SECONDS = 60.0

        /** Where the bar stands once decoding is done and the check runs. */
        const val CHECKING = 0.95f

        // Progress is passed on in steps, not for every block of samples.
        private const val STEP = 0.01f
    }
}

/** A sentence for what [fix] found, after "<Language> added." */
fun timingMessage(fix: TimingFix?): String? = when {
    fix == null -> null
    fix.timing == SubtitleTiming.InSync -> "Its timing matches the video."
    fix.timing == SubtitleTiming.Fixable && fix.fixed -> "Its timing was off" + describe(fix) + "; it's fixed now."
    fix.timing == SubtitleTiming.NoMatch -> "Its timing doesn't match this video; try another one."
    fix.timing == SubtitleTiming.OtherCut -> "It was made for another cut of the film and drifts partway through; try another one."
    else -> null
}

private fun describe(fix: TimingFix): String {
    val parts = mutableListOf<String>()
    if (fix.scale != 1.0) parts += " (made for another frame rate)"
    val seconds = kotlin.math.abs(fix.offsetSeconds)
    if (fix.scale == 1.0 && seconds >= 0.05) {
        val text = ((seconds * 10).toLong() / 10.0).toString().removeSuffix(".0")
        parts += " by $text s"
    }
    return parts.joinToString("")
}
