package ca.taibo.mediaplayer.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player as Media3
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import ca.taibo.mediaplayer.cast.CastSession
import ca.taibo.mediaplayer.cast.Casting
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.profile
import ca.taibo.mediaplayer.playback.MediaTrackOption
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.StreamSubtitle
import ca.taibo.mediaplayer.playback.VideoPlayback
import ca.taibo.mediaplayer.playback.VideoState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

/**
 * Plays movies and episodes with its own ExoPlayer, apart from the music service. It
 * takes full audio focus, so music pauses and, as on Netflix, stays paused afterwards.
 */
class VideoSession(
    private val context: Context,
    private val library: MediaLibrary,
    private val music: Player,
    private val casting: Casting?,
    /** Where a video with no file of the user's plays from: a cached file or a stream URL. Blocks. */
    private val streamUri: (MediaId) -> String? = { null },
    /** The subtitle files the video's torrent holds for it, as they download. */
    private val torrentSubtitles: (MediaId) -> Flow<List<StreamSubtitle>> = { emptyFlow() },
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

    // The torrent subtitles of the video asked for last, arriving while it opens and plays.
    private var subtitleJob: Job? = null
    private var requested: Playable? = null

    // A text track's format id, or a subtitle file's path, to select once the reloaded item lists it.
    private var pendingSubtitle: String? = null

    // What the item was built from, so a reload keeps every subtitle added since.
    private var file: String? = null
    private var sidecars: List<MediaSource.Subtitle> = emptyList()
    private var streamed: List<StreamSubtitle> = emptyList()

    // Torrent subtitles that arrived after the video ended, for when it plays again.
    private var deferredReload = false

    // The item lists a preferred torrent subtitle, built before the audio's language was known.
    private var preferredUndecided = false

    override fun play(item: Playable, startMs: Long) {
        playJob?.cancel()
        subtitleJob?.cancel()
        requested = item
        streamed = emptyList()
        subtitleJob = scope.launch {
            torrentSubtitles(item.id).catch { e -> Log.w("VideoSession", "Torrent subtitles failed: $e") }
                .collect { addStreamed(item, it) }
        }
        playJob = scope.launch {
            stopMusic()
            val started = SystemClock.elapsedRealtime()
            val (file, subtitles) = playableSources(item)
            release()
            this@VideoSession.item = item
            error = null
            if (file == null) {
                subtitleJob?.cancel()
                _state.value = VideoState(item, error = "This video can't stream right now. Check the connection, or choose another version.")
                return@launch
            }
            this@VideoSession.file = file
            sidecars = subtitles
            val media = mediaItem(item, file, shown = null)
            val exo = playerBuilder()
                .setAudioAttributes(movieAudio, true)
                .setHandleAudioBecomingNoisy(true)
                .setSeekBackIncrementMs(item.profile.skipBackMs)
                .setSeekForwardIncrementMs(item.profile.skipForwardMs)
                .apply { if (file.startsWith("http")) setLoadControl(streamLoadControl()) }
                .build()
            exo.addListener(readyLog(started, file))
            exo.addListener(object : Media3.Listener {
                override fun onEvents(player: Media3, events: Media3.Events) = refresh()

                override fun onTracksChanged(tracks: Tracks) {
                    this@VideoSession.tracks = tracks
                    val pending = pendingSubtitle
                    pending?.let(::selectText)
                    // Kept only until the reloaded item lists its text tracks, so it can't override a later pick.
                    if (tracks.groups.any { it.type == C.TRACK_TYPE_TEXT }) pendingSubtitle = null
                    if (preferredUndecided && tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO }) {
                        preferredUndecided = false
                        // These tracks don't show the pick just applied yet, so it would look free.
                        if (pending == null) showPreferred()
                    }
                }

                override fun onPlaybackStateChanged(state: Int) {
                    val exo = _player.value ?: return
                    if (deferredReload && state != Media3.STATE_ENDED) {
                        deferredReload = false
                        reloadKeepingText(exo, this@VideoSession.item ?: return)
                    }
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

    /** Adds torrent subtitles that arrived for [item], reloading it if it already plays. */
    private fun addStreamed(item: Playable, subtitles: List<StreamSubtitle>) {
        if (requested != item) return
        streamed = subtitles
        val exo = _player.value
        // Before the player is built, play() takes them with the item.
        if (exo == null || this.item != item) return
        // Reloading at the end would end it again; it waits until the video plays on.
        if (exo.playbackState == Media3.STATE_ENDED) {
            deferredReload = true
            return
        }
        reloadKeepingText(exo, item)
    }

    /** Reloads with the text track shown now, or the one a reload in progress was to show. */
    private fun reloadKeepingText(exo: ExoPlayer, item: Playable) {
        val pending = pendingSubtitle
        reload(exo, item, select = pending ?: selectedText(), shown = pending?.takeIf { p -> sidecars.any { it.path == p } })
    }

    /** Shows the preferred torrent subtitle unless the user chose a track or Off, or the audio is in its language. */
    private fun showPreferred() {
        val exo = _player.value ?: return
        val preferred = streamed.firstOrNull { it.preferred } ?: return
        if (C.TRACK_TYPE_TEXT in exo.trackSelectionParameters.disabledTrackTypes || selectedText() != null) return
        if (showsPreferred(audioLanguage(), preferred.language)) selectText(preferred.id)
    }

    private fun audioLanguage(): String? = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.firstNotNullOfOrNull { group ->
        (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let { group.getTrackFormat(it).language }
    }

    /**
     * Rebuilds the item where it is, since Media3 takes subtitle files only with the item. The
     * stream reopens, so playback stalls briefly. [select] is the text track to show after.
     */
    private fun reload(exo: ExoPlayer, item: Playable, select: String?, shown: String?) {
        val file = file ?: return
        pendingSubtitle = select
        deferredReload = false
        error = null
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT).build()
        exo.setMediaItem(mediaItem(item, file, shown), exo.currentPosition)
        exo.prepare()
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
        pendingSubtitle = null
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

    override suspend fun showSubtitle(path: String): Boolean = withContext(Dispatchers.Main) {
        val current = item ?: return@withContext false
        val (file, subtitles) = playableSources(current)
        val exo = _player.value
        // The video may have closed or changed while the sources loaded.
        if (exo == null || item != current || file == null || subtitles.none { it.path == path }) return@withContext false
        this@VideoSession.file = file
        sidecars = subtitles
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        reload(exo, current, select = path, shown = path)
        true
    }

    override fun close() {
        playJob?.cancel()
        subtitleJob?.cancel()
        requested = null
        scope.launch {
            refresh()
            release()
            item = null
            file = null
            sidecars = emptyList()
            streamed = emptyList()
            _state.value = VideoState()
        }
    }

    private fun release() {
        pendingSubtitle = null
        deferredReload = false
        preferredUndecided = false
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

    private fun options(type: Int): List<MediaTrackOption> {
        val found = tracks.groups.withIndex().filter { it.value.type == type }.flatMap { (g, group) ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { i -> Triple(g, i, group) }
        }
        val named = found.map { (_, i, group) ->
            val format = group.getTrackFormat(i)
            val language = format.language?.takeIf { it != C.LANGUAGE_UNDETERMINED }
            language to format.label
        }
        val labels = trackLabels(
            named.map { (language, label) -> language?.let { Locale.forLanguageTag(it).displayLanguage.takeIf(String::isNotBlank) } to label },
            if (type == C.TRACK_TYPE_AUDIO) "Track" else "Subtitles",
        )
        return found.mapIndexed { n, (g, i, group) -> MediaTrackOption("$g:$i", labels[n], named[n].first, group.isTrackSelected(i)) }
    }

    private fun find(id: String, type: Int): Pair<Tracks.Group, Int>? {
        val g = id.substringBefore(':').toIntOrNull() ?: return null
        val i = id.substringAfter(':').toIntOrNull() ?: return null
        val group = tracks.groups.getOrNull(g)?.takeIf { it.type == type && i < it.length } ?: return null
        return group to i
    }

    /** The video's file, else its cached file or stream, and the subtitles it can show; read off the main thread. */
    private suspend fun playableSources(item: Playable): Pair<String?, List<MediaSource.Subtitle>> =
        withContext(Dispatchers.IO) {
            val sources = library.sources(item.id).map { it.source }
            val file = sources.firstNotNullOfOrNull { it as? MediaSource.UserFile }?.path
                ?: runCatching { streamUri(item.id) }.getOrNull()
            // A downloaded file deleted since, as by clearing app data, is left out.
            file to sources.filterIsInstance<MediaSource.Subtitle>().filter { !it.online || File(it.path).isFile }
        }

    private fun mediaItem(item: Playable, file: String, shown: String?): MediaItem =
        MediaItem.Builder().setUri(uriOf(file)).setMediaId(item.id.value)
            .setSubtitleConfigurations(subtitleEntries(sidecars, streamed, shown, preferredFlag()).map(::configOf)).build()

    /** Whether the preferred torrent subtitle is flagged to show; decided once tracks list the audio. */
    private fun preferredFlag(): Boolean {
        val preferred = streamed.firstOrNull { it.preferred } ?: return false
        if (tracks.groups.none { it.type == C.TRACK_TYPE_AUDIO }) {
            preferredUndecided = true
            return false
        }
        preferredUndecided = false
        return showsPreferred(audioLanguage(), preferred.language)
    }

    private fun configOf(e: SubtitleEntry): MediaItem.SubtitleConfiguration =
        MediaItem.SubtitleConfiguration.Builder(uriOf(e.uri))
            .setId(e.id)
            .setMimeType(if (e.vtt) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP)
            .setLanguage(e.language)
            .setLabel(e.label)
            .setSelectionFlags((if (e.shown) C.SELECTION_FLAG_DEFAULT else 0) or (if (e.forced) C.SELECTION_FLAG_FORCED else 0))
            .build()

    /** The selected text track's format id, if any. */
    private fun selectedText(): String? = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.firstNotNullOfOrNull { group ->
        (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let { group.getTrackFormat(it).id }
    }

    /** Selects the text track with format id [id], or read from the file at [id]; false until the player lists it. */
    private fun selectText(id: String): Boolean {
        val exo = _player.value ?: return false
        val text = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val ids = text.flatMap { group -> (0 until group.length).map { group.getTrackFormat(it).id } }
        var n = matchTrack(ids, id) ?: return false
        for (group in text) {
            if (n < group.length) {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, n)).build()
                return true
            }
            n -= group.length
        }
        return false
    }

    // FFmpeg first, since phones rarely decode DTS or TrueHD and some lack AC-3. Subtitles decode
    // whole: parsed while extracting, a cue a seek lands inside never shows.
    @androidx.annotation.OptIn(UnstableApi::class)
    private fun playerBuilder(): ExoPlayer.Builder {
        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildTextRenderers(
                context: Context,
                output: TextOutput,
                outputLooper: Looper,
                extensionRendererMode: Int,
                out: ArrayList<Renderer>,
            ) {
                super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, out)
                out.filterIsInstance<TextRenderer>().forEach { it.experimentalSetLegacyDecodingEnabled(true) }
            }
        }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        val sources = DefaultMediaSourceFactory(context).experimentalParseSubtitlesDuringExtraction(false)
        return ExoPlayer.Builder(context, renderers, sources)
    }

    private fun uriOf(path: String): Uri = if (path.startsWith("/")) Uri.fromFile(File(path)) else Uri.parse(path)

    private companion object {
        const val TICK_MS = 500L
        const val HANDOFF_WAIT_MS = 3_000L
        val movieAudio: AudioAttributes =
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build()
    }
}

/**
 * Labels for one type's tracks, in order: the language name and the track's own label, or else
 * [unnamed] numbered by position among that type's tracks, as in "Track 1".
 */
internal fun trackLabels(tracks: List<Pair<String?, String?>>, unnamed: String): List<String> =
    tracks.mapIndexed { n, (language, label) ->
        listOfNotNull(language, label?.takeIf { it != language }).joinToString(" · ").ifEmpty { "$unnamed ${n + 1}" }
    }

/** Logs, once, how long [path] took from Play to its first frame being ready. */
private fun readyLog(started: Long, path: String) = object : Media3.Listener {
    private var ready = false

    override fun onPlaybackStateChanged(state: Int) {
        if (ready || state != Media3.STATE_READY) return
        ready = true
        val from = if (path.startsWith("http")) "a stream" else "a file"
        Log.i("VideoSession", "Ready in ${SystemClock.elapsedRealtime() - started} ms from $from")
    }
}

// The engine already holds the playhead's pieces first, so a stream starts on a second of media, not 2.5.
private fun streamLoadControl() = DefaultLoadControl.Builder()
    .setBufferDurationsMs(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS, DefaultLoadControl.DEFAULT_MAX_BUFFER_MS, 1_000, 2_000)
    .build()
