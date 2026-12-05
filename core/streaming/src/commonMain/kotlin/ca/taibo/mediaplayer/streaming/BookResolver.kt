package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.Finding
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.engine.SearchMode
import ca.taibo.mediaplayer.engine.StreamException
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentHit
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.library.AudioFile
import ca.taibo.mediaplayer.library.ChapterReader
import ca.taibo.mediaplayer.library.isPartFolder
import ca.taibo.mediaplayer.library.naturalOrder
import ca.taibo.mediaplayer.library.partTitleOf
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

/** Whether a catalog book has a copy to stream. */
sealed interface BookAvailability {
    /** Never looked for. */
    data object Unknown : BookAvailability

    /** Its parts stream from a torrent, or play from the cache. */
    data object Found : BookAvailability

    /** No torrent fits. [searchFailed] means the search failed or no torrent answered, which may pass soon. */
    data class NotFound(val searchFailed: Boolean) : BookAvailability
}

/**
 * Finds a torrent for an Open Library book and turns its files into the book's parts. Searches
 * for the author and title, then the title as an audiobook, and opens the best results a few at
 * a time. The first whose details arrive and that holds audio is the copy: in a pack of several
 * books, only the folder named after this one. Its files become `book_part` rows in natural order,
 * each with a length estimated from its size until the player measures it, and one chapter each.
 *
 * Moving to another torrent rewrites the parts and chapters; finding the same one again keeps
 * them, with any lengths the player measured. A book that is one file gets that file's own
 * chapters once it is cached, through [chapters].
 */
