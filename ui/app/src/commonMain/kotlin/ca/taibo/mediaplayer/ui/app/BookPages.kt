package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoStories
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.db.BookRow
import ca.taibo.mediaplayer.db.OfflineKey
import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.engine.BookDetail
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.SleepOption
import ca.taibo.mediaplayer.playback.SleepState
import ca.taibo.mediaplayer.playback.SleepTimer
import ca.taibo.mediaplayer.playback.runtime
import ca.taibo.mediaplayer.playback.timeLeft
import ca.taibo.mediaplayer.streaming.BookAvailability
import ca.taibo.mediaplayer.streaming.BookBrowse
import ca.taibo.mediaplayer.streaming.CatalogIds
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.focusRing
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.SelectMark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How many books fit across [width]: three on a phone, more as the window grows. */
internal fun bookColumns(width: Dp): Int = (width / BOOK_TILE_MIN).toInt().coerceAtLeast(3)

private val BOOK_TILE_MIN = 150.dp

/** The Books grid, [columns] across: cover, title, author and how far each was listened. */
internal fun LazyListScope.booksGrid(books: List<BookRow>, services: AppServices, navigator: Navigator, columns: Int) {
    if (books.isEmpty()) return
    item { SectionTitle("Books") }
    items(books.distinctBy { it.book.id }.chunked(columns), key = { row -> "books-" + row.first().book.id.value }) { row ->
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Space.screen, vertical = Space.s),
            horizontalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            row.forEach { r ->
                Box(Modifier.weight(1f)) { BookTile(r, services, navigator) { navigator.open(Route.Book(r.book.id, r.book.title)) } }
            }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun BookTile(row: BookRow, services: AppServices, navigator: Navigator, onClick: () -> Unit) {
    val c = AppTheme.colors
    val book = row.book
    val menu = rememberMenuState()
    val selected = LocalSelection.current.mark(book.id)
    Column(Modifier.fillMaxWidth().selectableClicks(book, onClick, menu::show)) {
        ItemMenu(book, menu, services, navigator, played = row.progress?.played == true)
        Box {
            Artwork(
                book.artworkUrl, Modifier.fillMaxWidth().aspectRatio(1f), RoundedCornerShape(8.dp),
                fallback = null, placeholder = Icons.Filled.AutoStories,
            )
            if (selected != null) SelectMark(selected, Modifier.align(Alignment.TopEnd).padding(Space.xs))
            val fraction = bookFraction(row.progress, book.durationMs)
            if (row.progress?.played == true) {
                Icon(
                    Icons.Filled.CheckCircle, contentDescription = "Finished", tint = c.accent,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(Space.xs).size(24.dp).clip(CircleShape).background(c.bg),
                )
            } else if (fraction != null) {
                Box(
                    Modifier.align(Alignment.BottomEnd).padding(Space.xs).size(28.dp).clip(CircleShape).background(c.bg),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        progress = { fraction }, modifier = Modifier.size(22.dp), color = c.accent, trackColor = c.line, strokeWidth = 3.dp,
                    )
                }
            }
        }
        Text(
            book.title, style = AppTheme.type.caption, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = Space.xs),
        )
        book.author?.let { Text(it, style = AppTheme.type.caption, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

/** How far into the book [progress] is, 0..1, or null when it wasn't started. */
private fun bookFraction(progress: PlaybackProgress?, durationMs: Long?): Float? {
    if (progress == null || progress.played || progress.positionMs <= 0) return null
    val total = progress.durationMs ?: durationMs ?: return null
    return if (total > 0) (progress.positionMs.toFloat() / total).coerceIn(0f, 1f) else null
}

/** A chapter's length: up to the next chapter, or the book's end for the last. */
internal fun chapterLength(book: Book, index: Int): Long? {
    val start = book.chapters.getOrNull(index)?.startMs ?: return null
    val end = book.chapters.getOrNull(index + 1)?.startMs ?: book.durationMs ?: return null
    return (end - start).coerceAtLeast(0)
}

/** The chapter playing at [positionMs] across the book, or -1 without chapters. */
internal fun chapterAt(book: Book, positionMs: Long): Int =
    if (book.chapters.isEmpty()) -1 else book.chapters.indexOfLast { it.startMs <= positionMs }.coerceAtLeast(0)

/**
 * The book [state] is playing, loaded with its chapters, or null when no book is queued. It follows
 * the library, so chapters moved by a part's measured length show at once.
 */
@Composable
internal fun playingBook(services: AppServices, state: PlayerState): Book? {
    val id = state.bookParts?.firstOrNull()?.bookId
    val book by remember(id) { id?.let { services.library.itemFlow(it) } ?: flowOf(null) }.collectAsState(null)
    return (book as? Book)?.takeIf { it.id == id }
}

/**
 * A book's page: cover, title, author, length and time left, Play or Resume, Mark finished, and
 * its chapters with their lengths. The chapter playing is highlighted, and a tap plays from one.
 */
@Composable
internal fun BookPage(route: Route.Book, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val c = AppTheme.colors
    val library = services.library
    val scope = rememberCoroutineScope()
    val state by services.player.state.collectAsState()
    var refresh by remember { mutableStateOf(0) }
    // Followed, so chapters moved by a part's measured length show without reopening the page.
    val item by remember(route.id) { library.itemFlow(route.id) }.collectAsState(null)
    val book = item as? Book
    // A book that played to its end isn't current any more: Play starts it over through BookPlayer.
    val queued = state.bookParts?.firstOrNull()?.bookId == route.id && !state.ended
    // Stored progress while the book isn't playing; the player's own while it is.
    val stored by produceState<PlaybackProgress?>(null, route.id, queued, state.playing, refresh) {
        value = withContext(Dispatchers.Default) { library.progress(route.id) }
    }
    val shown = book
    val position = if (queued) state.bookPositionMs ?: 0 else stored?.takeUnless { it.played }?.positionMs ?: 0
    val played = !queued && stored?.played == true
    val current = shown?.let { if (queued || position > 0) chapterAt(it, position) else -1 } ?: -1

    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
        item {
            Row(Modifier.fillMaxWidth().padding(top = Space.s), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = navigator::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = c.text) }
                Spacer(Modifier.weight(1f))
                if (book != null) ItemMenuButton(book, services, navigator, played = played, onDeleted = navigator::back)
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = Space.screen), verticalAlignment = Alignment.CenterVertically) {
                Artwork(shown?.artworkUrl, Modifier.size(if (AppTheme.window.wide) 232.dp else 140.dp), RoundedCornerShape(10.dp), placeholder = Icons.Filled.AutoStories)
                Column(Modifier.weight(1f).padding(start = Space.l)) {
                    Text(shown?.title ?: route.title, style = pageTitle, color = c.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    shown?.author?.let { Text(it, style = AppTheme.type.body, color = c.muted, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    val duration = (if (queued) state.bookDurationMs else null) ?: shown?.durationMs
                    val length = duration?.let(::runtime)
                    val left = when {
                        played -> "Finished"
                        position > 0 -> timeLeft(position, duration)
                        else -> null
                    }
                    Text(
                        listOfNotNull(length, left).joinToString(" · "), style = AppTheme.type.caption, color = c.muted,
                        modifier = Modifier.padding(top = Space.xs),
                    )
                }
            }
        }
        shown?.overview?.let {
            item {
                Text(
                    it, style = AppTheme.type.body, color = c.text,
                    modifier = Modifier.padding(horizontal = Space.screen, vertical = Space.s).widthIn(max = READABLE_WIDTH),
                )
            }
        }
        item {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Space.screen, vertical = Space.m),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val playingThis = queued && state.playing
                Button(modifier = Modifier.focusRing(), onClick = {
                    if (queued) services.player.playPause() else scope.launch { playBook(services, route.id) }
                }) {
                    Text(
                        when {
                            playingThis -> "Pause"
                            queued || position > 0 -> "Resume"
                            else -> "Play"
                        },
                    )
                }
                OutlinedButton(modifier = Modifier.focusRing(), onClick = {
                    // A finished book stops playing; marked unfinished, it starts over next time.
                    if (queued && !played) services.player.stop()
                    scope.launch(Dispatchers.Default) {
                        library.setPlayed(route.id, !played, services.now())
                        refresh++
                    }
                }) { Text(if (played) "Mark unfinished" else "Mark finished") }
                // A book found online can be kept offline; one from a folder is on the device already.
                if (CatalogIds.workId(route.id) != null) KeepOfflineButton(OfflineKey.book(route.id), services)
            }
        }
        if (CatalogIds.workId(route.id) != null) {
            item { BookOfflineStatus(route.id, services, Modifier.padding(horizontal = Space.screen)) }
        }
        if (shown != null) {
            item { SectionTitle("Chapters") }
            itemsIndexed(shown.chapters, key = { i, ch -> "chapter-$i-${ch.startMs}" }) { i, chapter ->
                ChapterRow(chapter.title, chapterLength(shown, i), highlighted = i == current) {
                    scope.launch { playChapter(services, shown, i) }
                }
            }
        }
        item { Spacer(Modifier.padding(bottom = Space.xl)) }
    }
}

