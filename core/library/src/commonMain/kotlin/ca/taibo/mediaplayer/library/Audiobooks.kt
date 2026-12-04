package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.model.Chapter

/**
 * A book found in a listen folder. [path] is its directory below the picked folder, empty for the
 * picked folder itself, and [file] is set when the book is one loose file. [files] are its parts
 * in playing order.
 */
internal data class BookGroup(val path: List<String>, val files: List<AudioFile>, val file: String? = null) {
    /** What the book's id hashes: its directory, or its file. */
    fun key(folder: String): String = file ?: (listOf(folder) + path).joinToString("/")
}

/**
 * Groups a listen folder's audio files into books:
 * - Files in the same directory form one book, in natural order (`1, 2, 10`).
 * - A directory whose subdirectories are all part folders (`CD 1`, `Disc 2`, `Part 3`) is one book
 *   of its own files, then those folders' files, folder by folder.
 * - Loose files in the picked folder are one book each when it also holds other books' folders.
 *
 * So picking a book's own folder gives one book, and picking a library gives one book per book folder.
 */
internal fun groupBooks(files: List<AudioFile>): List<BookGroup> {
    val byDir = files.groupBy { it.folders }
    // Every directory that holds audio somewhere below it, by its parent.
    val dirs = byDir.keys.flatMap { path -> (0..path.size).map { path.take(it) } }.toSet()
    val subdirs = dirs.filter { it.isNotEmpty() }.groupBy { it.dropLast(1) }
    val books = mutableListOf<BookGroup>()

    fun sorted(list: List<AudioFile>) = list.sortedWith(compareBy(naturalOrder) { it.name })

    fun under(path: List<String>): List<AudioFile> =
        sorted(byDir[path].orEmpty()) + subdirs[path].orEmpty().sortedWith(compareBy(naturalOrder) { it.last() }).flatMap(::under)

    fun visit(path: List<String>) {
        val children = subdirs[path].orEmpty()
        val own = sorted(byDir[path].orEmpty())
        when {
            children.isNotEmpty() && children.all { isPartFolder(it.last()) } -> books += BookGroup(path, under(path))
            path.isEmpty() && children.isNotEmpty() -> {
                own.forEach { books += BookGroup(path, listOf(it), file = it.uri) }
                children.forEach(::visit)
            }
            else -> {
                if (own.isNotEmpty()) books += BookGroup(path, own)
                children.forEach(::visit)
            }
        }
    }
    if (files.isNotEmpty()) visit(emptyList())
    return books
}

private val PART_FOLDER = Regex("""(cd|disc|disk|part)\s*[-_.]?\s*\d+""", RegexOption.IGNORE_CASE)

/** `CD 1`, `Disc 2`, `disk03`, `Part 3`: a folder holding one part of a book, scanned or streamed. */
fun isPartFolder(name: String) = PART_FOLDER.matches(name.trim())

/**
 * Compares names with their digit runs as numbers, ignoring case, so `2` comes before `10`. Orders
 * a book's files, on the device or in a torrent.
 */
val naturalOrder: Comparator<String> = Comparator { a, b ->
    val x = chunks(a)
    val y = chunks(b)
    for (i in 0 until minOf(x.size, y.size)) {
        val p = x[i]
        val q = y[i]
        val c = if (p.first().isDigit() && q.first().isDigit()) {
            val pn = p.trimStart('0')
            val qn = q.trimStart('0')
            if (pn.length != qn.length) pn.length - qn.length else pn.compareTo(qn)
        } else {
            p.lowercase().compareTo(q.lowercase())
        }
        if (c != 0) return@Comparator c
    }
    x.size - y.size
}

private val CHUNK = Regex("""\d+|\D+""")

private fun chunks(s: String) = CHUNK.findAll(s).map { it.value }.toList()

private val RELEASE_TAG = Regex(
    """\s*[\[({][^\])}]*[\])}]|\s*\b(unabridged|abridged|audiobook|m4b|mp3|\d+\s*kbps)\b""",
    RegexOption.IGNORE_CASE,
)

/** A directory or file name as a title: release tags such as `[MP3 64kbps]` or `(Unabridged)` go. */
internal fun bookTitleOf(name: String): String {
    val cleaned = name.replace('_', ' ').replace(RELEASE_TAG, "").trim().trimEnd('-', '.', ',').trim()
    return cleaned.ifEmpty { name.trim() }
}

private val LEADING_NUMBER = Regex("""^\d+\s*[-_.)]*\s*""")

/** A part's file name as a chapter title, without its extension and leading number: `01 - Intro.mp3` is `Intro`. */
fun partTitleOf(fileName: String): String {
    val stem = fileName.substringBeforeLast('.').replace('_', ' ').trim()
    return stem.replace(LEADING_NUMBER, "").trim().ifEmpty { stem }
}

/** One part as the chapter list needs it: its length, its own chapters from 0, and its name. */
internal data class PartChapters(val durationMs: Long, val chapters: List<Chapter>, val title: String)

/**
 * The book's chapters as positions across all its parts: each part's are offset by the earlier
 * parts' lengths, and each part's first chapter starts with it. A part with none is one chapter
 * named [PartChapters.title]. Two chapters at the same position keep the first.
 */
internal fun bookChapters(parts: List<PartChapters>): List<Chapter> {
    val out = mutableListOf<Chapter>()
    var offset = 0L
    for (part in parts) {
        val own = part.chapters.filter { it.startMs in 0 until part.durationMs.coerceAtLeast(1) }.sortedBy { it.startMs }
        // The part's start belongs to its first chapter, though that is marked a little later.
        val chapters = own.mapIndexed { i, c -> if (i == 0) c.copy(startMs = 0) else c }.ifEmpty { listOf(Chapter(part.title, 0)) }
        chapters.forEach { c ->
            val start = offset + c.startMs
            if (out.none { it.startMs == start }) out += Chapter(c.title.trim().ifEmpty { part.title }, start)
        }
        offset += part.durationMs
    }
    return out
}
