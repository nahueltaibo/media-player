package ca.taibo.mediaplayer.engine

/** What a timing check concluded about a subtitle. */
enum class SubtitleTiming {
    /** In sync already. */
    InSync,

    /** In sync once moved by [SubtitleSync.offsetSeconds] and scaled by [SubtitleSync.scale]. */
    Fixable,

    /** Doesn't match this video, or not enough of its audio was heard to tell. */
    NoMatch,

    /** Fits part of the video but not the rest: made for another cut, so no single shift fixes it. */
    OtherCut,

    /** Too few lines of dialogue to judge. */
    TooFewLines,
}

/**
 * How a subtitle lines up with a video's speech: video time = subtitle time × [scale] +
 * [offsetSeconds]. [scale] is 1 unless the subtitle was made for another frame rate, such as 25
 * against 23.976 fps. The scores run from −1 to 1; [confidence] of 6 or more is certain.
 */
data class SubtitleSync(
    val timing: SubtitleTiming,
    val offsetSeconds: Double,
    val scale: Double,
    val scoreAsIs: Double,
    val scoreFixed: Double,
    val confidence: Double,
)

/**
 * A video's speech, built from its decoded audio, to check subtitle timing against. Feed it
 * interleaved signed 16-bit little-endian samples in order. Calls block; use a background thread.
 */
interface SpeechTrack {
    /** Adds the first [size] bytes of [pcm]. */
    fun push(pcm: ByteArray, size: Int = pcm.size)

    /** Seconds of audio heard so far. */
    val seconds: Double

    /** Checks the subtitle file at [path]. Throws [CatalogException] when it can't be read. */
    fun check(path: String): SubtitleSync
}

/**
 * A speech track for audio at [sampleRate] Hz with [channels] channels, whose first sample is
 * [startSeconds] into the video. Fails like [loadStreamingEngine].
 */
expect fun speechTrack(sampleRate: Int, channels: Int, startSeconds: Double = 0.0): SpeechTrack

/**
 * Writes the subtitle at [source] to [dest] as SRT with every time t moved to t × [scale] +
 * [offsetSeconds]. Throws [CatalogException] when it can't.
 */
expect fun retimeSubtitle(source: String, dest: String, scale: Double, offsetSeconds: Double)
