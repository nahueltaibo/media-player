package ca.taibo.mediaplayer.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player as Media3
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import ca.taibo.mediaplayer.cast.CastSession
import ca.taibo.mediaplayer.cast.Casting
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.profile
import ca.taibo.mediaplayer.playback.MediaTrackOption
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.VideoPlayback
import ca.taibo.mediaplayer.playback.VideoState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

/**
 * Plays local movies and episodes with its own ExoPlayer, apart from the music service. It
 * takes full audio focus, so music pauses and, as on Netflix, stays paused afterwards.
 */
class VideoSession(
    private val context: Context,
    private val library: MediaLibrary,
    private val music: Player,
    private val casting: Casting?,
) : VideoPlayback {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _state = MutableStateFlow(VideoState())
    override val state: StateFlow<VideoState> = _state.asStateFlow()

    private val _player = MutableStateFlow<ExoPlayer?>(null)

    /** The ExoPlayer a video surface shows, while a video is open. */
    val player: StateFlow<Media3?> = _player.asStateFlow()

    private var item: Playable? = null
    private var tracks: Tracks = Tracks.EMPTY
    private var error: String? = null
    private var ticker: Job? = null

    // The open in progress: it suspends for the cast handoff and the database, and close() cancels it.
    private var playJob: Job? = null

    override fun play(item: Playable, startMs: Long) {
        playJob?.cancel()
        playJob = scope.launch {
            stopMusic()
            val sources = withContext(Dispatchers.Default) { library.sources(item.id).map { it.source } }
            val file = sources.firstNotNullOfOrNull { it as? MediaSource.UserFile }
            release()
            this@VideoSession.item = item
            error = null
            if (file == null) {
                _state.value = VideoState(item, error = "This video's file is missing.")
                return@launch
            }
            val subtitles = sources.filterIsInstance<MediaSource.Subtitle>().map(::subtitleOf)
            val media = MediaItem.Builder().setUri(uriOf(file.path)).setMediaId(item.id.value)
                .setSubtitleConfigurations(subtitles).build()
            val exo = ExoPlayer.Builder(context)
                .setAudioAttributes(movieAudio, true)
                .setHandleAudioBecomingNoisy(true)
                .setSeekBackIncrementMs(item.profile.skipBackMs)
                .setSeekForwardIncrementMs(item.profile.skipForwardMs)
                .build()
            exo.addListener(object : Media3.Listener {
                override fun onEvents(player: Media3, events: Media3.Events) = refresh()

                override fun onTracksChanged(tracks: Tracks) {
                    this@VideoSession.tracks = tracks
                }

                override fun onPlayerError(e: PlaybackException) {
                    error = "This video can't play here (${e.errorCodeName})."
                    refresh()
                }
            })
            exo.setMediaItem(media, startMs)
            exo.prepare()
            exo.play()
            _player.value = exo
            refresh()
        }
    }

    // Casting moves the music back here, playing on if it was; it is paused once it lands.
    private suspend fun stopMusic() {
        val cast = casting
        if (cast != null && cast.session.value !is CastSession.Local) {
            val wasPlaying = music.state.value.playing
            cast.disconnect()
            withTimeoutOrNull(HANDOFF_WAIT_MS) { cast.session.first { it is CastSession.Local } }
            if (wasPlaying) withTimeoutOrNull(HANDOFF_WAIT_MS) { music.state.first { it.playing } }
        }
        if (music.state.value.playing) music.playPause()
    }

    override fun playPause() = withPlayer { if (it.isPlaying) it.pause() else it.play() }

    override fun pause() = withPlayer { it.pause() }

    override fun seekTo(positionMs: Long) = withPlayer {
        val duration = it.duration.takeIf { d -> d != C.TIME_UNSET } ?: Long.MAX_VALUE
        it.seekTo(positionMs.coerceIn(0, duration))
    }

    override fun setSpeed(speed: Float) = withPlayer { it.setPlaybackSpeed(speed) }

    override fun selectAudio(id: String) = withPlayer { exo ->
        val (group, index) = find(id, C.TRACK_TYPE_AUDIO) ?: return@withPlayer
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)).build()
    }

    override fun selectSubtitle(id: String?) = withPlayer { exo ->
        val builder = exo.trackSelectionParameters.buildUpon()
        val found = id?.let { find(it, C.TRACK_TYPE_TEXT) }
        if (found == null) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(found.first.mediaTrackGroup, found.second))
        }
        exo.trackSelectionParameters = builder.build()
    }

    override fun close() {
        playJob?.cancel()
        scope.launch {
            refresh()
            release()
            item = null
            _state.value = VideoState()
        }
    }

    private fun release() {
        ticker?.cancel()
        _player.value?.release()
        _player.value = null
        tracks = Tracks.EMPTY
    }

    private fun withPlayer(block: (ExoPlayer) -> Unit) {
        scope.launch { _player.value?.let(block) }
    }

    private fun refresh() {
        val exo = _player.value ?: return
        val playing = exo.isPlaying
        _state.value = VideoState(
            item = item,
            playing = playing,
            positionMs = exo.currentPosition,
            durationMs = exo.duration.takeIf { it != C.TIME_UNSET },
            buffering = exo.playbackState == Media3.STATE_BUFFERING,
            ended = exo.playbackState == Media3.STATE_ENDED,
            error = error,
            speed = exo.playbackParameters.speed,
            audioTracks = options(C.TRACK_TYPE_AUDIO),
            subtitleTracks = options(C.TRACK_TYPE_TEXT),
        )
        if (playing && ticker?.isActive != true) {
            ticker = scope.launch {
                while (isActive) {
                    delay(TICK_MS)
                    refresh()
                }
            }
        } else if (!playing) {
            ticker?.cancel()
        }
    }

    private fun options(type: Int): List<MediaTrackOption> = tracks.groups.withIndex()
        .filter { it.value.type == type }
        .flatMap { (g, group) ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { i ->
                val format = group.getTrackFormat(i)
                val language = format.language?.takeIf { it != C.LANGUAGE_UNDETERMINED }
                val name = language?.let { Locale.forLanguageTag(it).displayLanguage.takeIf(String::isNotBlank) }
                val label = listOfNotNull(name, format.label?.takeIf { it != name }).joinToString(" · ")
                    .ifEmpty { if (type == C.TRACK_TYPE_AUDIO) "Track ${g + 1}" else "Subtitles ${g + 1}" }
                MediaTrackOption("$g:$i", label, language, group.isTrackSelected(i))
            }
        }

    private fun find(id: String, type: Int): Pair<Tracks.Group, Int>? {
        val g = id.substringBefore(':').toIntOrNull() ?: return null
        val i = id.substringAfter(':').toIntOrNull() ?: return null
        val group = tracks.groups.getOrNull(g)?.takeIf { it.type == type && i < it.length } ?: return null
        return group to i
    }

    private fun subtitleOf(s: MediaSource.Subtitle): MediaItem.SubtitleConfiguration =
        MediaItem.SubtitleConfiguration.Builder(uriOf(s.path))
            .setMimeType(if (s.path.lowercase().endsWith(".vtt")) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP)
            .setLanguage(s.language)
            .setLabel("File")
            .build()

    private fun uriOf(path: String): Uri = if (path.startsWith("/")) Uri.fromFile(File(path)) else Uri.parse(path)

    private companion object {
        const val TICK_MS = 500L
        const val HANDOFF_WAIT_MS = 3_000L
        val movieAudio: AudioAttributes =
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build()
    }
}
