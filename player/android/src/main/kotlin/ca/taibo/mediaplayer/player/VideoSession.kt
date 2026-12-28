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
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import ca.taibo.mediaplayer.cast.CastDevice
import ca.taibo.mediaplayer.cast.CastSession
import ca.taibo.mediaplayer.cast.Casting
import ca.taibo.mediaplayer.cast.ReceiverTrack
import ca.taibo.mediaplayer.cast.RemoteMedia
import ca.taibo.mediaplayer.cast.RemoteVideoController
import ca.taibo.mediaplayer.cast.RemoteVideoState
import ca.taibo.mediaplayer.cast.SubtitleSource
import ca.taibo.mediaplayer.cast.TrackMap
import ca.taibo.mediaplayer.cast.VideoCast
import ca.taibo.mediaplayer.cast.VideoCastListener
import ca.taibo.mediaplayer.cast.VideoMeta
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.profile
import ca.taibo.mediaplayer.playback.MediaTrackOption
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.SERVER_STOPPED
import ca.taibo.mediaplayer.playback.ServerStream
import ca.taibo.mediaplayer.playback.StreamSubtitle
import ca.taibo.mediaplayer.playback.TrackChoice
import ca.taibo.mediaplayer.playback.TrackPreference
import ca.taibo.mediaplayer.playback.VideoPlayback
import ca.taibo.mediaplayer.playback.VideoState
import ca.taibo.mediaplayer.playback.VideoTrackPicks
import ca.taibo.mediaplayer.playback.chooseAudio
import ca.taibo.mediaplayer.playback.chooseSubtitle
import ca.taibo.mediaplayer.playback.languageBase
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
 *
 * It can hand the video to a cast device through [castTo]: the ExoPlayer then waits, paused,
 * while [state] mirrors the device and the controls reach it. When the cast ends, fails or
 * drops, the ExoPlayer picks up where the device was.
 */
