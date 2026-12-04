package ca.taibo.mediaplayer.ui.app

import androidx.compose.runtime.Composable
import ca.taibo.mediaplayer.cast.CastDevice
import ca.taibo.mediaplayer.cast.Casting
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.engine.MusicCatalog
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.library.LibraryScanner
import ca.taibo.mediaplayer.library.Podcasts
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.SleepTimer
import ca.taibo.mediaplayer.playback.VideoPlayback
import ca.taibo.mediaplayer.streaming.AlbumResolver
import ca.taibo.mediaplayer.streaming.BookPlayer
import ca.taibo.mediaplayer.streaming.EpisodeDownloads
import ca.taibo.mediaplayer.streaming.EpisodePlayer
import ca.taibo.mediaplayer.streaming.MediaCache
import ca.taibo.mediaplayer.streaming.NextEpisodes
import ca.taibo.mediaplayer.streaming.OfflineKeeper
import ca.taibo.mediaplayer.streaming.OnlineSubtitles
import ca.taibo.mediaplayer.streaming.PodcastIndexAccess
import ca.taibo.mediaplayer.streaming.PreResolver
import ca.taibo.mediaplayer.streaming.PrivacySettings
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.streaming.StreamFollower
import ca.taibo.mediaplayer.streaming.StreamRules
import ca.taibo.mediaplayer.streaming.SubtitleLanguages
import ca.taibo.mediaplayer.streaming.TmdbAccess
import ca.taibo.mediaplayer.streaming.VideoResolver
import kotlinx.coroutines.CoroutineScope

/** What the screens need from the platform. Each app builds one at start-up. */
class AppServices(
    val library: MediaLibrary,
    val scanner: LibraryScanner,
    val player: Player,
    /** Shows the system folder picker; null when the user cancels. */
    val pickFolder: suspend () -> String?,
    /** Shows the system file picker and returns the small text file chosen; null when cancelled. */
    val pickTextFile: suspend () -> String? = { null },
    /** A short name for a folder, for Settings. */
    val folderLabel: (String) -> String,
    /** Gives up the access [pickFolder] took to a folder that was then refused. */
    val releaseFolder: (String) -> Unit,
    val now: () -> Long,
    /** Null when the engine didn't load: the catalog and streaming stay hidden. */
    val streaming: StreamingServices? = null,
    /** Null where casting isn't set up; the cast button stays hidden. */
    val casting: Casting? = null,
    /** Plays movies and episodes; null where video can't play yet, as on desktop. */
    val video: VideoPlayback? = null,
    /** Plays the open video on a cast device; null where videos don't cast, and the button stays hidden. */
    val castVideo: ((CastDevice) -> Unit)? = null,
    /** Draws [video]'s picture full screen. */
    val videoSurface: (@Composable (VideoPlayback) -> Unit)? = null,
    /** Reads the open-source notices the app ships; null where it ships none. */
    val licences: (suspend () -> String)? = null,
    /** The movie and TV catalog's key, for Settings; null where it isn't set up. */
    val tmdb: TmdbAccess? = null,
    /** Says whether movies and episodes play; null knows only the library's files. */
    val videoResolver: VideoResolver? = null,
    /** The languages to search subtitles in, for Settings; null where videos don't play. */
    val subtitleLanguages: SubtitleLanguages? = null,
    /** Finds and downloads subtitles in the player; null without an OpenSubtitles key. */
    val subtitles: OnlineSubtitles? = null,
    /** Finds the episode after the one playing; null knows only the library's episodes. */
    val nextEpisodes: NextEpisodes? = null,
    /** Lives as long as the app, for work a closing screen leaves behind. */
    val background: CoroutineScope? = null,
    /** Podcast search, subscriptions and feeds; null when the engine library didn't load. */
    val podcasts: Podcasts? = null,
    /** The Podcast Index keys, for Settings; null where they can't be set. */
    val podcastIndex: PodcastIndexAccess? = null,
    /** Downloads podcast episodes into the cache. */
    val downloads: EpisodeDownloads? = null,
    /** The player plays local files only, so an episode downloads before it plays, as on desktop. */
    val downloadBeforePlay: Boolean = false,
    /** Pauses playback later; null hides the sleep timer button. */
    val sleepTimer: SleepTimer? = null,
) {
    /** Plays podcast episodes, one request at a time. */
    val episodes = EpisodePlayer(library, player, downloads, downloadBeforePlay)

    /** Starts books from where they stopped, at their own speed. */
    val books = BookPlayer(library, player)
}

/** The online side: the catalog, the engine and what ties them to the library. */
class StreamingServices(
    val engine: Streaming,
    val catalog: MusicCatalog,
    val sources: SourceResolver,
    val resolver: AlbumResolver,
    val cache: MediaCache,
    val keeper: OfflineKeeper,
    val follower: StreamFollower,
    val rules: StreamRules,
    val privacy: PrivacySettings,
    /** Suggests albums for the Music home row; null where it isn't set up. */
    val discovery: PreResolver? = null,
)
