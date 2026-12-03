package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.FeedEpisode
import ca.taibo.mediaplayer.engine.FeedUnreadableException
import ca.taibo.mediaplayer.engine.PodcastCatalog
import ca.taibo.mediaplayer.engine.PodcastFeed
import ca.taibo.mediaplayer.engine.PodcastHit
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.PodcastEpisode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeCatalog : PodcastCatalog {
    val feeds = mutableMapOf<String, PodcastFeed>()
    val failing = mutableSetOf<String>()
    val asked = mutableListOf<Pair<String, Boolean>>()

    override fun search(query: String) = feeds.values.filter { it.title.contains(query, ignoreCase = true) }
        .map { PodcastHit(it.id, it.title, it.author, it.artworkUrl, it.feedUrl) }

    override fun trending(max: Int) = emptyList<PodcastHit>()

    override fun feed(url: String, force: Boolean): PodcastFeed {
        asked += url to force
        if (url in failing) throw CatalogException("The podcast service didn't answer.")
        return feeds[url] ?: throw FeedUnreadableException()
    }
}

class PodcastsTest {
    private val library = openMediaLibrary(null)
    private val catalog = FakeCatalog()
    private var clock = 1_000_000L
    private val logged = mutableListOf<String>()
    private val podcasts = Podcasts(library, { catalog }, { clock }, log = { logged += it })

    private fun episode(feed: String, n: Int, art: String? = null) = FeedEpisode(
        "pod:ep:$feed:$n", "guid$n", "Episode $n", clock - n * 1_000L, "http://cdn/$feed/$n.mp3", "audio/mpeg", 1_000L,
        60_000L * n, art, "Notes $n",
    )

    private fun feed(name: String, episodes: Int) = PodcastFeed(
        "pod:$name", "https://feeds/$name", name.replaceFirstChar(Char::uppercase), "Author", "https://art/$name.jpg", "About $name",
        (1..episodes).map { episode(name, it, art = if (it == 1) "https://art/$name-1.jpg" else null) },
    ).also { catalog.feeds[it.feedUrl] = it }

    private fun hit(feed: PodcastFeed) = PodcastHit(feed.id, feed.title, feed.author, feed.artworkUrl, feed.feedUrl)

    @Test
    fun subscribingStoresThePodcastAndEveryEpisode() = runBlocking {
        val radiolab = feed("radiolab", 3)
        val podcast = podcasts.subscribe(hit(radiolab))
        assertEquals("Radiolab", podcast.title)
        assertEquals("About radiolab", podcast.overview)
        assertEquals(listOf(podcast), library.subscriptions().first())
        val rows = library.podcastEpisodes(podcast.id).first()
        assertEquals(listOf("Episode 1", "Episode 2", "Episode 3"), rows.map { it.episode.title })
        val first = rows.first().episode
        assertEquals("Radiolab", first.podcastTitle)
        assertEquals("https://art/radiolab-1.jpg", first.artworkUrl)
        assertEquals("https://art/radiolab.jpg", rows[1].episode.artworkUrl)
        assertEquals(listOf(MediaSource.Remote("http://cdn/radiolab/1.mp3")), library.sources(first.id).map { it.source })
        assertEquals(3, library.newEpisodes(0).first().size)
    }

    @Test
    fun openingAPodcastDoesntSubscribe() = runBlocking {
        val podcast = podcasts.open(hit(feed("daily", 2)))
        assertFalse(library.isSubscribedNow(podcast.id))
        assertEquals(2, library.podcastEpisodes(podcast.id).first().size)
        podcasts.subscribe(podcast.id)
        assertTrue(library.isSubscribedNow(podcast.id))
    }

    @Test
    fun addingByUrlReadsTheFeedFresh() {
        val f = feed("radiolab", 1)
        podcasts.addByUrl("  ${f.feedUrl} ")
        assertEquals(listOf(f.feedUrl to true), catalog.asked)
        assertTrue(library.isSubscribedNow(MediaId(f.id)))
    }

    @Test
    fun aNonFeedUrlCantBeRead() {
        val error = assertFailsWith<FeedUnreadableException> { podcasts.addByUrl("https://example.com/") }
        assertEquals("This feed can't be read", error.message)
        assertEquals(emptyList(), library.subscriptionList())
    }

    @Test
    fun refreshingAddsNewEpisodesAndOneFailingFeedDoesntStopTheRest() {
        val a = feed("a", 1)
        val b = feed("b", 1)
        podcasts.subscribe(hit(a))
        podcasts.subscribe(hit(b))
        feed("a", 2)
        feed("b", 3)
        catalog.failing += a.feedUrl
        catalog.asked.clear()
        assertEquals(1, podcasts.refreshAll(force = true))
        assertEquals(listOf(a.feedUrl to true, b.feedUrl to true), catalog.asked.sortedBy { it.first })
        assertEquals(1, library.children(MediaId(a.id)).size)
        assertEquals(3, library.children(MediaId(b.id)).size)
        assertTrue(logged.single().contains("pod:a"))
    }

    @Test
    fun refreshingKeepsProgressAndUnsubscribingKeepsStartedEpisodes() = runBlocking {
        val f = feed("radiolab", 2)
        val podcast = podcasts.subscribe(hit(f))
        val started = MediaId(f.episodes[0].id)
        library.saveProgress(started, PlaybackProgress(30_000, 60_000, false, clock))
        assertTrue(podcasts.refresh(podcast.id, force = true))
        assertEquals(30_000, library.progress(started)?.positionMs)
        podcasts.unsubscribe(podcast.id)
        assertEquals(listOf(started), library.podcastEpisodes(podcast.id).first().map { it.episode.id })
        assertTrue(library.item(started) is PodcastEpisode)
        assertNull(library.item(MediaId(f.episodes[1].id)))
        assertFalse(podcasts.refresh(MediaId("pod:unknown")))
    }
}
