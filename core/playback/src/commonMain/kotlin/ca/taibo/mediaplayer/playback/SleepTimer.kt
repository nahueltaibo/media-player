package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** When the sleep timer pauses. */
sealed interface SleepOption {
    val label: String

    data class Minutes(val minutes: Int) : SleepOption {
        override val label get() = "$minutes min"
    }

    /** The end of the book chapter playing. */
    data object EndOfChapter : SleepOption {
        override val label get() = "End of chapter"
    }

    /** The end of the podcast episode playing, where it stops anyway. */
    data object EndOfEpisode : SleepOption {
        override val label get() = "End of episode"
    }

    companion object {
        val timed: List<SleepOption> = listOf(5, 10, 15, 30, 45, 60).map(::Minutes)

        /** What the timer offers for [state]: the timed options, and the end of a book's chapter or an episode. */
        fun choicesFor(state: PlayerState): List<SleepOption> = when {
            state.bookParts != null -> timed + EndOfChapter
            state.spoken -> timed + EndOfEpisode
            else -> timed
        }
    }
}

/** A set timer: its [option], and when a timed one pauses, by the timer's clock. */
data class SleepState(val option: SleepOption, val endsAtMs: Long? = null)

/**
 * Pauses playback later: after some minutes, at the end of the book chapter playing, or with the
 * episode. It pauses through the [player], and only while it plays, so a paused book never starts
 * again. It isn't kept across restarts.
 *
 * At the end of a chapter that ends with its part, the player pauses at the end of that item
 * itself; elsewhere the timer waits out the chapter's time at the playing speed and pauses then,
 * up to a second late.
 */
class SleepTimer(
    private val player: Player,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val log: (String) -> Unit = {},
    /** A book's chapters from the library, for when [set] is given none, as while the book loads. */
    private val chaptersOf: (MediaId) -> List<Chapter> = { emptyList() },
    /** Where [chaptersOf] reads the library. */
    private val io: CoroutineDispatcher = Dispatchers.Default,
) {
    private val _state = MutableStateFlow<SleepState?>(null)
    val state: StateFlow<SleepState?> = _state.asStateFlow()
    private var job: Job? = null
    private var pauseAtEndArmed = false

    /** Sets the timer to [option], replacing one already set. [chapters] are the playing book's, for [SleepOption.EndOfChapter]. */
    fun set(option: SleepOption, chapters: List<Chapter> = emptyList()) {
        cancel(quiet = true)
        val endsAt = (option as? SleepOption.Minutes)?.let { now() + it.minutes * 60_000L }
        _state.value = SleepState(option, endsAt)
        log("sleep timer set ${option.label}")
        job = scope.launch {
            when (option) {
                is SleepOption.Minutes -> {
                    delay(option.minutes * 60_000L)
                    pause(option)
                }
                SleepOption.EndOfChapter -> endOfChapter(chapters)
                // The episode stops at its end by itself: the timer only clears then.
                SleepOption.EndOfEpisode -> player.state.first { it.ended || !it.spoken }
            }
            disarm()
            _state.value = null
        }
    }

    fun cancel() = cancel(quiet = false)

    /** The time left on a timed option, by the timer's clock; null for the others or when none is set. */
    fun remainingMs(): Long? = _state.value?.endsAtMs?.let { (it - now()).coerceAtLeast(0) }

    private fun cancel(quiet: Boolean) {
        val was = _state.value
        job?.cancel()
        job = null
        disarm()
        _state.value = null
        if (!quiet && was != null) log("sleep timer cancelled")
    }

    private fun pause(option: SleepOption) {
        val s = player.state.value
        if (s.playing) {
            player.playPause()
            log("sleep timer paused (${option.label}) at ${s.bookPositionMs ?: s.positionMs}")
        }
    }

    private fun disarm() {
        if (pauseAtEndArmed) player.pauseAtEndOfItem(false)
        pauseAtEndArmed = false
    }

    /**
     * The chapters to wait out: those given, else the library's for the queued book, else one per
     * part, so End of chapter never clears itself for want of them.
     */
    private suspend fun chaptersFor(given: List<Chapter>): List<Chapter> {
        if (given.isNotEmpty()) return given
        val parts = player.state.value.bookParts ?: return emptyList()
        val stored = withContext(io) { runCatching { chaptersOf(parts.first().bookId) }.getOrDefault(emptyList()) }
        if (stored.isNotEmpty()) return stored
        var start = 0L
        return parts.map { part -> Chapter(part.title, start).also { start += part.durationMs ?: 0 } }
    }

    private suspend fun endOfChapter(given: List<Chapter>) {
        val chapters = chaptersFor(given)
        var target = -1
        // Where the last look found the player, to tell a seek from playing on.
        var lastPosition = 0L
        var lastAt = 0L
        while (true) {
            val s = player.state.value
            val timeline = s.bookTimeline(chapters) ?: return
            val position = s.bookPositionMs ?: return
            val at = timeline.chapterAt(position)
            if (at < 0) return
            val speed = s.speed.takeIf { it > 0f } ?: 1f
            // Just past the target's end by playing on still counts as its end; a seek past it doesn't.
            val playedOn = position - lastPosition <= ((now() - lastAt) * speed).toLong() + (SEEK_SLACK_MS * maxOf(1f, speed)).toLong()
            val justPast = at == target + 1 && position - timeline.chapterStart(at) < LATE_MS && playedOn
            if (target < 0 || at != target && !justPast) {
                disarm()
                target = at
            }
            lastPosition = position
            lastAt = now()
            val end = timeline.chapterEnd(target)
            if (position >= end - EARLY_MS) {
                pause(SleepOption.EndOfChapter)
                return
            }
            if (timeline.endsAtPartEnd(target) && end == timeline.partStart(s.index + 1)) {
                if (!pauseAtEndArmed) {
                    player.pauseAtEndOfItem(true)
                    pauseAtEndArmed = true
                    log("sleep timer pauses at the end of part ${s.index + 1} for chapter ${target + 1}")
                }
                val index = s.index
                // The player pauses itself at the end of the item, staying there or loaded paused at the next.
                val next = player.state.first { it.index != index || it.positionMs != s.positionMs || it.playing != s.playing }
                if (!next.playing && (next.index == index + 1 && next.positionMs < LATE_MS || next.index == index && endedPart(next))) {
                    pauseAtEndArmed = false
                    log("sleep timer paused (${SleepOption.EndOfChapter.label}) at ${next.bookPositionMs}")
                    return
                }
                continue
            }
            // In short slices, so a seek or a new speed is seen before the end goes by.
            delay(((end - position) / speed).toLong().coerceIn(MIN_WAIT_MS, SLICE_MS))
        }
    }

    // Paused at the end of the current part, as the player leaves it after pausing at its end.
    private fun endedPart(s: PlayerState): Boolean {
        val duration = s.durationMs ?: s.current?.item?.durationMs ?: return false
        return s.positionMs >= duration - LATE_MS
    }

    private companion object {
        /** Pausing this close before a chapter's end counts as at its end. */
        const val EARLY_MS = 250L

        /** A position this far into the next chapter is still the end of the one before. */
        const val LATE_MS = 1_500L

        const val MIN_WAIT_MS = 50L

        /** The longest the timer waits before looking at the player again. */
        const val SLICE_MS = 500L

        /** A jump this far beyond what playing would cover, at 1x, is a seek; faster speeds allow more. */
        const val SEEK_SLACK_MS = 1_000L
    }
}