class BookResolver(
    private val library: MediaLibrary,
    private val streaming: Streaming,
    private val sources: SourceResolver,
    private val now: () -> Long,
    /** Reads an M4B's own chapters; null where the platform can't. */
    private val chapters: ChapterReader? = null,
    private val opening: CoroutineContext = Dispatchers.IO,
    private val log: (String) -> Unit = {},
) {
    private val lock = Mutex()

    /** What is known of [book]'s copy, without searching. */
    fun availability(book: MediaId): BookAvailability {
        if (library.children(book).isNotEmpty()) return BookAvailability.Found
        val finding = library.finding(book) ?: return BookAvailability.Unknown
        return if (finding.found) BookAvailability.Found else BookAvailability.NotFound(finding.searchFailed)
    }

    /**
     * Saves [book], an Open Library one, and finds its copy unless it has one. A miss is searched
     * again only after a while, unless [force], which also searches a book that has a copy: the
     * user's Try again. Blocks on the network.
     */
    suspend fun resolve(book: Book, force: Boolean = false): BookAvailability = lock.withLock {
        val workId = requireNotNull(CatalogIds.workId(book.id)) { "${book.id} isn't an Open Library book" }
        val stored = saveLocked(book)
        if (!force) {
            val known = availability(book.id)
            if (known == BookAvailability.Found) return@withLock known
            val finding = library.finding(book.id)
            if (known is BookAvailability.NotFound && finding != null && !due(finding)) return@withLock known
        }
        search(stored, workId)
    }

    /**
     * Reads catalog book part [part], now cached at [path]: its length replaces the one estimated
     * from its size, and the parts not yet measured take its bitrate. A book that is one file also
     * gets its chapters, as an M4B holds them, replacing the one fallback chapter; a book of several
     * parts keeps one chapter per part. Blocks on the file.
     */
    fun cached(part: MediaId, path: String) {
        val reader = chapters ?: return
        val stored = library.item(part) as? BookPart ?: return
        if (CatalogIds.workId(stored.bookId) == null) return
        val book = library.item(stored.bookId) as? Book ?: return
        val read = runCatching { reader.read(AudioFile("file://$path", path.substringAfterLast('/'), 0, 0)) }.getOrElse {
            log("${book.id}: couldn't read its cached file: ${it.message}")
            return
        }
        read.durationMs?.let { library.setPartDuration(part, it) }
        if (library.children(book.id).size != 1) return
        val length = read.durationMs ?: stored.durationMs ?: Long.MAX_VALUE
        val own = read.chapters.filter { it.startMs in 0 until length }.sortedBy { it.startMs }.distinctBy { it.startMs }
        if (own.size < 2) return
        // The file's start belongs to its first chapter, though that is marked a little later.
        val list = own.mapIndexed { i, c -> Chapter(c.title.trim().ifEmpty { "Chapter ${i + 1}" }, if (i == 0) 0 else c.startMs) }
        library.batch {
            val current = library.item(book.id) as? Book ?: return@batch
            library.upsert(current.copy(chapters = list), now())
        }
        log("${book.id}: ${list.size} chapters from its file")
    }

    /**
     * Writes [book]'s row from the catalog, keeping the chapters and length it already has, as
     * before keeping it offline. Books and search list it once it has parts.
     */
    suspend fun save(book: Book): Book = lock.withLock { saveLocked(book) }

    // One transaction, so a measured length or chapters written meanwhile aren't written over.
    private fun saveLocked(book: Book): Book {
        var merged = book
        library.batch {
            val existing = library.item(book.id) as? Book
            merged = existing?.copy(
                title = book.title,
                author = book.author ?: existing.author,
                artworkUrl = book.artworkUrl ?: existing.artworkUrl,
                overview = book.overview ?: existing.overview,
                year = book.year ?: existing.year,
            ) ?: book.copy(chapters = emptyList(), durationMs = null)
            library.upsert(merged, now())
        }
        return merged
    }

    private fun due(finding: Finding): Boolean =
        now() - finding.checkedAtMs > if (finding.searchFailed) RETRY_FAILED_MS else RETRY_MISSING_MS

    private suspend fun search(book: Book, workId: String): BookAvailability {
        // Searched by the main title only where a release named that way may be the book.
        val title = if (titleMatchers(book.title).size > 1) mainTitle(book.title) else book.title
        val queries = listOfNotNull(book.author?.let { "$it $title" }, "$title audiobook").distinct()
        val answers = queries.map { q -> blocking { runCatching { streaming.search(q, SearchMode.Books) }.getOrNull() } }
        val hits = answers.filterNotNull().takeIf { it.isNotEmpty() }?.let(::interleave)
        val ranked = candidates(hits.orEmpty(), book.title)
        log("${book.id}: ${hits?.size ?: "no"} results, ${ranked.size} titled like the book")
        // Torrents already added belong to whoever added them; the rest this search tried go when it ends.
        // Hashes are compared lowercase: the engine and search results may differ in case.
        val before = blocking { runCatching { streaming.torrents().map { it.lowercase() }.toSet() }.getOrDefault(emptySet()) }
        val tried = mutableSetOf<String>()
        var kept: String? = null
        try {
            var unreachable = 0
            var opens = 0
            for (batch in ranked.take(MAX_TRIES).chunked(PARALLEL_OPENS)) {
                batch.mapNotNullTo(tried) { it.infoHash?.lowercase() }
                val opened = coroutineScope { batch.map { c -> async { open(c.link)?.also { tried += it.infoHash.lowercase() } } }.awaitAll() }
                for ((i, candidate) in batch.withIndex()) {
                    opens++
                    val info = opened[i]
                    if (info == null) {
                        unreachable++
                        continue
                    }
                    val files = bookFiles(info.files, book.title, info.name)
                    if (files.isEmpty()) {
                        log("${book.id}: ${info.name} holds no audio for the book")
                        continue
                    }
                    // Kept from here, though writing it fails: its parts may already point at it.
                    kept = info.infoHash.lowercase()
                    write(book, workId, info, files, candidate.title)
                    log("${book.id}: streaming ${files.size} parts from ${info.name}")
                    return BookAvailability.Found
                }
            }
            // A failed search, or torrents that never answered, may work soon; no fit won't.
            val failed = hits == null || (opens > 0 && unreachable == opens)
            library.saveFinding(book.id, Finding(found = false, infoHash = null, checkedAtMs = now(), searchFailed = failed))
            return BookAvailability.NotFound(failed)
        } finally {
            // Also when cancelled or failed midway. A timed-out open may have left its torrent
            // behind, so every candidate's known hash goes too.
            withContext(NonCancellable) { (tried - before - setOfNotNull(kept)).forEach(::drop) }
        }
    }

    private suspend fun open(link: String): TorrentInfo? = blocking {
        try {
            sources.open(link, OPEN_TIMEOUT_SECS)
        } catch (_: StreamException) {
            null
        }
    }

    // Without a dispatcher, as in tests, the call runs inline.
    private suspend fun <T> blocking(block: suspend () -> T): T =
        if (opening[ContinuationInterceptor] == null) block() else withContext(opening) { block() }

    /** Removes a torrent tried and not used, unless something streams from it. */
    private fun drop(infoHash: String) {
        if (library.hasTorrentSources(infoHash)) return
        runCatching { streaming.remove(infoHash) }
        library.forgetTorrent(infoHash)
    }

    private fun write(book: Book, workId: String, info: TorrentInfo, files: List<TorrentFileInfo>, release: String) {
        val at = now()
        val existing = library.children(book.id).filterIsInstance<BookPart>()
        val same = library.finding(book.id)?.takeIf { it.found }?.infoHash == info.infoHash &&
            existing.size == files.size &&
            existing.all { p -> library.sources(p.id).any { (it.source as? MediaSource.TorrentFile)?.infoHash == info.infoHash } }
        library.batch {
            library.saveFinding(book.id, Finding(true, info.infoHash, at))
            // The same copy keeps its parts, with the lengths the player measured, and its chapters.
            if (same) return@batch
            existing.forEach { library.remove(it.id) }
            val kbps = bitrateOf(release)
            val titles = partTitles(files.map { it.path })
            val parts = files.mapIndexed { i, f ->
                BookPart(
                    CatalogIds.part(workId, i), titles[i], book.id, book.title, book.author, i,
                    estimateMs(f.sizeBytes, kbps), book.artworkUrl,
                )
            }
            library.upsert(book.copy(chapters = fallbackChapters(parts), durationMs = parts.sumOf { it.durationMs ?: 0 }), at)
            parts.zip(files).forEach { (part, file) ->
                library.upsert(part, at)
                library.addSource(part.id, StoredSource(MediaSource.TorrentFile(info.infoHash, file.index), file.sizeBytes, false, at))
            }
        }
    }

    companion object {
        private const val MAX_TRIES = 6
        private const val PARALLEL_OPENS = 3
        private const val MAX_CANDIDATES = 12

        /** A torrent with peers sends its details in seconds; waiting longer rarely helps. */
        private const val OPEN_TIMEOUT_SECS = 30
        private const val RETRY_MISSING_MS = 24L * 60 * 60 * 1000
        private const val RETRY_FAILED_MS = 10L * 60 * 1000

        /** LibriVox's usual rate, for a release that names none. */
        const val DEFAULT_KBPS = 64
        private val KBPS = Regex("""(?i)(\d{2,3})\s*k(?:bps|b/s|bit)""")
        private val STOP_WORDS = setOf("a", "an", "the", "and", "of", "in", "on", "to", "for")

        private val APOSTROPHES = Regex("['’`]")

        // "Philosopher's" and "Philosophers" are one word, as releases spell it either way.
        private fun words(text: String) = text.lowercase().replace(APOSTROPHES, "").replace("&", " and ")
            .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.toSet()

        /** The title without its subtitle: "Emma: A Novel" is "Emma". */
        fun mainTitle(title: String): String = title.substringBefore(':').trim().ifEmpty { title }

        /** Subtitle words that say what kind of book it is, not which one. */
        private val GENERIC_SUBTITLE = setOf(
            "novel", "novella", "memoir", "story", "stories", "tale", "tales", "romance", "thriller", "mystery",
            "biography", "autobiography", "history", "play", "poem", "poems", "true", "unabridged",
        )

        private fun significant(text: String): Set<String> = words(text).let { all -> (all - STOP_WORDS).ifEmpty { all } }

        /**
         * The word sets a release must hold to be this book, strictest first: the whole title's,
         * without little words like "and". Releases often leave out a subtitle, so the main title
         * alone follows, but only where that can't name another book: when the subtitle only says
         * what kind of book it is ("A Novel", "A Memoir"), or the main title has three significant
         * words or more. "The Hunger Games: Mockingjay" or "Star Wars: Thrawn" never match by their
         * main title, and "2001: A Space Odyssey" needs all of its words.
         */
        fun titleMatchers(title: String): List<Set<String>> {
            val full = significant(title)
            val main = mainTitle(title)
            if (main == title.trim()) return listOf(full)
            val subtitle = words(title.substringAfter(':')) - STOP_WORDS
            val mainWords = significant(main)
            val relaxed = subtitle.all { it in GENERIC_SUBTITLE } || (mainWords - STOP_WORDS).size >= 3
            return if (relaxed && mainWords != full) listOf(full, mainWords) else listOf(full)
        }

        /**
         * Several searches' results as one list in the engine's order: each search's first, then
         * each one's second and so on, so one search's weak results don't push out another's best.
         */
        fun interleave(answers: List<List<TorrentHit>>): List<TorrentHit> =
            (0 until (answers.maxOfOrNull { it.size } ?: 0)).flatMap { i -> answers.mapNotNull { it.getOrNull(i) } }.distinctBy { it.link }

        /** Results titled like the book, live ones first, in the engine's order otherwise. */
        fun candidates(hits: List<TorrentHit>, title: String): List<TorrentHit> {
            val titled = titleMatchers(title).asSequence()
                .map { wanted -> hits.filter { words(it.title).containsAll(wanted) } }
                .firstOrNull { it.isNotEmpty() }.orEmpty()
            val (alive, dead) = titled.partition { (it.seeders ?: 0) > 0 || it.webSeed }
            return (alive + dead).take(MAX_CANDIDATES)
        }

        /**
         * Part titles from the files' names. Where two would read the same, as `Track 01` in each
         * disc's folder, each names its folder too: `Disc One · Track 01`.
         */
        fun partTitles(paths: List<String>): List<String> {
            val titles = paths.map { partTitleOf(it.substringAfterLast('/')) }
            if (titles.toSet().size == titles.size) return titles
            return paths.zip(titles) { path, t -> path.substringBeforeLast('/', "").substringAfterLast('/').let { if (it.isEmpty()) t else "$it · $t" } }
        }

        /** The release's bitrate, as "64kbps" names it, else [DEFAULT_KBPS]. */
        fun bitrateOf(release: String): Int =
            KBPS.find(release)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 16..320 } ?: DEFAULT_KBPS

        /** How long [sizeBytes] of audio at [kbps] plays: an estimate until the player measures it, never under a second. */
        fun estimateMs(sizeBytes: Long, kbps: Int): Long = ca.taibo.mediaplayer.db.estimateMs(sizeBytes, kbps)

        /** One chapter per part, at its start across the book, named after it. */
        fun fallbackChapters(parts: List<BookPart>): List<Chapter> {
            var start = 0L
            return parts.map { p -> Chapter(p.title, start).also { start += maxOf(1L, p.durationMs ?: 0) } }
        }

        /** The folder holding a file's book: its own, or the one above a part folder such as `CD 2`. */
        private fun bookDir(path: String): String {
            val dir = path.substringBeforeLast('/', "")
            return if (isPartFolder(dir.substringAfterLast('/'))) dir.substringBeforeLast('/', "") else dir
        }

        private val NUMBER_WORDS = listOf(
            "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
            "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen", "twenty",
        ).withIndex().associate { (i, w) -> w to (i + 1).toString() }
        private val WORD = Regex("\\p{L}+")

        private val SIDE = Regex("""(?i)side\s*[-_.]?\s*[a-z0-9]""")

        /** A folder holding one part of a book: `CD 1`, `Disc One`, `Part Two`, `Side A`, or the torrent's top. */
        private fun discLike(folder: String) =
            folder.isEmpty() || isPartFolder(folder) || isPartFolder(sortKey(folder)) || SIDE.matches(folder.trim())

        /** A path to sort by: number words as digits, so `Disc Three` comes before `Disc Ten`. */
        private fun sortKey(path: String) = WORD.replace(path) { NUMBER_WORDS[it.value.lowercase()] ?: it.value }

        /**
         * The book's audio files in playing order. A torrent of one book gives them all; in a pack,
         * every file under the folder whose name holds the title, with the fewest other words:
         * "Pride and Prejudice" over "Pride and Prejudice and Zombies", its `Disc One` and `Disc
         * Two` alike. A torrent whose folders don't name the book counts when its [name] does and
         * its folders are only discs or parts, as one book split up; a pack of `Book 1`, `Book 2`
         * doesn't. Empty when there is no audio, or nothing names the book.
         */
        fun bookFiles(files: List<TorrentFileInfo>, title: String, name: String = ""): List<TorrentFileInfo> {
            val audio = files.filter { it.audio }
            if (audio.isEmpty()) return emptyList()
            val chosen = if (audio.map { bookDir(it.path) }.toSet().size == 1) {
                audio
            } else {
                val matchers = titleMatchers(title)
                // The folder naming the book, as its path, and how many other words its name has.
                fun match(file: TorrentFileInfo, wanted: Set<String>): Pair<String, Int>? {
                    val folders = file.path.split('/').dropLast(1)
                    return folders.indices
                        .filter { words(folders[it]).containsAll(wanted) }
                        .map { i -> folders.take(i + 1).joinToString("/") to words(folders[i]).count { it !in wanted && it !in STOP_WORDS } }
                        .minByOrNull { it.second }
                }
                val scored = matchers.asSequence()
                    .map { wanted -> audio.mapNotNull { f -> match(f, wanted)?.let { f to it } } }
                    .firstOrNull { it.isNotEmpty() }
                val best = scored?.minOf { it.second.second }
                // One book split up: its files' folders are discs or parts, under one folder or none.
                val discsOnly = audio.map { f -> f.path.split('/').dropLast(1).filterNot(::discLike) }.toSet().size == 1
                when {
                    // Two folders as well named are two books: the one with more files is the whole one.
                    scored != null -> scored.filter { it.second.second == best }.groupBy { it.second.first }.values.maxBy { it.size }.map { it.first }
                    discsOnly && matchers.any { words(name).containsAll(it) } -> audio
                    else -> return emptyList()
                }
            }
            return chosen.sortedWith(compareBy(naturalOrder) { sortKey(it.path) })
        }
    }
}