class VideoSession(
    private val context: Context,
    private val library: MediaLibrary,
    private val music: Player,
    private val casting: Casting?,
    /** Where a video with no file of the user's plays from: a cached file, their server or a stream URL. Blocks. */
    private val streamUri: (MediaId) -> String? = { null },
    /** The subtitle files the video's torrent holds for it, as they download, or the user's server's. */
    private val streamSubtitles: (MediaId) -> Flow<List<StreamSubtitle>> = { emptyFlow() },
    /** The user's server, for the [streamUri]s that are its. */
    private val server: ServerStream? = null,
) : VideoPlayback {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _state = MutableStateFlow(VideoState())
    override val state: StateFlow<VideoState> = _state.asStateFlow()

    private val _player = MutableStateFlow<ExoPlayer?>(null)
    private val trackPicks = VideoTrackPicks(library)

    // One at a time, so saves land in order and a video opening reads the latest.
    private val picksIo = Dispatchers.IO.limitedParallelism(1)

    /** The ExoPlayer a video surface shows, while a video is open. */
    val player: StateFlow<Media3?> = _player.asStateFlow()

    private var item: Playable? = null
    private var tracks: Tracks = Tracks.EMPTY
    private var error: String? = null
    private var onServer = false

    // The audio the server can send when it converts the video.
    private var serverAudio: List<MediaTrackOption> = emptyList()
    private var audioJob: Job? = null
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

    // The saved pick, applied by language whenever tracks change, until the user picks a track it can't name.
    private var preference = TrackPreference()
    private var autoAudio = true
    private var autoText = true

    // Casting. [castGen] voids callbacks from a cast since replaced or dropped.
    private var castGen = 0
    private var castDevice: CastDevice? = null
    private var onDevice = false
    private var remote: RemoteVideoController? = null
    private var castMedia: RemoteMedia? = null
    private var receiverTracks: List<ReceiverTrack> = emptyList()
    private var trackMap: TrackMap? = null
    private var lastRemote: RemoteVideoState? = null

    // The tracks picked while casting: a subtitle file's id or a track option's id.
    private var castText: String? = null
    private var castAudio: String? = null
    private var notice: String? = null
    private var noticeJob: Job? = null

    // What the cast was started with: the subtitles served, and where the phone was then.
    private var castSent: List<SubtitleSource> = emptyList()
    private var castStartMs = 0L

    // Stopped from the notification, likely with the phone in a pocket: the video waits here, paused.
    private var returnPaused = false

    override fun play(item: Playable, startMs: Long) {
        playJob?.cancel()
        subtitleJob?.cancel()
        audioJob?.cancel()
        requested = item
        streamed = emptyList()
        preference = TrackPreference()
        autoAudio = true
        autoText = true
        subtitleJob = scope.launch {
            streamSubtitles(item.id).catch { e -> Log.w(TAG, "Streamed subtitles failed: $e") }
                .collect { addStreamed(item, it) }
        }
        playJob = scope.launch {
            stopMusic()
            val started = SystemClock.elapsedRealtime()
            val (found, subtitles) = playableSources(item)
            preference = withContext(picksIo) {
                runCatching { trackPicks.preferenceFor(item) }.onFailure { Log.w(TAG, "Track picks unreadable: $it") }.getOrNull()
            } ?: TrackPreference()
            val wasServers = this@VideoSession.item == item && onServer
            val file = if (found != null && server?.serves(found) == true) withPreferredAudio(found) else found
            release()
            this@VideoSession.item = item
            error = null
            // A video opened while casting, such as the next episode, goes to the same device.
            val device = castDevice
            if (file == null) {
                subtitleJob?.cancel()
                dropCast(endDevice = true)
                // One the server was playing waits for it: a torrent never takes over alone.
                onServer = wasServers
                error = if (onServer) SERVER_STOPPED else "This video can't stream right now. Check the connection, or choose another version."
                _state.value = VideoState(item, positionMs = startMs, durationMs = item.durationMs, error = error, canRetry = onServer)
                return@launch
            }
            this@VideoSession.file = file
            onServer = server?.serves(file) == true
            serverAudio = if (onServer) server?.audio(file).orEmpty() else emptyList()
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
                    if (onDevice) remap()
                    val pending = pendingSubtitle
                    val picked = applyPick(pending)
                    if (!picked) pending?.let(::selectText)
                    // Kept only until the reloaded item lists its text tracks, so it can't override a later pick.
                    if (tracks.groups.any { it.type == C.TRACK_TYPE_TEXT }) pendingSubtitle = null
                    if (preferredUndecided && tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO }) {
                        preferredUndecided = false
                        // These tracks don't show the pick just applied yet, so it would look free.
                        if (pending == null && !picked) showPreferred()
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
                    // Codes from 2000 are reading's; the rest are the file's or the decoder's.
                    val reading = e.errorCode in PlaybackException.ERROR_CODE_IO_UNSPECIFIED until PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                    error = if (onServer && reading) SERVER_STOPPED else "This video can't play here (${e.errorCodeName})."
                    refresh()
                }
            })
            exo.setMediaItem(media, startMs)
            exo.prepare()
            _player.value = exo
            if (device != null) {
                // The old video's controller is gone: late subtitles wait for the new one.
                remote = null
                castText = null
                castAudio = null
                lastRemote = RemoteVideoState(startMs, item.durationMs, playing = true, buffering = true, ended = false)
                if (onDevice) publishCast()
                startCast(device, startMs, play = true)
            } else {
                exo.play()
                refresh()
            }
        }
    }

    /** [url], or the one that has the server send the audio in the saved pick's language. */
    private suspend fun withPreferredAudio(url: String): String {
        val server = server ?: return url
        val choice = chooseAudio(preference, server.audio(url)) as? TrackChoice.Select ?: return url
        return withContext(Dispatchers.IO) { server.withAudio(url, choice.id) } ?: url
    }

    /** Has the server send the audio track [id] instead: the video loads again where it is. */
    private fun switchServerAudio(id: String) {
        val server = server ?: return
        val from = file ?: return
        val item = item ?: return
        if (serverAudio.firstOrNull { it.selected }?.id == id) return
        audioJob?.cancel()
        audioJob = scope.launch {
            val url = withContext(Dispatchers.IO) { server.withAudio(from, id) } ?: return@launch showNotice("Your server couldn't change the audio.")
            val exo = _player.value ?: return@launch
            if (this@VideoSession.item != item) return@launch
            file = url
            serverAudio = server.audio(url)
            reloadKeepingText(exo, item)
            refresh()
        }
    }

    private fun audioOptions(): List<MediaTrackOption> = serverAudio.ifEmpty { options(C.TRACK_TYPE_AUDIO) }

    /**
     * Plays the open video on [device] from where it is, with the shown subtitle. Until the
     * device takes it, it plays on here; if the device can't, it stays here with a notice.
     */
    fun castTo(device: CastDevice) {
        scope.launch {
            val exo = _player.value ?: return@launch
            val here = !onDevice
            if (here) {
                castText = shownTextKey()
                castAudio = audioOptions().firstOrNull { it.selected }?.id
            }
            val position = if (here) exo.currentPosition else _state.value.positionMs
            val playing = if (here) exo.playWhenReady else _state.value.playing
            startCast(device, position, playing)
        }
    }

    private fun startCast(device: CastDevice, startMs: Long, play: Boolean) {
        val cast = casting ?: return
        val item = item ?: return
        val gen = ++castGen
        castDevice = device
        val subtitles = castSubtitles()
        castSent = subtitles
        castStartMs = startMs
        val shown = castText?.takeIf { key -> subtitles.any { it.id == key } }
        cast.castVideo(device, VideoCast(item.id, videoMeta(item), subtitles, startMs, play, shown, listener(gen)))
    }

    private fun listener(gen: Int) = object : VideoCastListener {
        override fun onStarted(controller: RemoteVideoController, media: RemoteMedia) = onMain(gen) { castStarted(controller, media) }

        override fun onState(state: RemoteVideoState) = onMain(gen) {
            lastRemote = state
            if (onDevice) publishCast()
        }

        override fun onTracks(tracks: List<ReceiverTrack>) = onMain(gen) {
            receiverTracks = tracks
            remap()
            applyTracks()
        }

        override fun onMedia(media: RemoteMedia) = onMain(gen) {
            castMedia = media
            remap()
        }

        override fun onReturned(positionMs: Long, playing: Boolean, message: String?) = onMain(gen) { castReturned(positionMs, playing, message) }
    }

    // Casting calls back on its own threads; the session's state lives on the main thread.
    private fun onMain(gen: Int, block: () -> Unit) {
        scope.launch { if (gen == castGen) block() }
    }

    private fun castStarted(controller: RemoteVideoController, media: RemoteMedia) {
        remote = controller
        castMedia = media
        receiverTracks = emptyList()
        // The phone played on while the device connected: the device catches up to it.
        val exo = _player.value
        if (!onDevice && exo != null && exo.isPlaying && kotlin.math.abs(exo.currentPosition - castStartMs) > CATCH_UP_MS) {
            controller.seekTo(exo.currentPosition)
            lastRemote = lastRemote?.copy(positionMs = exo.currentPosition)
        }
        // Subtitles that arrived while it connected.
        val subtitles = castSubtitles()
        if (subtitles != castSent) {
            castSent = subtitles
            controller.updateSubtitles(subtitles)
        }
        // Set first: pausing reports to refresh(), which must leave the mirrored state alone.
        onDevice = true
        ticker?.cancel()
        _player.value?.pause()
        if (lastRemote == null) lastRemote = RemoteVideoState(_state.value.positionMs, _state.value.durationMs, _state.value.playing, false, false)
        remap()
        publishCast()
        returnPaused = false
        VideoCastService.onStop = {
            scope.launch {
                if (onDevice) {
                    returnPaused = true
                    casting?.endVideo()
                }
            }
        }
        VideoCastService.start(context, item?.title ?: "Video", controller.device.name)
    }

    private fun castReturned(positionMs: Long, playing: Boolean, message: String?) {
        val wasOnDevice = onDevice
        val text = castText
        val audio = castAudio
        resetCast()
        message?.let { showNotice("$it. Playing on this phone.") }
        val exo = _player.value ?: return
        if (wasOnDevice) {
            // The same player picks up where the device was, with the tracks picked there.
            exo.seekTo(positionMs)
            if (serverAudio.isEmpty()) audio?.let { a -> find(a, C.TRACK_TYPE_AUDIO)?.let { (group, i) -> overrideTrack(exo, group, i) } }
            restoreText(text)
            exo.playWhenReady = playing && !returnPaused
            if (serverAudio.isNotEmpty()) audio?.let(::switchServerAudio)
        }
        returnPaused = false
        refresh()
    }

    /** Forgets the cast; with [endDevice], stops the video on the device as well. */
    private fun dropCast(endDevice: Boolean) {
        if (castDevice == null && !onDevice) return
        castGen++
        if (endDevice) casting?.endVideo()
        resetCast()
    }

    private fun resetCast() {
        VideoCastService.stop(context)
        VideoCastService.onStop = null
        castSent = emptyList()
        castDevice = null
        onDevice = false
        remote = null
        castMedia = null
        receiverTracks = emptyList()
        trackMap = null
        lastRemote = null
        castText = null
        castAudio = null
    }

    private fun showNotice(text: String) {
        notice = text
        noticeJob?.cancel()
        noticeJob = scope.launch {
            delay(NOTICE_MS)
            notice = null
            if (onDevice) publishCast() else _state.value = _state.value.copy(notice = null)
        }
        if (onDevice) publishCast() else _state.value = _state.value.copy(notice = text)
    }

    /** The state while the device plays: its position and play state, the tracks as the map has them. */
    private fun publishCast() {
        val remote = lastRemote ?: return
        val map = trackMap
        val name = castDevice?.name ?: return
        _state.value = VideoState(
            item = item,
            playing = remote.playing,
            positionMs = remote.positionMs,
            durationMs = remote.durationMs ?: _player.value?.duration?.takeIf { it != C.TIME_UNSET } ?: item?.durationMs,
            buffering = remote.buffering,
            ended = remote.ended,
            audioTracks = map?.audio.orEmpty().map { e ->
                e.option.copy(selected = e.key == castAudio, note = if (e.receiverId == null) "$name plays its default audio" else null)
            },
            subtitleTracks = map?.text.orEmpty().map { e ->
                e.option.copy(selected = e.key == castText, note = if (e.receiverId == null) "This subtitle can't be shown on $name" else null)
            },
            castingTo = name,
            notice = notice,
        )
    }

    private fun remap() {
        val media = castMedia ?: return
        trackMap = TrackMap.build(audioOptions(), textOptionsWithFiles(), media.subtitles, receiverTracks)
        if (onDevice) publishCast()
    }

    // Shows on the device the tracks picked on the phone, now that it lists its own.
    private fun applyTracks() {
        val map = trackMap ?: return
        val text = map.text(castText)?.receiverId
        val audio = map.audio(castAudio)?.receiverId
        if (text != null || audio != null) remote?.selectTracks(text, audio)
    }

    /** The subtitle files a device can be given: sidecars and downloaded ones, then the torrent's. */
    private fun castSubtitles(): List<SubtitleSource> =
        subtitleEntries(sidecars, streamed, shown = null, showPreferred = false).map { e ->
            val torrent = streamed.firstOrNull { it.id == e.id }
            SubtitleSource(e.id, e.uri, e.language, e.label, e.vtt, loopback = torrent != null)
        }

    /** The text options, each with the subtitle file it was read from, or null when embedded. */
    private fun textOptionsWithFiles(): List<Pair<MediaTrackOption, String?>> {
        val files = castSubtitles().map { it.id }
        val ids = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { group.getTrackFormat(it).id }
        }
        return options(C.TRACK_TYPE_TEXT).mapIndexed { n, option ->
            option to ids.getOrNull(n)?.let { id -> files.firstOrNull { id == it || id.endsWith(it) } }
        }
    }

    // The shown subtitle as a cast keeps it: its file's id, else its option's id.
    private fun shownTextKey(): String? {
        val shown = textOptionsWithFiles().firstOrNull { it.first.selected } ?: return null
        return shown.second ?: shown.first.id
    }

    // Shows here the subtitle picked while casting, or none.
    private fun restoreText(key: String?) {
        val exo = _player.value ?: return
        if (key == null) {
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            return
        }
        val option = textOptionsWithFiles().firstOrNull { (o, file) -> file == key || o.id == key }?.first ?: return
        find(option.id, C.TRACK_TYPE_TEXT)?.let { (group, i) ->
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i)).build()
        }
    }

    private fun overrideTrack(exo: ExoPlayer, group: Tracks.Group, index: Int) {
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)).build()
    }

    private fun videoMeta(item: Playable): VideoMeta {
        // Only web artwork: a device can't read the phone's files.
        fun web(vararg urls: String?) = urls.firstOrNull { it != null && it.startsWith("http") }
        return when (item) {
            is Movie -> VideoMeta(item.title, item.durationMs, web(item.backdropUrl, item.posterUrl, item.artworkUrl), item.year)
            is Episode -> VideoMeta(
                item.title, item.durationMs, web(item.backdropUrl, item.artworkUrl),
                seriesTitle = item.showTitle, season = item.seasonNumber, episode = item.episodeNumber,
            )
            else -> VideoMeta(item.title, item.durationMs, web(item.artworkUrl))
        }
    }

    /** Adds torrent subtitles that arrived for [item], reloading it if it already plays. */
    private fun addStreamed(item: Playable, subtitles: List<StreamSubtitle>) {
        if (requested != item) return
        streamed = subtitles
        // A device that takes subtitles as it plays gets them now; others with the next cast.
        if (onDevice && this.item == item) remote?.updateSubtitles(castSubtitles())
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
        if (preference.decidesSubtitles) return
        val preferred = streamed.firstOrNull { it.preferred } ?: return
        if (C.TRACK_TYPE_TEXT in exo.trackSelectionParameters.disabledTrackTypes || selectedText() != null) return
        if (showsPreferred(audioLanguage(), preferred.language)) selectText(preferred.id)
    }

    /** Shows the saved pick's languages among the tracks just listed. True when it chose the text track, over [pending]. */
    private fun applyPick(pending: String?): Boolean {
        val exo = _player.value ?: return false
        val audio = audioOptions()
        var heard = audioLanguage()
        if (autoAudio && serverAudio.isEmpty()) {
            val choice = chooseAudio(preference, audio)
            if (choice is TrackChoice.Select) {
                find(choice.id, C.TRACK_TYPE_AUDIO)?.let { (group, i) -> overrideTrack(exo, group, i) }
                heard = audio.firstOrNull { it.id == choice.id }?.language
                Log.i(TAG, "Applied saved audio ${preference.audio} (track ${choice.id})")
            }
        }
        if (!autoText) return false
        // A subtitle that shows only over foreign audio waits until the audio's language is known.
        if (preference.subtitleWhenForeign && audio.isEmpty()) return false
        val text = options(C.TRACK_TYPE_TEXT)
        val shown = if (pending != null) textOption(pending, text) else text.firstOrNull { it.selected }
        return when (val choice = chooseSubtitle(preference, text, shown, heard)) {
            TrackChoice.Keep -> false
            TrackChoice.Off -> {
                if (C.TRACK_TYPE_TEXT !in exo.trackSelectionParameters.disabledTrackTypes) {
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                    Log.i(TAG, "Applied saved subtitles: off")
                }
                true
            }
            is TrackChoice.Select -> {
                val found = find(choice.id, C.TRACK_TYPE_TEXT) ?: return false
                showText(exo, found.first, found.second)
                Log.i(TAG, "Applied saved subtitle ${preference.subtitle} (track ${choice.id})")
                true
            }
        }
    }

    // The text option of the track with format id [id], or read from the file at [id].
    private fun textOption(id: String, options: List<MediaTrackOption>): MediaTrackOption? {
        val keys = tracks.groups.withIndex().filter { it.value.type == C.TRACK_TYPE_TEXT }.flatMap { (g, group) ->
            (0 until group.length).map { i -> "$g:$i" to group.getTrackFormat(i).id }
        }
        val n = matchTrack(keys.map { it.second }, id) ?: return null
        return options.firstOrNull { it.id == keys[n].first }
    }

    private fun showText(exo: ExoPlayer, group: Tracks.Group, index: Int) {
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)).build()
    }

    // Saves a pick the user made, off the main thread.
    private fun savePick(save: VideoTrackPicks.(Playable) -> Unit) {
        val item = item ?: return
        scope.launch(picksIo) { runCatching { trackPicks.save(item) }.onFailure { Log.w(TAG, "Track pick not saved: $it") } }
    }

    private fun userPickedAudio(language: String?) {
        if (language == null) {
            autoAudio = false
            return
        }
        preference = preference.copy(audio = language)
        savePick { pickedAudio(it, language) }
        Log.i(TAG, "Saved audio $language")
    }

    private fun userPickedSubtitle(language: String?, off: Boolean) {
        autoText = false
        if (off) {
            preference = preference.copy(subtitle = null, subtitlesOff = true, subtitleWhenForeign = false)
            savePick { pickedSubtitlesOff(it) }
        } else if (language != null) {
            preference = preference.copy(subtitle = language, subtitlesOff = false, subtitleWhenForeign = false)
            savePick { pickedSubtitle(it, language) }
        }
        Log.i(TAG, if (off || language != null) "Saved subtitle ${language ?: "off"}" else "Subtitle of unknown language picked, not saved")
    }

    private fun audioLanguage(): String? = serverAudio.firstOrNull { it.selected }?.language
        ?: tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.firstNotNullOfOrNull { group ->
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

    override fun playPause() = withPlayer { if (onDevice) remote?.playPause() else if (it.isPlaying) it.pause() else it.play() }

    override fun pause() = withPlayer { if (onDevice) remote?.pause() else it.pause() }

    override fun seekTo(positionMs: Long) = withPlayer {
        val known = if (onDevice) _state.value.durationMs else it.duration.takeIf { d -> d != C.TIME_UNSET }
        val to = positionMs.coerceIn(0, known ?: Long.MAX_VALUE)
        if (onDevice) {
            remote?.seekTo(to)
            lastRemote = lastRemote?.copy(positionMs = to, ended = false)
            publishCast()
        } else {
            it.seekTo(to)
        }
    }

    // Devices play at their own speed.
    override fun setSpeed(speed: Float) = withPlayer { if (!onDevice) it.setPlaybackSpeed(speed) }

    override fun selectAudio(id: String) = withPlayer { exo ->
        if (onDevice) return@withPlayer castSelect(audio = id)
        if (serverAudio.isNotEmpty()) {
            userPickedAudio(serverAudio.firstOrNull { it.id == id }?.language)
            return@withPlayer switchServerAudio(id)
        }
        val (group, index) = find(id, C.TRACK_TYPE_AUDIO) ?: return@withPlayer
        overrideTrack(exo, group, index)
        userPickedAudio(options(C.TRACK_TYPE_AUDIO).firstOrNull { it.id == id }?.language)
    }

    /** Picks a track on the device, or says why it can't; [text] is "" for no subtitle. */
    private fun castSelect(text: String? = null, audio: String? = null) {
        val map = trackMap ?: return
        val name = castDevice?.name ?: return
        if (audio != null) {
            val entry = map.audio(audio) ?: return
            if (entry.receiverId == null) return showNotice("$name plays the video's default audio track.")
            castAudio = entry.key
            userPickedAudio(entry.option.language)
        }
        if (text != null) {
            val entry = map.text(text.ifEmpty { null })
            if (text.isNotEmpty() && entry?.receiverId == null) return showNotice("This subtitle can't be shown on $name.")
            castText = entry?.key
            userPickedSubtitle(entry?.option?.language, off = entry == null)
        }
        remote?.selectTracks(map.text(castText)?.receiverId, map.audio(castAudio)?.receiverId)
        publishCast()
    }

    override fun selectSubtitle(id: String?) = withPlayer { exo ->
        if (onDevice) return@withPlayer castSelect(text = id ?: "")
        if (id == null) {
            pendingSubtitle = null
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            return@withPlayer userPickedSubtitle(null, off = true)
        }
        // An id from before a reload names no track now.
        val found = find(id, C.TRACK_TYPE_TEXT) ?: return@withPlayer
        pendingSubtitle = null
        showText(exo, found.first, found.second)
        userPickedSubtitle(options(C.TRACK_TYPE_TEXT).firstOrNull { it.id == id }?.language, off = false)
    }

    override suspend fun showSubtitle(path: String): Boolean = withContext(Dispatchers.Main) {
        val current = item ?: return@withContext false
        // Asking the server for the video again would end the conversion that plays.
        val (file, subtitles) = if (onServer) this@VideoSession.file to subtitleFiles(current) else playableSources(current)
        val exo = _player.value
        // The video may have closed or changed while the sources loaded.
        if (exo == null || item != current || file == null || subtitles.none { it.path == path }) return@withContext false
        this@VideoSession.file = file
        sidecars = subtitles
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        reload(exo, current, select = path, shown = path)
        userPickedSubtitle(subtitles.first { it.path == path }.language, off = false)
        if (onDevice) {
            castText = path
            remote?.updateSubtitles(castSubtitles(), show = path)
            publishCast()
        }
        true
    }

    override fun close() {
        playJob?.cancel()
        subtitleJob?.cancel()
        audioJob?.cancel()
        requested = null
        scope.launch {
            refresh()
            // Leaving the video ends its cast; the mirrored position is the one saved.
            dropCast(endDevice = true)
            release()
            item = null
            file = null
            onServer = false
            serverAudio = emptyList()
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
        // While a device plays, the paused player here must not overwrite what it mirrors.
        if (onDevice) return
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
            audioTracks = audioOptions(),
            subtitleTracks = options(C.TRACK_TYPE_TEXT),
            notice = notice,
            canRetry = error != null && onServer,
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
            Triple(language, format.label, format.selectionFlags and C.SELECTION_FLAG_FORCED != 0)
        }
        val labels = trackLabels(
            named.map { (language, label, _) -> language?.let { Locale.forLanguageTag(languageBase(it) ?: it).displayLanguage.takeIf(String::isNotBlank) } to label },
            if (type == C.TRACK_TYPE_AUDIO) "Track" else "Subtitles",
        )
        return found.mapIndexed { n, (g, i, group) ->
            // Media3 prefixes the ids of added files, so a sidecar's format id ends with its path.
            val id = group.getTrackFormat(i).id
            val path = if (type == C.TRACK_TYPE_TEXT) sidecars.firstOrNull { id?.endsWith(it.path) == true }?.path else null
            MediaTrackOption("$g:$i", labels[n], named[n].first, group.isTrackSelected(i), forced = named[n].third, path = path)
        }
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
            file to subtitleFiles(item)
        }

    // A downloaded file deleted since, as by clearing app data, is left out.
    private suspend fun subtitleFiles(item: Playable): List<MediaSource.Subtitle> = withContext(Dispatchers.IO) {
        library.sources(item.id).map { it.source }.filterIsInstance<MediaSource.Subtitle>().filter { !it.online || File(it.path).isFile }
    }

    private fun mediaItem(item: Playable, file: String, shown: String?): MediaItem =
        MediaItem.Builder().setUri(uriOf(file)).setMediaId(item.id.value)
            .setSubtitleConfigurations(subtitleEntries(sidecars, streamed, shown, preferredFlag()).map(::configOf)).build()

    /** Whether the preferred torrent subtitle is flagged to show; decided once tracks list the audio. */
    private fun preferredFlag(): Boolean {
        if (preference.decidesSubtitles) return false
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
        val http = DefaultHttpDataSource.Factory().setConnectTimeoutMs(10_000).setReadTimeoutMs(STREAM_READ_TIMEOUT_MS)
        val sources = DefaultMediaSourceFactory(DefaultDataSource.Factory(context, http)).experimentalParseSubtitlesDuringExtraction(false)
        return ExoPlayer.Builder(context, renderers, sources)
    }

    private fun uriOf(path: String): Uri = if (path.startsWith("/")) Uri.fromFile(File(path)) else Uri.parse(path)

    private companion object {
        const val TAG = "VideoSession"
        const val TICK_MS = 500L
        const val HANDOFF_WAIT_MS = 3_000L
        const val NOTICE_MS = 8_000L
        const val CATCH_UP_MS = 1_500L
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
