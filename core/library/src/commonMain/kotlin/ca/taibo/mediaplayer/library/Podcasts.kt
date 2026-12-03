package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.PodcastCatalog
import ca.taibo.mediaplayer.engine.PodcastFeed
import ca.taibo.mediaplayer.engine.PodcastHit
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Podcast
import ca.taibo.mediaplayer.model.PodcastEpisode

/**
 * Podcasts the user follows, kept in the library from their feeds. Feeds refresh when the app
 * starts, on pull-to-refresh and when a podcast's page opens. Calls block on the network, so
 * call them from a background dispatcher.
 */
class Podcasts(
    private val library: MediaLibrary,
    /** The catalog with the Podcast Index keys in use, which Settings may change. */
    private val catalogs: () -> PodcastCatalog,
    private val now: () -> Long,
    private val log: (String) -> Unit = {},
) {
    private val catalog get() = catalogs()

    /** Podcasts matching [query] on iTunes. Throws [CatalogException] when it doesn't answer. */
    fun search(query: String): List<PodcastHit> = catalog.search(query)

    fun cancelSearch() = catalog.cancelSearch()

    /** Trending podcasts; empty without a Podcast Index key. */
    fun trending(max: Int = 20): List<PodcastHit> = catalog.trending(max)

    /**
     * Reads [hit]'s feed into the library, so its page can list the episodes, without
     * subscribing. Throws as [PodcastCatalog.feed] does.
     */
    fun open(hit: PodcastHit): Podcast = store(catalog.feed(hit.feedUrl))

    /** Reads the feed and follows the podcast. Throws as [PodcastCatalog.feed] does. */
    fun subscribe(hit: PodcastHit): Podcast = follow(catalog.feed(hit.feedUrl))

    /**
     * Follows the feed at [url], typed by the user. Throws
     * [ca.taibo.mediaplayer.engine.FeedUnreadableException] when it isn't a feed.
     */
    fun addByUrl(url: String): Podcast = follow(catalog.feed(url.trim(), force = true))

    /** Follows a podcast already in the library, as from its page. */
    fun subscribe(podcast: MediaId) {
        library.subscribe(podcast, now())
    }

    /** Stops following [podcast]; episodes started or downloaded stay. */
    fun unsubscribe(podcast: MediaId) = library.unsubscribe(podcast)

    /**
     * Reads [podcast]'s feed again, from a copy under an hour old unless [force]. False when the
     * podcast has no feed or it failed.
     */
    fun refresh(podcast: MediaId, force: Boolean = false): Boolean {
        val feedUrl = (library.item(podcast) as? Podcast)?.feedUrl ?: return false
        return try {
            store(catalog.feed(feedUrl, force))
            if (library.isSubscribedNow(podcast)) library.setRefreshed(podcast, now())
            true
        } catch (e: CatalogException) {
            log("Couldn't refresh $podcast: ${e.message}")
            false
        }
    }

    /** Refreshes every subscription, one feed at a time; one failing doesn't stop the rest. Returns how many failed. */
    fun refreshAll(force: Boolean = false): Int = library.subscriptionList().count { !refresh(it.id, force) }

    private fun follow(feed: PodcastFeed): Podcast = store(feed).also {
        library.subscribe(it.id, now())
        library.setRefreshed(it.id, now())
    }

    // One transaction, so a feed of a thousand episodes is one write.
    private fun store(feed: PodcastFeed): Podcast {
        val podcast = Podcast(MediaId(feed.id), feed.title, feed.author, feed.feedUrl, feed.artworkUrl, feed.description)
        val at = now()
        library.batch {
            library.upsert(podcast, at)
            for (e in feed.episodes) {
                library.upsert(
                    PodcastEpisode(
                        MediaId(e.id), e.title, podcast.id, e.publishedAtMs, e.enclosureUrl, e.durationMs,
                        e.artworkUrl ?: podcast.artworkUrl, podcast.title, e.description,
                    ),
                    at,
                )
            }
        }
        return podcast
    }

    companion object {
        /** How far back New episodes reaches. */
        const val NEW_EPISODE_DAYS = 14
    }
}
