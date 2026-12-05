package ca.taibo.mediaplayer.ui.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ca.taibo.mediaplayer.engine.BookHit
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Playable

/** A page inside a tab. Each tab keeps its own back stack, as music and video apps do. */
sealed interface Route {
    data class Artist(val id: MediaId, val name: String) : Route

    data class Album(val id: MediaId) : Route

    data class Genre(val name: String) : Route

    data class Playlist(val id: Long, val name: String) : Route

    data object Liked : Route

    data object Artists : Route

    data object Albums : Route

    data object Songs : Route

    data object Genres : Route

    data object Playlists : Route

    data object CatalogSearch : Route

    data class CatalogArtist(val id: String, val name: String) : Route

    data class CatalogAlbum(val id: String, val title: String) : Route

    data class Movie(val id: MediaId) : Route

    data class Show(val id: MediaId) : Route

    /** A TMDB movie, by its id there. */
    data class CatalogMovie(val id: Long, val title: String) : Route

    data class CatalogShow(val id: Long, val title: String) : Route

    /** A book's page, with its chapters. */
    data class Book(val id: MediaId, val title: String) : Route

    /** An Open Library book, from its search hit: no library row until it plays or is kept. */
    data class CatalogBook(val hit: BookHit) : Route

    /** The hidden screen for torrents: paste a magnet, watch peers and pieces. */
    data object Diagnostics : Route

    /** Everything on the device, per folder and in the downloads, to clean up. */
    data object Storage : Route
}

class Navigator {
    var tab by mutableStateOf(Tab.Music)
        private set
    var nowPlayingOpen by mutableStateOf(false)
    var queueOpen by mutableStateOf(false)

    /** The movie or episode open full screen, and where it starts. */
    var video by mutableStateOf<Playable?>(null)
        private set
    var videoStartMs by mutableStateOf(0L)
        private set
    private val stacks = mutableStateMapOf<Tab, List<Route>>()

    val route: Route? get() = stacks[tab]?.lastOrNull()
    val canGoBack: Boolean get() = video != null || queueOpen || nowPlayingOpen || !stacks[tab].isNullOrEmpty()

    /** Selecting the current tab again returns it to its top, like the big apps. */
    fun select(target: Tab) {
        if (target == tab) stacks[tab] = emptyList()
        tab = target
    }

    /** Goes straight to [route] in [target], as a desktop sidebar's library links do. */
    fun jump(target: Tab, route: Route) {
        nowPlayingOpen = false
        queueOpen = false
        tab = target
        stacks[target] = listOf(route)
    }

    fun open(route: Route) {
        nowPlayingOpen = false
        queueOpen = false
        stacks[tab] = stacks[tab].orEmpty() + route
    }

    fun playVideo(item: Playable, startMs: Long) {
        nowPlayingOpen = false
        queueOpen = false
        videoStartMs = startMs
        video = item
    }

    fun back() {
        when {
            video != null -> video = null
            queueOpen -> queueOpen = false
            nowPlayingOpen -> nowPlayingOpen = false
            else -> stacks[tab] = stacks[tab].orEmpty().dropLast(1)
        }
    }
}