/**
 * An Open Library book's page, drawn from the catalog until it plays: cover, title, author, year
 * and description, with Play and Keep offline. Play finds a copy first, saying so, and says when
 * there is none, with Try again. Once the book has parts it is the library's [BookPage].
 */
@Composable
internal fun CatalogBookPage(route: Route.CatalogBook, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val c = AppTheme.colors
    val hit = route.hit
    val id = CatalogIds.book(hit.workId)
    val stored by remember(id) { services.library.itemFlow(id) }.collectAsState(null)
    // Unknown until the library answers: a book that has parts is the library's page, without a flash of this one.
    val hasParts by produceState<Boolean?>(null, stored) { value = withContext(Dispatchers.IO) { services.library.children(id).isNotEmpty() } }
    when (hasParts) {
        null -> return LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            item { PageBar(hit.title, navigator) }
            item { Spinner() }
        }
        true -> return BookPage(Route.Book(id, hit.title), services, navigator, padding)
        false -> Unit
    }

    val browse = remember(services) { BookBrowse(services.library) { services.openLibrary } }
    val detail by produceState<BookDetail?>(null, hit.workId) {
        value = withContext(Dispatchers.IO) { runCatching { browse.detail(hit.workId) }.getOrNull() }
    }
    val book = BookBrowse.bookOf(hit, detail)
    val resolver = services.streaming?.books
    var availability by remember(id) { mutableStateOf<BookAvailability>(BookAvailability.Unknown) }
    var finding by remember(id) { mutableStateOf(false) }
    LaunchedEffect(id) { resolver?.let { availability = withContext(Dispatchers.IO) { it.availability(id) } } }
    // In the app's scope: leaving the page doesn't stop a copy being found and played.
    fun find(force: Boolean) {
        val books = resolver ?: return
        if (finding) return
        finding = true
        services.background.launch {
            val found = withContext(Dispatchers.IO) {
                runCatching { books.resolve(book, force) }.getOrElse { BookAvailability.NotFound(searchFailed = true) }
            }
            availability = found
            finding = false
            if (found == BookAvailability.Found) services.books.play(id)
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
        item { PageBar(hit.title, navigator) }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = Space.screen), verticalAlignment = Alignment.CenterVertically) {
                Artwork(book.artworkUrl, Modifier.width(120.dp).aspectRatio(2f / 3f), RoundedCornerShape(8.dp), placeholder = Icons.Filled.AutoStories)
                Column(Modifier.weight(1f).padding(start = Space.l)) {
                    Text(hit.title, style = AppTheme.type.section, color = c.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    hit.author?.let { Text(it, style = AppTheme.type.body, color = c.muted, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    hit.year?.let { Text(it.toString(), style = AppTheme.type.caption, color = c.muted, modifier = Modifier.padding(top = Space.xs)) }
                }
            }
        }
        item {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Space.screen, vertical = Space.m),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val missing = availability as? BookAvailability.NotFound
                when {
                    resolver == null -> Text("Streaming isn't available.", style = AppTheme.type.body, color = c.muted)
                    finding -> {
                        CircularProgressIndicator(Modifier.size(20.dp), color = c.accent, strokeWidth = 2.dp)
                        Text("Finding a copy…", style = AppTheme.type.body, color = c.text)
                    }
                    missing != null -> {
                        Column(Modifier.weight(1f)) {
                            Text("Not found", style = AppTheme.type.title, color = c.text)
                            Text(
                                if (missing.searchFailed) "The search or the torrents didn't answer." else "No copy of this book was found.",
                                style = AppTheme.type.caption, color = c.muted,
                            )
                        }
                        Button(modifier = Modifier.focusRing(), onClick = { find(force = true) }) { Text("Try again") }
                    }
                    else -> Button(onClick = { find(force = false) }) { Text("Play") }
                }
                if (resolver != null) KeepOfflineButton(OfflineKey.book(id), services, beforeKeep = { resolver.save(book) })
            }
        }
        item { BookOfflineStatus(id, services, Modifier.padding(horizontal = Space.screen)) }
        book.overview?.let { item { Text(it, style = AppTheme.type.body, color = c.text, modifier = Modifier.padding(horizontal = Space.screen, vertical = Space.s)) } }
        item { Spacer(Modifier.padding(bottom = Space.xl)) }
    }
}

