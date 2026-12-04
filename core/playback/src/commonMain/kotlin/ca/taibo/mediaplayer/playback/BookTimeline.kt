package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.Chapter

/** A place in one part of a book: [part] indexes the parts, [offsetMs] is inside it. */
data class PartPosition(val part: Int, val offsetMs: Long)

/**
 * A book's parts laid end to end. Positions across the whole book map to a part and an offset in
 * it and back, and [chapters] (positions across the book, in order) are found by position.
 */
class BookTimeline(val partDurations: List<Long>, val chapters: List<Chapter>) {
    private val starts: List<Long> = partDurations.runningFold(0L) { sum, d -> sum + d.coerceAtLeast(0) }

    val durationMs: Long get() = starts.last()

    /** Where [part] starts in the book. */
    fun partStart(part: Int): Long = starts[part.coerceIn(0, partDurations.size)]

    /** The part and offset for [bookMs], clamped to the book. The end of a part is the start of the next. */
    fun locate(bookMs: Long): PartPosition {
        if (partDurations.isEmpty()) return PartPosition(0, 0)
        val ms = bookMs.coerceIn(0, durationMs)
        val part = (partDurations.indices.lastOrNull { starts[it] <= ms && (ms < starts[it + 1] || it == partDurations.lastIndex) }) ?: 0
        return PartPosition(part, ms - starts[part])
    }

    /** The book position of [offsetMs] into [part]. */
    fun bookPosition(part: Int, offsetMs: Long): Long = partStart(part) + offsetMs.coerceAtLeast(0)

    /** The index of the chapter playing at [bookMs], or -1 when there are no chapters. */
    fun chapterAt(bookMs: Long): Int {
        if (chapters.isEmpty()) return -1
        return chapters.indexOfLast { it.startMs <= bookMs }.coerceAtLeast(0)
    }

    /** Where chapter [index] starts in the book. */
    fun chapterStart(index: Int): Long = chapters[index].startMs

    /** Where chapter [index] ends in the book: where the next starts, or the book's end for the last. */
    fun chapterEnd(index: Int): Long = maxOf(chapterStart(index), chapters.getOrNull(index + 1)?.startMs ?: durationMs)

    /** Whether chapter [index] ends where a part ends, so the player can pause at that part's end. */
    fun endsAtPartEnd(index: Int): Boolean = chapterEnd(index) in starts.drop(1)
}
