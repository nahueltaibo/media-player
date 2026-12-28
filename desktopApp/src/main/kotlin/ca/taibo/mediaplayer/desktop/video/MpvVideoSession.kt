package ca.taibo.mediaplayer.desktop.video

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
import ca.taibo.mediaplayer.playback.MediaTrackOption
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.SERVER_STOPPED
import ca.taibo.mediaplayer.playback.ServerStream
import ca.taibo.mediaplayer.playback.StreamSubtitle
import ca.taibo.mediaplayer.playback.subtitleTitle
import ca.taibo.mediaplayer.playback.TrackChoice
import ca.taibo.mediaplayer.playback.TrackPreference
import ca.taibo.mediaplayer.playback.VideoPlayback
import ca.taibo.mediaplayer.playback.VideoState
import ca.taibo.mediaplayer.playback.VideoTrackPicks
import ca.taibo.mediaplayer.playback.chooseAudio
import ca.taibo.mediaplayer.playback.chooseSubtitle
import ca.taibo.mediaplayer.playback.languageBase
import ca.taibo.mediaplayer.playback.cutShort
import ca.taibo.mediaplayer.ui.app.ZoomControl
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

/**
 * The desktop's video player: movies and episodes through libmpv, apart from the music player.
 * Music pauses when a video starts, as on Android. Audio and subtitle picks are kept per movie
 * or show the same way, and torrent subtitles are added as they download, without a reload.
 *
 * mpv loads on the first video, so the app runs without it; the video then says what's missing.
 * Everything that touches the session's state runs on one lane, in order.
 */