@Composable
internal fun ChapterRow(title: String, lengthMs: Long?, highlighted: Boolean, onClick: () -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = Space.screen, vertical = Space.m),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title, style = AppTheme.type.title, color = if (highlighted) c.accentInk else c.text, maxLines = 2,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        lengthMs?.let { Text(runtime(it), style = AppTheme.type.caption, color = c.muted, modifier = Modifier.padding(start = Space.s)) }
    }
}

/** The playing book's chapters; a tap plays from one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChaptersSheet(book: Book, current: Int, onPick: (Int) -> Unit, onDismiss: () -> Unit) {
    val c = AppTheme.colors
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = c.surface) {
        Text("Chapters", style = AppTheme.type.section, color = c.text, modifier = Modifier.padding(horizontal = Space.screen, vertical = Space.s))
        LazyColumn {
            itemsIndexed(book.chapters, key = { i, ch -> "sheet-$i-${ch.startMs}" }) { i, chapter ->
                ChapterRow(chapter.title, chapterLength(book, i), highlighted = i == current) { onPick(i) }
            }
            item { Spacer(Modifier.padding(bottom = Space.xl)) }
        }
    }
}

/**
 * The sleep timer button: the time left while one is set, and a sheet of choices for what plays.
 * [chapterLeftMs] is the time left in the book's chapter, shown for End of chapter.
 */
