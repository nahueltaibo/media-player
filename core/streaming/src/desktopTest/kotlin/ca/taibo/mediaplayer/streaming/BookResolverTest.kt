package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.SearchMode
import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentHit
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.library.AudioFile
import ca.taibo.mediaplayer.library.ChapterReader
import ca.taibo.mediaplayer.library.FileChapters
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.MediaSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BookResolverTest {
    private val library = openMediaLibrary(null)
    private val engine = FakeStreaming()
    private var clock = 1_000L
    private val sources = SourceResolver(library, engine, FakeFiles(), { clock })
    private val resolver = BookResolver(library, engine, sources, { clock }, opening = EmptyCoroutineContext)
    private val pride = Book(
        CatalogIds.book("OL66554W"), "Pride and Prejudice", "Jane Austen",
        artworkUrl = "https://covers/pride.jpg", overview = "Elizabeth meets Darcy.", year = 1813,
    )

    private fun audio(index: Int, path: String, size: Long = 480_000) = TorrentFileInfo(index, path, size, audio = true, video = false)

    private fun torrent(hash: String, title: String, vararg files: TorrentFileInfo, seeders: Int = 10): TorrentHit {
        engine.torrentsByLink["magnet:$hash"] = TorrentInfo(hash, title, files.toList())
        return TorrentHit(title, "magnet:$hash", hash, null, seeders, false, 0)
    }

    private fun parts() = library.children(pride.id).filterIsInstance<BookPart>()

    @Test
    fun aSingleFolderBookBecomesPartsWithEstimatedLengthsAndAChapterEach() = runBlocking {
        engine.hits = listOf(
            torrent(
                "aa", "Jane Austen - Pride and Prejudice [MP3 64kbps]",
                audio(0, "Pride and Prejudice/10 - Chapter Ten.mp3"),
                audio(1, "Pride and Prejudice/02 - Chapter Two.mp3"),
                audio(2, "Pride and Prejudice/01 - Chapter One.mp3"),
                TorrentFileInfo(3, "Pride and Prejudice/cover.jpg", 1_000, audio = false, video = false),
            ),
        )
        assertEquals(BookAvailability.Found, resolver.resolve(pride))

        val parts = parts()
        assertEquals(listOf("Chapter One", "Chapter Two", "Chapter Ten"), parts.map { it.title })
        assertEquals(listOf(CatalogIds.part("OL66554W", 0), CatalogIds.part("OL66554W", 1), CatalogIds.part("OL66554W", 2)), parts.map { it.id })
        // 480 000 bytes at 64 kbps is a minute.
        assertEquals(listOf(60_000L, 60_000L, 60_000L), parts.map { it.durationMs })
        assertEquals(MediaSource.TorrentFile("aa", 2), library.sources(parts[0].id).single().source)
        val book = library.item(pride.id) as Book
        assertEquals(listOf(Chapter("Chapter One", 0), Chapter("Chapter Two", 60_000), Chapter("Chapter Ten", 120_000)), book.chapters)
        assertEquals(180_000L, book.durationMs)
        assertEquals(1813, book.year)
        assertEquals("Elizabeth meets Darcy.", book.overview)
        assertEquals(listOf(pride.id), library.books().first().map { it.book.id })
        assertEquals(listOf("Jane Austen Pride and Prejudice", "Pride and Prejudice audiobook"), engine.queries)
        assertEquals(listOf(SearchMode.Books, SearchMode.Books), engine.modes)
        assertEquals(BookAvailability.Found, resolver.availability(pride.id))
    }

    @Test
    fun aSeriesPackGivesOnlyTheBooksOwnFolder() = runBlocking {
        engine.hits = listOf(
            torrent(
                "pack", "Jane Austen - Complete Collection (Pride and Prejudice, Emma)",
                audio(0, "Jane Austen Collection/Emma/01.mp3"),
                audio(1, "Jane Austen Collection/Pride and Prejudice/CD 2/01.mp3"),
                audio(2, "Jane Austen Collection/Pride and Prejudice/CD 1/02.mp3"),
                audio(3, "Jane Austen Collection/Pride and Prejudice/CD 1/01.mp3"),
                audio(4, "Jane Austen Collection/Pride and Prejudice and Zombies/01.mp3"),
            ),
        )
        resolver.resolve(pride)
        assertEquals(listOf(3, 2, 1), parts().map { (library.sources(it.id).single().source as MediaSource.TorrentFile).fileIndex })
    }

    @Test
    fun aTorrentWithNoAudioIsPassedOver() = runBlocking {
        engine.hits = listOf(
            torrent("ebook", "Pride and Prejudice (epub, mobi)", TorrentFileInfo(0, "Pride and Prejudice.epub", 900_000, audio = false, video = false)),
            torrent("good", "Pride and Prejudice Unabridged", audio(0, "Pride and Prejudice.m4b", 9_600_000)),
        )
        assertEquals(BookAvailability.Found, resolver.resolve(pride))
        assertEquals(listOf("Pride and Prejudice"), parts().map { it.title })
        assertTrue("ebook" !in engine.added, "an unfit torrent is removed")
    }

    @Test
    fun noCopyIsNotFoundAndWaitsBeforeSearchingAgainUnlessForced() = runBlocking {
        engine.hits = listOf(torrent("other", "Emma (Unabridged)", audio(0, "Emma.mp3")))
        assertEquals(BookAvailability.NotFound(searchFailed = false), resolver.resolve(pride))
        assertEquals(BookAvailability.NotFound(searchFailed = false), resolver.availability(pride.id))
        assertTrue(library.books().first().isEmpty(), "a book without parts stays out of Books")
        val searches = engine.searches

        clock += 60 * 60_000L
        assertEquals(BookAvailability.NotFound(searchFailed = false), resolver.resolve(pride))
        assertEquals(searches, engine.searches, "a miss waits a day")

        engine.hits = listOf(torrent("aa", "Pride and Prejudice", audio(0, "01.mp3")))
        assertEquals(BookAvailability.Found, resolver.resolve(pride, force = true))
    }

    @Test
    fun aFailedSearchSaysSo() = runBlocking {
        engine.searchFails = true
        assertEquals(BookAvailability.NotFound(searchFailed = true), resolver.resolve(pride))
    }

    @Test
    fun movingToATorrentWithFewerFilesRewritesThePartsAndChapters() = runBlocking {
        engine.hits = listOf(
            torrent("three", "Pride and Prejudice", audio(0, "P/01.mp3"), audio(1, "P/02.mp3"), audio(2, "P/03.mp3")),
        )
        resolver.resolve(pride)
        assertEquals(3, parts().size)

        engine.hits = listOf(torrent("two", "Pride and Prejudice [M4B 32kbps]", audio(0, "P/Part 1.m4b"), audio(1, "P/Part 2.m4b")))
        assertEquals(BookAvailability.Found, resolver.resolve(pride, force = true))
        val parts = parts()
        assertEquals(2, parts.size)
        assertTrue(parts.all { p -> library.sources(p.id).all { (it.source as MediaSource.TorrentFile).infoHash == "two" } })
        assertEquals(null, library.item(CatalogIds.part("OL66554W", 2)), "no stale part is left")
        val book = library.item(pride.id) as Book
        assertEquals(listOf(0L, 120_000L), book.chapters.map { it.startMs })
        assertEquals(240_000L, book.durationMs)
    }

    @Test
    fun measuredLengthsMoveTheChaptersAndSurviveAReResolve() = runBlocking {
        engine.hits = listOf(
            torrent("three", "Pride and Prejudice", audio(0, "P/01 One.mp3"), audio(1, "P/02 Two.mp3"), audio(2, "P/03 Three.mp3")),
        )
        resolver.resolve(pride)
        val first = parts()[0].id
        assertTrue(library.setPartDuration(first, 75_000))
        assertFalse(library.setPartDuration(first, 75_000), "nothing changed")
        val measured = library.item(pride.id) as Book
        // The other parts take the 51 kbps the first turned out to have: 480 000 bytes play 75 294 ms.
        assertEquals(listOf(Chapter("One", 0), Chapter("Two", 75_000), Chapter("Three", 150_294)), measured.chapters)
        assertEquals(225_588L, measured.durationMs)

        // A rescan-style write of the part keeps the measured length, and the same torrent found again keeps it all.
        library.upsert(parts()[0].copy(durationMs = 60_000), clock)
        resolver.resolve(pride, force = true)
        assertEquals(listOf(75_000L, 75_294L, 75_294L), parts().map { it.durationMs })
        val again = library.item(pride.id) as Book
        assertEquals(measured.chapters, again.chapters)
        assertEquals(again.chapters.size, again.chapters.map { it.startMs }.toSet().size, "chapter starts stay unique")
    }

    @Test
    fun aMeasuredPartCorrectsTheGuessOfThePartsNotYetMeasured() = runBlocking {
        // Named without a bitrate, so guessed at 64 kbps; the copy is 192 kbps, a third as long.
        engine.hits = listOf(
            torrent(
                "p192", "Pride and Prejudice",
                audio(0, "P/01 One.mp3", 1_440_000), audio(1, "P/02 Two.mp3", 2_880_000), audio(2, "P/03 Three.mp3", 1_440_000),
            ),
        )
        resolver.resolve(pride)
        assertEquals(listOf(180_000L, 360_000L, 180_000L), parts().map { it.durationMs })

        val (one, two, three) = parts().map { it.id }
        assertTrue(library.setPartDuration(three, 61_000))
        assertEquals(listOf(60_952L, 121_904L, 61_000L), parts().map { it.durationMs }, "189 kbps, rounded, is guessed for the rest")
        assertTrue(library.setPartDuration(one, 59_500))
        assertEquals(listOf(59_500L, 118_762L, 61_000L), parts().map { it.durationMs }, "a measured part keeps its own length")
        assertEquals(239_262L, (library.item(pride.id) as Book).durationMs)
        assertFalse(library.setPartDuration(two, 118_762), "nothing changed")
        assertEquals(listOf(0L, 59_500L, 178_262L), (library.item(pride.id) as Book).chapters.map { it.startMs })
    }

    @Test
    fun aCachedPartOfABookInManyFilesIsMeasured() = runBlocking {
        val reader = object : ChapterReader {
            override fun read(file: AudioFile) = FileChapters(20_000, listOf(Chapter("Inside", 5_000), Chapter("Later", 10_000)))
        }
        val measuring = BookResolver(library, engine, sources, { clock }, reader, opening = EmptyCoroutineContext)
        engine.hits = listOf(torrent("two", "Pride and Prejudice", audio(0, "P/01 One.mp3"), audio(1, "P/02 Two.mp3")))
        measuring.resolve(pride)
        val first = parts()[0].id

        measuring.cached(first, "/cache/one.mp3")
        assertEquals(listOf(20_000L, 20_000L), parts().map { it.durationMs })
        assertEquals(listOf(Chapter("One", 0), Chapter("Two", 20_000)), (library.item(pride.id) as Book).chapters, "one chapter per part stays")
    }

    @Test
    fun aLocalPartKeepsItsScannedLength() {
        val book = Book(ca.taibo.mediaplayer.model.MediaId("local:book:1"), "Emma", "Jane Austen")
        val part = BookPart(ca.taibo.mediaplayer.model.MediaId("local:part:1"), "Emma", book.id, book.title, book.author, 0, 60_000)
        library.upsert(book, 1)
        library.upsert(part, 1)
        assertFalse(library.setPartDuration(part.id, 61_000))
        library.upsert(part.copy(durationMs = 62_000), 2)
        assertEquals(62_000L, (library.item(part.id) as BookPart).durationMs, "a rescan's length wins for local parts")
    }

    @Test
    fun aCachedM4bGetsItsOwnChapters() = runBlocking {
        val read = mutableListOf<String>()
        val reader = object : ChapterReader {
            override fun read(file: AudioFile): FileChapters {
                read += file.uri
                return FileChapters(3_600_000, listOf(Chapter("Opening", 1_200), Chapter("", 1_800_000), Chapter("Late", 9_000_000)))
            }
        }
        val withChapters = BookResolver(library, engine, sources, { clock }, reader, opening = EmptyCoroutineContext)
        engine.hits = listOf(torrent("m4b", "Pride and Prejudice [M4B]", audio(0, "Pride and Prejudice.m4b", 9_600_000)))
        withChapters.resolve(pride)
        val part = parts().single()

        withChapters.cached(part.id, "/cache/ol_part_OL66554W_0.m4b")
        assertEquals(listOf("file:///cache/ol_part_OL66554W_0.m4b"), read)
        val book = library.item(pride.id) as Book
        assertEquals(listOf(Chapter("Opening", 0), Chapter("Chapter 2", 1_800_000)), book.chapters)
        assertEquals(3_600_000L, (library.item(part.id) as BookPart).durationMs)
        assertEquals(3_600_000L, book.durationMs)
    }

    @Test
    fun aBookSplitIntoDiscFoldersKeepsEveryDiscInOrderWithTheirNames() {
        val files = listOf(
            audio(0, "Pride and Prejudice/Disc Two/Track 01.mp3"),
            audio(1, "Pride and Prejudice/Disc One/Track 02.mp3"),
            audio(2, "Pride and Prejudice/Disc Three/Track 01.mp3"),
            audio(3, "Pride and Prejudice/Disc One/Track 01.mp3"),
            audio(4, "Pride and Prejudice/Disc Two/Track 02.mp3"),
        )
        val book = BookResolver.bookFiles(files, "Pride and Prejudice")
        assertEquals(listOf(3, 1, 0, 4, 2), book.map { it.index })
        assertEquals(
            listOf("Disc One · Track 01", "Disc One · Track 02", "Disc Two · Track 01", "Disc Two · Track 02", "Disc Three · Track 01"),
            BookResolver.partTitles(book.map { it.path }),
        )
        assertEquals(listOf("Intro", "Chapter 1"), BookResolver.partTitles(listOf("B/CD 1/01 Intro.mp3", "B/CD 2/02 Chapter 1.mp3")))
    }

    @Test
    fun aPackWithoutFoldersNamedForTheBookCountsWhenItsNameDoes() {
        val files = listOf(audio(0, "Side A/01.mp3"), audio(1, "Side B/01.mp3"))
        assertEquals(listOf(0, 1), BookResolver.bookFiles(files, "Pride and Prejudice", "Pride and Prejudice (1995 radio)").map { it.index })
        assertTrue(BookResolver.bookFiles(files, "Pride and Prejudice", "Emma").isEmpty())
    }

    @Test
    fun titlesMatchWithoutApostrophesOrAGenericSubtitle() {
        val hits = listOf(
            TorrentHit("J.K. Rowling - Harry Potter and the Philosophers Stone [MP3]", "a", null, null, 5, false, 0),
            TorrentHit("Jane Austen - Emma (Unabridged) M4B", "b", null, null, 5, false, 0),
        )
        assertEquals(listOf("a"), BookResolver.candidates(hits, "Harry Potter and the Philosopher's Stone").map { it.link })
        assertEquals(listOf("b"), BookResolver.candidates(hits, "Emma: A Novel").map { it.link })
    }

    @Test
    fun aSeriesSubtitleIsNeverDropped() {
        fun hit(title: String) = TorrentHit(title, title, null, null, 5, false, 0)
        val games = listOf(hit("Suzanne Collins - The Hunger Games (Book 1) MP3"))
        assertTrue(BookResolver.candidates(games, "The Hunger Games: Mockingjay").isEmpty())
        val mockingjay = hit("Suzanne Collins - The Hunger Games 3 - Mockingjay M4B")
        assertEquals(listOf(mockingjay), BookResolver.candidates(games + mockingjay, "The Hunger Games: Mockingjay"))
        assertTrue(BookResolver.candidates(listOf(hit("Star Wars - Lost Stars MP3")), "Star Wars: Thrawn").isEmpty())
        assertTrue(BookResolver.candidates(listOf(hit("2001 Nights MP3")), "2001: A Space Odyssey").isEmpty())
        // Three words of main title name one book, so its subtitle may go.
        val long = hit("Harry Potter and the Philosophers Stone MP3")
        assertEquals(listOf(long), BookResolver.candidates(listOf(long), "Harry Potter and the Philosopher's Stone: Book 1"))
        // Where a release has the whole title, the main title alone isn't asked for.
        val whole = hit("Emma A Novel MP3")
        assertEquals(listOf(whole), BookResolver.candidates(listOf(hit("Emma MP3"), whole), "Emma: A Novel"))
    }

    @Test
    fun aPackOfSeveralBooksInNumberedFoldersIsntOneBook() {
        val files = listOf(audio(0, "Book 1/01.mp3"), audio(1, "Book 2/01.mp3"), audio(2, "Book 3/01.mp3"))
        assertTrue(BookResolver.bookFiles(files, "Pride and Prejudice", "Jane Austen Complete (Pride and Prejudice, Emma, Persuasion)").isEmpty())
        val nested = listOf(audio(0, "Book 1/CD 1/01.mp3"), audio(1, "Book 1/CD 2/01.mp3"), audio(2, "Book 2/CD 1/01.mp3"))
        assertTrue(BookResolver.bookFiles(nested, "Pride and Prejudice", "Jane Austen Complete (Pride and Prejudice, Emma)").isEmpty())
        val oneBook = listOf(audio(0, "Recording/Disc One/01.mp3"), audio(1, "Recording/Disc Two/01.mp3"))
        assertEquals(2, BookResolver.bookFiles(oneBook, "Pride and Prejudice", "Pride and Prejudice").size)
        val discs = listOf(audio(0, "Disc One/01.mp3"), audio(1, "CD 2/01.mp3"))
        assertEquals(2, BookResolver.bookFiles(discs, "Pride and Prejudice", "Pride and Prejudice").size)
    }

    @Test
    fun theChosenTorrentStaysWhateverTheCaseOfItsHash() = runBlocking {
        engine.torrentsByLink["magnet:up"] = TorrentInfo("ABCDEF", "Pride and Prejudice", listOf(audio(0, "01.mp3")))
        engine.hits = listOf(TorrentHit("Pride and Prejudice MP3", "magnet:up", "abcdef", null, 5, false, 0))
        assertEquals(BookAvailability.Found, resolver.resolve(pride))
        assertEquals(setOf("ABCDEF"), engine.added.keys)
    }

    @Test
    fun theSecondSearchsBestIsTriedBeforeTheFirstsWeakest() = runBlocking {
        val weak = (1..6).map { torrent("w$it", "Pride and Prejudice notes $it", TorrentFileInfo(0, "notes.pdf", 10, audio = false, video = false)) }
        val best = torrent("best", "Pride and Prejudice [M4B]", audio(0, "Pride and Prejudice.m4b"))
        engine.byQuery["Jane Austen Pride and Prejudice"] = weak
        engine.byQuery["Pride and Prejudice audiobook"] = listOf(best)
        assertEquals(BookAvailability.Found, resolver.resolve(pride))
        assertEquals(setOf("best"), engine.added.keys, "the tried torrents that didn't fit are gone")
    }

    @Test
    fun torrentsOpenedByASearchThatFailsMidwayAreRemovedButNotTheUsers() = runBlocking {
        val users = torrent("users", "Pride and Prejudice (music)", TorrentFileInfo(0, "x.pdf", 10, audio = false, video = false))
        engine.open("magnet:users", 1)
        engine.hits = listOf(
            users,
            torrent("first", "Pride and Prejudice notes", TorrentFileInfo(0, "x.pdf", 10, audio = false, video = false)),
            torrent("second", "Pride and Prejudice MP3", audio(0, "01.mp3")),
        )
        engine.onOpen = { if (it == "magnet:second") throw kotlin.coroutines.cancellation.CancellationException("left the page") }
        assertFailsWith<kotlin.coroutines.cancellation.CancellationException> { resolver.resolve(pride) }
        assertEquals(setOf("users"), engine.added.keys)
        assertTrue(parts().isEmpty())

        engine.onOpen = { if (it == "magnet:second") error("engine failed") }
        assertFailsWith<IllegalStateException> { resolver.resolve(pride, force = true) }
        assertEquals(setOf("users"), engine.added.keys)
    }

    @Test
    fun releaseTitlesNameTheirBitrate() {
        assertEquals(64, BookResolver.bitrateOf("Book [MP3 64kbps]"))
        assertEquals(128, BookResolver.bitrateOf("Book 128 Kbps"))
        assertEquals(32, BookResolver.bitrateOf("Book (32kbit)"))
        assertEquals(BookResolver.DEFAULT_KBPS, BookResolver.bitrateOf("Book"))
        assertEquals(BookResolver.DEFAULT_KBPS, BookResolver.bitrateOf("Book 999kbps"))
    }
}