class MpvVideoSession(
    private val library: MediaLibrary,
    private val music: Player,
    private val casting: Casting?,
    /** Where a video with no file of the user's plays from: a cached file, their server or a stream URL. Blocks. */
    private val streamUri: (MediaId) -> String? = { null },
    /** The subtitle files the video's torrent holds for it, as they download, or the user's server's. */
    private val streamSubtitles: (MediaId) -> Flow<List<StreamSubtitle>> = { emptyFlow() },
    /** The user's server, for the [streamUri]s that are its. */
    private val server: ServerStream? = null,
    private val log: (String) -> Unit = { System.err.println("Video: $it") },
    /** mpv options over the player's own, for tests. */
    private val mpvOptions: Map<String, String> = emptyMap(),
) : VideoPlayback {
    private val lane = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + lane)
    private val _state = MutableStateFlow(VideoState())
    override val state: StateFlow<VideoState> = _state.asStateFlow()
    private val trackPicks = VideoTrackPicks(library)

    private var core: MpvCore? = null
    private val _renderer = MutableStateFlow<MpvRenderer?>(null)

    /** Draws the open video; null until mpv has started. */
    internal val renderer: StateFlow<MpvRenderer?> = _renderer.asStateFlow()

    private var item: Playable? = null
    private var requested: Playable? = null
    private var loaded = false
    private var error: String? = null
    private var onServer = false

    // The server's URL that plays, and the audio it can send when it converts the video.
    private var serverUrl: String? = null
    private var serverAudio: List<MediaTrackOption> = emptyList()

    // Where the video is: mpv reports the end once its connection breaks. A seek counts as there until it lands.
    private var spotMs = 0L
    private var seekingToMs: Long? = null
    private var playJob: Job? = null
    private var subtitleJob: Job? = null
    private var ticker: Job? = null
    private var ticks = 0
    private var lastSpot: Double? = null
    private val bars = BlackBars()
    private val _fill = MutableStateFlow(false)

    /** Fit shows the whole picture; fill covers the screen and cuts off what overflows. Kept across videos. */
    val zoom: ZoomControl = object : ZoomControl {
        override val fill: StateFlow<Boolean> = _fill.asStateFlow()

        override fun toggle() {
            _fill.value = !_fill.value
            scope.launch { applyZoom() }
        }
    }

    private fun applyZoom() {
        core?.set("panscan", if (_fill.value) "1.0" else "0.0")
    }

    // The video's subtitle files: beside it or downloaded, and from its torrent.
    private var sidecars: List<MediaSource.Subtitle> = emptyList()
    private var streamed: List<StreamSubtitle> = emptyList()

    // What each added subtitle was read from, by the path or URL mpv was given.
    private val added = mutableMapOf<String, Added>()

    // The files mpv is still reading, by the userdata it answers with.
    private val adding = mutableMapOf<Long, String>()
    private var nextAsync = MpvCore.FIRST_ASYNC

    private class Added(val language: String?, val forced: Boolean, val preferred: Boolean)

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

    // The saved pick, applied by language as tracks arrive, until the user picks for themselves.
    private var preference = TrackPreference()
    private var autoAudio = true
    private var autoText = true

    override fun play(item: Playable, startMs: Long) {
        playJob?.cancel()
        subtitleJob?.cancel()
        requested = item
        playJob = scope.launch {
            // Finding a torrent's stream can take a while: the screen shows the new video loading
            // at once. The last spot of the one playing goes out first, so it is the one saved.
            val wasServers = _state.value.item == item && onServer
            if (this@MpvVideoSession.item != item) {
                refresh()
                core?.renderer?.clear()
                onServer = wasServers
            }
            ticker?.cancel()
            // Also when the same one is tried again: mpv would keep it paused at the end it took it for.
            if (!onDevice) core?.command("stop")
            this@MpvVideoSession.item = null
            loaded = false
            _state.value = VideoState(item, positionMs = startMs, durationMs = item.durationMs, buffering = true, castingTo = _state.value.castingTo)
            stopMusic()
            streamed = emptyList()
            preference = TrackPreference()
            autoAudio = true
            autoText = true
            val (file, subtitles) = playableSources(item)
            preference = runCatching { trackPicks.preferenceFor(item) }.onFailure { log("Track picks unreadable: $it") }.getOrNull()
                ?: TrackPreference()
            this@MpvVideoSession.item = item
            error = null
            sidecars = subtitles
            spotMs = startMs
            onServer = if (file == null) wasServers else server?.serves(file) == true
            val mpv = core() ?: return@launch
            if (file == null) {
                dropCast(endDevice = true)
                mpv.command("stop")
                error = if (onServer) SERVER_STOPPED else "This video can't stream right now. Check the connection, or choose another version."
                _state.value = VideoState(item, positionMs = startMs, durationMs = item.durationMs, error = error, canRetry = onServer)
                return@launch
            }
            val url = if (onServer) withPreferredAudio(file) else file
            serverUrl = url.takeIf { onServer }
            serverAudio = if (onServer) server?.audio(url).orEmpty() else emptyList()
            mpv.set("speed", "1")
            mpv.set("sub-delay", "0")
            mpv.set("pause", "no")
            // A video opened while casting, such as the next episode, goes to the same device.
            val device = castDevice
            if (device != null) mpv.set("pause", "yes")
            load(mpv, url, startMs)
            _state.value = VideoState(item, positionMs = startMs, durationMs = item.durationMs, buffering = error == null, error = error)
            if (device != null) {
                // The old video's controller is gone: late subtitles wait for the new one.
                remote = null
                castText = null
                castAudio = null
                lastRemote = RemoteVideoState(startMs, item.durationMs, playing = true, buffering = true, ended = false)
                if (onDevice) publishCast()
                startCast(device, startMs, play = true)
            }
            subtitleJob = scope.launch {
                streamSubtitles(item.id).catch { e -> log("Streamed subtitles failed: $e") }.collect { addStreamed(item, it) }
            }
            startTicker()
        }
    }

    private fun load(mpv: MpvCore, url: String, startMs: Long) {
        added.clear()
        adding.clear()
        loaded = false
        spotMs = startMs
        seekingToMs = null
        mpv.set("start", if (startMs > 0) seconds(startMs) else "none")
        val code = mpv.command("loadfile", url, "replace")
        if (code < 0) error = "This video can't play here (${mpv.errorText(code)})."
    }

    private fun seconds(ms: Long) = "%.3f".format(java.util.Locale.ROOT, ms / 1000.0)

    /** [url], or the one that has the server send the audio in the saved pick's language. */
    private suspend fun withPreferredAudio(url: String): String {
        val server = server ?: return url
        val choice = chooseAudio(preference, server.audio(url)) as? TrackChoice.Select ?: return url
        return withContext(Dispatchers.IO) { server.withAudio(url, choice.id) } ?: url
    }

    /** Has the server send the audio track [id] instead: the video loads again where it is. */
    private fun switchServerAudio(id: String, positionMs: Long = spotMs) {
        val server = server ?: return
        val from = serverUrl ?: return
        val item = item ?: return
        if (serverAudio.firstOrNull { it.selected }?.id == id) return
        playJob?.cancel()
        playJob = scope.launch {
            val url = withContext(Dispatchers.IO) { server.withAudio(from, id) } ?: return@launch showNotice("Your server couldn't change the audio.")
            val mpv = core ?: return@launch
            if (this@MpvVideoSession.item != item) return@launch
            serverUrl = url
            serverAudio = server.audio(url)
            // The subtitle shown is found again by its language.
            autoText = true
            load(mpv, url, positionMs)
            refresh()
        }
    }

    private fun audioOptions(tracks: List<MpvTrack>): List<MediaTrackOption> = serverAudio.ifEmpty { options(tracks, "audio") }

    /** The mpv core, started on first use; null, with the reason shown, when libmpv is missing. */
    private fun core(): MpvCore? {
        core?.let { return it }
        return runCatching { MpvCore(mpvOptions) { event -> scope.launch { onEvent(event) } } }
            .onSuccess {
                core = it
                _renderer.value = it.renderer
                applyZoom()
            }
            .onFailure {
                log("mpv didn't start: $it")
                _state.value = VideoState(item, error = "Video needs libmpv, which didn't load (${it.cause?.message ?: it.message}).")
            }
            .getOrNull()
    }

    private fun onEvent(event: MpvEvent) {
        val mpv = core ?: return
        when (event.id) {
            Mpv.EVENT_FILE_LOADED -> {
                // The start position was for this file only.
                mpv.set("start", "none")
                // A new file gets a fresh detector; the last one's crop goes.
                bars.reset()
                mpv.set("video-crop", BlackBars.NONE)
                loaded = true
                addSubtitles()
                autoSelect()
            }
            Mpv.EVENT_END_FILE -> if (event.endReason == Mpv.END_FILE_REASON_ERROR && item != null) {
                error = if (onServer) SERVER_STOPPED else "This video can't play here (${mpv.errorText(event.endError)})."
            }
            Mpv.EVENT_PLAYBACK_RESTART -> if (!mpv.flag("eof-reached")) seekingToMs = null
            Mpv.EVENT_COMMAND_REPLY -> adding.remove(event.userdata)?.let { url ->
                if (event.error < 0) {
                    added.remove(url)
                    log("A streamed subtitle didn't load (${mpv.errorText(event.error)})")
                }
            }
            Mpv.EVENT_PROPERTY_CHANGE -> if (event.userdata == MpvCore.TRACKS_CHANGED && loaded) autoSelect()
        }
        refresh()
    }

    /** Adds the subtitle files not added yet: sidecars and downloaded ones, then the torrent's. */
    private fun addSubtitles() {
        val mpv = core ?: return
        if (!loaded) return
        sidecars.filter { it.path !in added }.forEach { s ->
            val code = mpv.command("sub-add", s.path, "auto", subtitleTitle(s.path, s.online), s.language ?: "")
            if (code >= 0) added[s.path] = Added(s.language, forced = false, preferred = false) else log("Subtitle ${s.path} didn't load")
        }
        streamed.filter { it.url !in added }.forEach { s ->
            // Not waited for: one that is slow to come would hold up every control.
            val userdata = nextAsync++
            if (mpv.commandAsync(userdata, "sub-add", s.url, "auto", s.label, s.language ?: "") >= 0) {
                adding[userdata] = s.url
                added[s.url] = Added(s.language, s.forced, s.preferred)
            }
        }
    }

    private fun addStreamed(item: Playable, subtitles: List<StreamSubtitle>) {
        if (requested != item || this.item != item) return
        streamed = subtitles
        addSubtitles()
        // A device that takes subtitles as it plays gets them now; others with the next cast.
        if (onDevice) remote?.updateSubtitles(castSubtitles())
        autoSelect()
        refresh()
    }

    /**
     * Shows the saved pick's languages among the tracks there are now, else the torrent's
     * preferred subtitle when the audio isn't in its language. A pick the user made stays.
     */
    private fun autoSelect() {
        val mpv = core ?: return
        val tracks = mpv.tracks()
        val audio = audioOptions(tracks)
        var heard = audio.firstOrNull { it.selected }?.language
        if (autoAudio && serverAudio.isEmpty()) {
            val choice = chooseAudio(preference, audio)
            if (choice is TrackChoice.Select) {
                mpv.set("aid", trackId(choice.id))
                heard = audio.firstOrNull { it.id == choice.id }?.language
            }
        }
        if (!autoText) return
        // A subtitle that shows only over foreign audio waits until the audio's language is known.
        if (preference.subtitleWhenForeign && audio.isEmpty()) return
        val text = options(tracks, "sub")
        val shown = text.firstOrNull { it.selected }
        when (val choice = chooseSubtitle(preference, text, shown, heard)) {
            TrackChoice.Off -> mpv.set("sid", "no")
            is TrackChoice.Select -> mpv.set("sid", trackId(choice.id))
            TrackChoice.Keep -> if (shown == null && !preference.decidesSubtitles) {
                val preferred = tracks.firstOrNull { it.type == "sub" && it.externalFile?.let { f -> added[f]?.preferred } == true }
                if (preferred != null && showsPreferred(heard, preferred.language ?: added[preferred.externalFile]?.language)) {
                    mpv.set("sid", preferred.id.toString())
                }
            }
        }
    }

    // The menu's options for mpv's tracks of [type], with what the app knows of the files it added.
    private fun options(tracks: List<MpvTrack>, type: String): List<MediaTrackOption> {
        val ofType = tracks.filter { it.type == type }
        // mpv may spell a path apart from the library, as with mixed slashes on Windows.
        val files = sidecars.associateBy({ samePath(it.path) }, { it.path })
        return trackOptions(
            ofType.map { t ->
                val file = t.externalFile?.let { added[it] }
                t.copy(language = t.language ?: file?.language, forced = t.forced || file?.forced == true)
            },
            if (type == "audio") "Track" else "Subtitles",
        ).mapIndexed { n, option -> option.copy(path = ofType[n].externalFile?.let { files[samePath(it)] }) }
    }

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

    override fun playPause() = withCore { mpv ->
        if (onDevice) {
            remote?.playPause()
        } else if (mpv.flag("eof-reached")) {
            // Ended: from the start again rather than sit at its end.
            mpv.command("seek", "0", "absolute")
            mpv.set("pause", "no")
        } else {
            mpv.command("cycle", "pause")
        }
    }

    override fun pause() = withCore { if (onDevice) remote?.pause() else it.set("pause", "yes") }

    override fun seekTo(positionMs: Long) = withCore { mpv ->
        val duration = mpv.double("duration")?.let { (it * 1000).toLong() }
        val to = positionMs.coerceIn(0, duration ?: Long.MAX_VALUE)
        if (onDevice) {
            remote?.seekTo(to)
            lastRemote = lastRemote?.copy(positionMs = to, ended = false)
            publishCast()
            return@withCore
        }
        seekingToMs = to
        spotMs = to
        mpv.command("seek", seconds(to), "absolute")
        // The screen shows the new spot at once; mpv reports it once it gets there.
        _state.value = _state.value.copy(positionMs = to, ended = false)
    }

    // Devices play at their own speed.
    override fun setSpeed(speed: Float) = withCore { if (!onDevice) it.set("speed", speed.toString()) }

    override val subtitleDelaySupported: Boolean get() = true

    // Cast devices keep the subtitle's own timing.
    override fun setSubtitleDelay(delayMs: Long) = withCore {
        if (!onDevice) it.set("sub-delay", "%.3f".format(java.util.Locale.ROOT, delayMs.coerceIn(-MAX_SUB_DELAY_MS, MAX_SUB_DELAY_MS) / 1000.0))
    }

    override fun selectAudio(id: String) = withCore { mpv ->
        if (onDevice) return@withCore castSelect(audio = id)
        val language = audioOptions(mpv.tracks()).firstOrNull { it.id == id }?.language
        if (serverAudio.isEmpty()) mpv.set("aid", trackId(id)) else switchServerAudio(id)
        if (language == null) {
            autoAudio = false
        } else {
            preference = preference.copy(audio = language)
            savePick { pickedAudio(it, language) }
        }
    }

    override fun selectSubtitle(id: String?) = withCore { mpv ->
        if (onDevice) return@withCore castSelect(text = id ?: "")
        autoText = false
        if (id == null) {
            mpv.set("sid", "no")
            preference = preference.copy(subtitle = null, subtitlesOff = true, subtitleWhenForeign = false)
            savePick { pickedSubtitlesOff(it) }
            return@withCore
        }
        val language = options(mpv.tracks(), "sub").firstOrNull { it.id == id }?.language
        mpv.set("sid", trackId(id))
        if (language != null) {
            preference = preference.copy(subtitle = language, subtitlesOff = false, subtitleWhenForeign = false)
            savePick { pickedSubtitle(it, language) }
        }
    }

    override suspend fun showSubtitle(path: String): Boolean = withContext(lane) {
        val current = item ?: return@withContext false
        val mpv = core ?: return@withContext false
        val subtitles = subtitleFiles(current)
        if (item != current || !loaded) return@withContext false
        val subtitle = subtitles.firstOrNull { it.path == path } ?: return@withContext false
        sidecars = subtitles
        if (path !in added) {
            if (mpv.command("sub-add", path, "select", subtitleTitle(path, subtitle.online), subtitle.language ?: "") < 0) {
                return@withContext false
            }
            added[path] = Added(subtitle.language, forced = false, preferred = false)
        } else {
            // Read again, since the file may have changed, as when its timing was fixed. Removed and
            // added rather than reloaded, as sub-reload drops the track's title.
            mpv.tracks().firstOrNull { it.type == "sub" && it.externalFile?.let(::samePath) == samePath(path) }?.let {
                mpv.command("sub-remove", it.id.toString())
            }
            mpv.command("sub-add", path, "select", subtitleTitle(path, subtitle.online), subtitle.language ?: "")
        }
        autoText = false
        subtitle.language?.let { language ->
            preference = preference.copy(subtitle = language, subtitlesOff = false, subtitleWhenForeign = false)
            savePick { pickedSubtitle(it, language) }
        }
        if (onDevice) {
            castText = path
            remote?.updateSubtitles(castSubtitles(), show = path)
            publishCast()
        }
        refresh()
        true
    }

    override fun close() {
        playJob?.cancel()
        subtitleJob?.cancel()
        requested = null
        scope.launch {
            // The last position goes out first, so it is the one saved; while casting, the device's.
            refresh()
            // Leaving the video ends its cast.
            dropCast(endDevice = true)
            ticker?.cancel()
            core?.command("stop")
            core?.renderer?.clear()
            item = null
            loaded = false
            added.clear()
            adding.clear()
            serverUrl = null
            serverAudio = emptyList()
            onServer = false
            sidecars = emptyList()
            streamed = emptyList()
            _state.value = VideoState()
        }
    }

    /** Stops mpv for good, as the app quits. */
    fun shutdown() {
        runCatching { core?.close() }
        core = null
    }

    private fun withCore(block: (MpvCore) -> Unit) {
        scope.launch {
            val mpv = core ?: return@launch
            if (item == null) return@launch
            block(mpv)
            refresh()
        }
    }

    private fun savePick(save: VideoTrackPicks.(Playable) -> Unit) {
        val item = item ?: return
        scope.launch { runCatching { trackPicks.save(item) }.onFailure { log("Track pick not saved: $it") } }
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                delay(TICK_MS)
                refresh()
                nudgeIfStuck()
                if (++ticks % BARS_EVERY_TICKS == 0 && loaded && !onDevice) core?.let(bars::check)
            }
        }
    }

    // Playing, yet at the same spot as a tick ago.
    private fun nudgeIfStuck() {
        val mpv = core ?: return
        val at = mpv.double("time-pos")
        if (loaded && !onDevice && at == lastSpot && !mpv.flag("pause") && !mpv.flag("eof-reached")) mpv.nudge()
        lastSpot = at
    }

    private fun refresh() {
        // While a device plays, the paused player here must not overwrite what it mirrors.
        if (onDevice) return publishCast()
        val mpv = core ?: return
        val item = item ?: return
        val tracks = if (loaded) mpv.tracks() else emptyList()
        val paused = mpv.flag("pause")
        val position = mpv.double("time-pos")?.let { (it * 1000).toLong() }
        val duration = mpv.double("duration")?.let { (it * 1000).toLong() }
        // Read after the position, which jumps to the end with it.
        var ended = loaded && mpv.flag("eof-reached")
        if (!ended && loaded && error == null) (seekingToMs ?: position)?.let { spotMs = it }
        // mpv takes a connection that breaks for the end of the file; the next episode must not start.
        if (ended && onServer && cutShort(spotMs, duration)) {
            ended = false
            error = SERVER_STOPPED
        }
        val waiting = mpv.flag("paused-for-cache") || mpv.flag("seeking") || (!loaded && error == null)
        _state.value = VideoState(
            item = item,
            playing = loaded && !paused && !ended && !waiting && error == null,
            positionMs = if (error != null || position == null) spotMs else position,
            durationMs = duration ?: item.durationMs,
            buffering = waiting && error == null,
            ended = ended,
            error = error,
            speed = mpv.double("speed")?.toFloat() ?: 1f,
            subtitleDelayMs = mpv.double("sub-delay")?.let { Math.round(it * 1000) } ?: 0,
            audioTracks = audioOptions(tracks),
            subtitleTracks = options(tracks, "sub"),
            notice = notice,
            canRetry = error != null && onServer,
        )
    }

    /**
     * Plays the open video on [device] from where it is, with the shown subtitle. Until the
     * device takes it, it plays on here; if the device can't, it stays here with a notice.
     */
    fun castTo(device: CastDevice) {
        scope.launch {
            val mpv = core ?: return@launch
            if (item == null || !loaded) return@launch
            val here = !onDevice
            if (here) {
                val tracks = mpv.tracks()
                castText = shownTextKey(tracks)
                castAudio = audioOptions(tracks).firstOrNull { it.selected }?.id
            }
            val position = if (here) mpv.double("time-pos")?.let { (it * 1000).toLong() } ?: 0 else _state.value.positionMs
            val playing = if (here) !mpv.flag("pause") else _state.value.playing
            startCast(device, position, playing)
        }
    }

    private fun startCast(device: CastDevice, startMs: Long, play: Boolean) {
        val cast = casting ?: return
        val item = item ?: return
        val gen = ++castGen
        castDevice = device
        val subtitles = castSubtitles()
        val shown = castText?.takeIf { key -> subtitles.any { it.id == key } }
        cast.castVideo(device, VideoCast(item.id, videoMeta(item), subtitles, startMs, play, shown, listener(gen)))
    }

    private fun listener(gen: Int) = object : VideoCastListener {
        override fun onStarted(controller: RemoteVideoController, media: RemoteMedia) = onLane(gen) { castStarted(controller, media) }

        override fun onState(state: RemoteVideoState) = onLane(gen) {
            lastRemote = state
            if (onDevice) publishCast()
        }

        override fun onTracks(tracks: List<ReceiverTrack>) = onLane(gen) {
            receiverTracks = tracks
            remap()
            applyCastTracks()
        }

        override fun onMedia(media: RemoteMedia) = onLane(gen) {
            castMedia = media
            remap()
        }

        override fun onReturned(positionMs: Long, playing: Boolean, message: String?) = onLane(gen) { castReturned(positionMs, playing, message) }
    }

    // Casting calls back on its own threads; the session's state lives on the lane.
    private fun onLane(gen: Int, block: () -> Unit) {
        scope.launch { if (gen == castGen) block() }
    }

    private fun castStarted(controller: RemoteVideoController, media: RemoteMedia) {
        val mpv = core ?: return
        remote = controller
        castMedia = media
        receiverTracks = emptyList()
        // Set first, so the state mirrors the device from here on.
        onDevice = true
        mpv.set("pause", "yes")
        if (lastRemote == null) {
            lastRemote = RemoteVideoState(_state.value.positionMs, _state.value.durationMs, _state.value.playing, buffering = true, ended = false)
        }
        remap()
        publishCast()
    }

    private fun castReturned(positionMs: Long, playing: Boolean, message: String?) {
        val wasOnDevice = onDevice
        val text = castText
        val audio = castAudio
        resetCast()
        message?.let { showNotice("$it. Playing on this computer.") }
        val mpv = core ?: return
        if (wasOnDevice && item != null) {
            // The player here picks up where the device was, with the tracks picked there.
            seekingToMs = positionMs
            spotMs = positionMs
            mpv.command("seek", seconds(positionMs), "absolute")
            if (serverAudio.isEmpty()) audio?.let { mpv.set("aid", trackId(it)) }
            if (text == null) {
                mpv.set("sid", "no")
            } else {
                val track = mpv.tracks().firstOrNull { it.type == "sub" && (it.externalFile?.let(::fileKey) == text || "sub:${it.id}" == text) }
                track?.let { mpv.set("sid", it.id.toString()) }
            }
            mpv.set("pause", if (playing) "no" else "yes")
            if (serverAudio.isNotEmpty()) audio?.let { switchServerAudio(it, positionMs) }
        }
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
            refresh()
        }
        refresh()
    }

    /** The state while the device plays: its position and play state, the tracks as the map has them. */
    private fun publishCast() {
        // Between videos, while the next one finds its stream, the screen keeps its loading state.
        if (item == null) return
        val remote = lastRemote ?: return
        val name = castDevice?.name ?: return
        val map = trackMap
        _state.value = VideoState(
            item = item,
            playing = remote.playing,
            positionMs = remote.positionMs,
            durationMs = remote.durationMs ?: _state.value.durationMs ?: item?.durationMs,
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
        val tracks = core?.tracks().orEmpty()
        trackMap = TrackMap.build(audioOptions(tracks), textOptionsWithFiles(tracks), media.subtitles, receiverTracks)
        if (onDevice) publishCast()
    }

    // Shows on the device the tracks picked here, now that it lists its own.
    private fun applyCastTracks() {
        val map = trackMap ?: return
        val text = map.text(castText)?.receiverId
        val audio = map.audio(castAudio)?.receiverId
        if (text != null || audio != null) remote?.selectTracks(text, audio)
    }

    /** Picks a track on the device, or says why it can't; [text] is "" for no subtitle. */
    private fun castSelect(text: String? = null, audio: String? = null) {
        val map = trackMap ?: return
        val name = castDevice?.name ?: return
        if (audio != null) {
            val entry = map.audio(audio) ?: return
            if (entry.receiverId == null) return showNotice("$name plays the video's default audio track.")
            castAudio = entry.key
            entry.option.language?.let { language ->
                preference = preference.copy(audio = language)
                savePick { pickedAudio(it, language) }
            }
        }
        if (text != null) {
            val entry = map.text(text.ifEmpty { null })
            if (text.isNotEmpty() && entry?.receiverId == null) return showNotice("This subtitle can't be shown on $name.")
            castText = entry?.key
            autoText = false
            val language = entry?.option?.language
            if (entry == null) {
                preference = preference.copy(subtitle = null, subtitlesOff = true, subtitleWhenForeign = false)
                savePick { pickedSubtitlesOff(it) }
            } else if (language != null) {
                preference = preference.copy(subtitle = language, subtitlesOff = false, subtitleWhenForeign = false)
                savePick { pickedSubtitle(it, language) }
            }
        }
        remote?.selectTracks(map.text(castText)?.receiverId, map.audio(castAudio)?.receiverId)
        publishCast()
    }

    /** The subtitle files a device can be given: sidecars and downloaded ones, then the torrent's. */
    private fun castSubtitles(): List<SubtitleSource> =
        sidecars.map { s ->
            SubtitleSource(s.path, s.path, s.language, subtitleTitle(s.path, s.online), s.path.lowercase().endsWith(".vtt"))
        } + streamed.map { s -> SubtitleSource(s.id, s.url, s.language, s.label, s.vtt, loopback = true) }

    // The id a cast knows a subtitle file by, from the path or URL mpv was given.
    private fun fileKey(file: String): String = streamed.firstOrNull { it.url == file }?.id ?: file

    /** The subtitle options, each with the id of the file it was read from, or null when in the video. */
    private fun textOptionsWithFiles(tracks: List<MpvTrack>): List<Pair<MediaTrackOption, String?>> {
        val files = tracks.filter { it.type == "sub" }.associate { "sub:${it.id}" to it.externalFile?.let(::fileKey) }
        return options(tracks, "sub").map { it to files[it.id] }
    }

    // The shown subtitle as a cast keeps it: its file's id, else its option's id.
    private fun shownTextKey(tracks: List<MpvTrack>): String? {
        val shown = textOptionsWithFiles(tracks).firstOrNull { it.first.selected } ?: return null
        return shown.second ?: shown.first.id
    }

    private fun videoMeta(item: Playable): VideoMeta {
        // Only web artwork: a device can't read this computer's files.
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

    /** The video's own file, else its cached file or stream, and the subtitle files it can show. */
    private suspend fun playableSources(item: Playable): Pair<String?, List<MediaSource.Subtitle>> = withContext(Dispatchers.IO) {
        val sources = library.sources(item.id).map { it.source }
        val file = sources.firstNotNullOfOrNull { it as? MediaSource.UserFile }?.path
            ?: runCatching { streamUri(item.id) }.getOrNull()
        file to subtitleFiles(item)
    }

    // A downloaded file deleted since is left out.
    private suspend fun subtitleFiles(item: Playable): List<MediaSource.Subtitle> = withContext(Dispatchers.IO) {
        library.sources(item.id).map { it.source }.filterIsInstance<MediaSource.Subtitle>().filter { !it.online || File(it.path).isFile }
    }

    private companion object {
        const val TICK_MS = 250L

        // Black bars are looked for once a second.
        const val BARS_EVERY_TICKS = 4
        const val HANDOFF_WAIT_MS = 3_000L
        const val NOTICE_MS = 8_000L
    }
}

/** [path] in one spelling, to compare paths mpv reports with the library's. */
internal fun samePath(path: String): String = runCatching { File(path).absoluteFile.normalize().path }.getOrDefault(path)

/** mpv's track id from a menu option's id, such as `3` from `sub:3`. */
internal fun trackId(optionId: String): String = optionId.substringAfter(':')

/**
 * The menu's options for one type's tracks, in mpv's order, labelled with the language's name and
 * the track's own title, else [unnamed] numbered, as in "Track 1".
 */
internal fun trackOptions(tracks: List<MpvTrack>, unnamed: String): List<MediaTrackOption> =
    tracks.mapIndexed { n, t ->
        val language = t.language?.takeIf { it.isNotBlank() && it != "und" }
        val name = language?.let { java.util.Locale.forLanguageTag(languageBase(it) ?: it).displayLanguage.takeIf(String::isNotBlank) ?: it }
        val label = listOfNotNull(name, t.title?.takeIf { it.isNotBlank() && it != name }).joinToString(" · ").ifEmpty { "$unnamed ${n + 1}" }
        MediaTrackOption("${t.type}:${t.id}", label, language, t.selected, forced = t.forced)
    }

/**
 * Whether the preferred subtitle, in [subtitle]'s language, shows by itself: not when the audio
 * is already in that language. Audio of unknown language counts as another language.
 */
internal fun showsPreferred(audio: String?, subtitle: String?): Boolean =
    ca.taibo.mediaplayer.playback.languageBase(audio) == null || !ca.taibo.mediaplayer.playback.sameLanguage(audio, subtitle)

/** The furthest subtitles move either way; a bigger gap means a subtitle for another cut. */
private const val MAX_SUB_DELAY_MS = 600_000L