@Composable
internal fun SleepTimerChip(timer: SleepTimer, state: PlayerState, book: Book?, chapterLeftMs: Long?) {
    val set by timer.state.collectAsState()
    var open by remember { mutableStateOf(false) }
    AssistChip(
        onClick = { open = true },
        label = { Text(sleepLabel(set, chapterLeftMs, timer)) },
        leadingIcon = { Icon(Icons.Filled.Bedtime, contentDescription = null) },
    )
    if (open) {
        SleepTimerSheet(
            SleepOption.choicesFor(state), set,
            onPick = {
                open = false
                timer.set(it, book?.chapters.orEmpty())
            },
            onCancel = {
                open = false
                timer.cancel()
            },
            onDismiss = { open = false },
        )
    }
}

@Composable
private fun sleepLabel(set: SleepState?, chapterLeftMs: Long?, timer: SleepTimer): String {
    if (set == null) return "Sleep timer"
    val endsAt = set.endsAtMs
    if (endsAt != null) {
        var left by remember(endsAt) { mutableStateOf(timer.remainingMs() ?: 0L) }
        LaunchedEffect(endsAt) {
            while (true) {
                left = timer.remainingMs() ?: 0L
                delay(1_000)
            }
        }
        return formatTime(left)
    }
    return when (set.option) {
        SleepOption.EndOfChapter -> chapterLeftMs?.let { "Chapter end · ${formatTime(it)}" } ?: set.option.label
        else -> set.option.label
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SleepTimerSheet(
    choices: List<SleepOption>,
    set: SleepState?,
    onPick: (SleepOption) -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = AppTheme.colors
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = c.surface) {
        Text("Sleep timer", style = AppTheme.type.section, color = c.text, modifier = Modifier.padding(horizontal = Space.screen, vertical = Space.s))
        choices.forEach { option ->
            Text(
                option.label,
                style = AppTheme.type.title,
                color = if (set?.option == option) c.accentInk else c.text,
                modifier = Modifier.fillMaxWidth().clickable { onPick(option) }.padding(horizontal = Space.screen, vertical = Space.m),
            )
        }
        if (set != null) {
            Text(
                "Turn off",
                style = AppTheme.type.title,
                color = c.muted,
                modifier = Modifier.fillMaxWidth().clickable(onClick = onCancel).padding(horizontal = Space.screen, vertical = Space.m),
            )
        }
        Spacer(Modifier.padding(bottom = Space.xl))
    }
}
