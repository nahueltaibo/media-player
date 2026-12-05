package ca.taibo.mediaplayer.desktop.video

import ca.taibo.mediaplayer.cast.CastSession
import ca.taibo.mediaplayer.cast.Casting
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.playback.MediaTrackOption
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.StreamSubtitle
import ca.taibo.mediaplayer.playback.TrackChoice
import ca.taibo.mediaplayer.playback.TrackPreference
import ca.taibo.mediaplayer.playback.VideoPlayback
import ca.taibo.mediaplayer.playback.VideoState
import ca.taibo.mediaplayer.playback.VideoTrackPicks
import ca.taibo.mediaplayer.playback.chooseAudio
import ca.taibo.mediaplayer.playback.chooseSubtitle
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
    /** Where a video with no file of the user's plays from: a cached file or a stream URL. Blocks. */
    private val streamUri: (MediaId) -> String? = { null },
    /** The subtitle files the video's torrent holds for it, as they download. */
    private val torrentSubtitles: (MediaId) -> Flow<List<StreamSubtitle>> = { emptyFlow() },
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
    private var playJob: Job? = null
    private var subtitleJob: Job? = null
    private var ticker: Job? = null

    // The video's subtitle files: beside it or downloaded, and from its torrent.
    private var sidecars: List<MediaSource.Subtitle> = emptyList()
    private var streamed: List<StreamSubtitle> = emptyList()

    // What each added subtitle was read from, by the path or URL mpv was given.
    private val added = mutableMapOf<String, Added>()

    private class Added(val language: String?, val forced: Boolean, val preferred: Boolean)

    // The saved pick, applied by language as tracks arrive, until the user picks for themselves.
    private var preference = TrackPreference()
    private var autoAudio = true
    private var autoText = true

    override fun play(item: Playable, startMs: Long) {
        playJob?.cancel()
        subtitleJob?.cancel()
        requested = item
        playJob = scope.launch {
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
            loaded = false
            added.clear()
            sidecars = subtitles
            val mpv = core() ?: return@launch
            if (file == null) {
                mpv.command("stop")
                _state.value = VideoState(item, error = "This video can't stream right now. Check the connection, or choose another version.")
                return@launch
            }
            mpv.set("start", if (startMs > 0) "%.3f".format(java.util.Locale.ROOT, startMs / 1000.0) else "none")
            mpv.set("speed", "1")
            mpv.set("pause", "no")
            val code = mpv.command("loadfile", file, "replace")
            if (code < 0) error = "This video can't play here (${mpv.errorText(code)})."
            _state.value = VideoState(item, positionMs = startMs, durationMs = item.durationMs, buffering = error == null, error = error)
            subtitleJob = scope.launch {
                torrentSubtitles(item.id).catch { e -> log("Torrent subtitles failed: $e") }.collect { addStreamed(item, it) }
            }
            startTicker()
        }
    }

    /** The mpv core, started on first use; null, with the reason shown, when libmpv is missing. */
    private fun core(): MpvCore? {
        core?.let { return it }
        return runCatching { MpvCore(mpvOptions) { event -> scope.launch { onEvent(event) } } }
            .onSuccess {
                core = it
                _renderer.value = it.renderer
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
                loaded = true
                addSubtitles()
                autoSelect()
            }
            Mpv.EVENT_END_FILE -> if (event.endReason == Mpv.END_FILE_REASON_ERROR && item != null) {
                error = "This video can't play here (${mpv.errorText(event.endError)})."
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
            val code = mpv.command("sub-add", s.path, "auto", if (s.online) "Online" else "File", s.language ?: "")
            if (code >= 0) added[s.path] = Added(s.language, forced = false, preferred = false) else log("Subtitle ${s.path} didn't load")
        }
        streamed.filter { it.url !in added }.forEach { s ->
            val code = mpv.command("sub-add", s.url, "auto", s.label, s.language ?: "")
            if (code >= 0) added[s.url] = Added(s.language, s.forced, s.preferred) else log("Torrent subtitle $s didn't load")
        }
    }

    private fun addStreamed(item: Playable, subtitles: List<StreamSubtitle>) {
        if (requested != item || this.item != item) return
        streamed = subtitles
        addSubtitles()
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
        val audio = options(tracks, "audio")
        var heard = audioLanguage(tracks)
        if (autoAudio) {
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

    private fun audioLanguage(tracks: List<MpvTrack>): String? = tracks.firstOrNull { it.type == "audio" && it.selected }?.language

    // The menu's options for mpv's tracks of [type], with what the app knows of the files it added.
    private fun options(tracks: List<MpvTrack>, type: String): List<MediaTrackOption> = trackOptions(
        tracks.filter { it.type == type }.map { t ->
            val file = t.externalFile?.let { added[it] }
            t.copy(language = t.language ?: file?.language, forced = t.forced || file?.forced == true)
        },
        if (type == "audio") "Track" else "Subtitles",
    )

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
        if (mpv.flag("eof-reached")) {
            // Ended: from the start again rather than sit at its end.
            mpv.command("seek", "0", "absolute")
            mpv.set("pause", "no")
        } else {
            mpv.command("cycle", "pause")
        }
    }

    override fun pause() = withCore { it.set("pause", "yes") }

    override fun seekTo(positionMs: Long) = withCore { mpv ->
        val duration = mpv.double("duration")?.let { (it * 1000).toLong() }
        val to = positionMs.coerceIn(0, duration ?: Long.MAX_VALUE)
        mpv.command("seek", "%.3f".format(java.util.Locale.ROOT, to / 1000.0), "absolute")
        // The screen shows the new spot at once; mpv reports it once it gets there.
        _state.value = _state.value.copy(positionMs = to, ended = false)
    }

    override fun setSpeed(speed: Float) = withCore { it.set("speed", speed.toString()) }

    override fun selectAudio(id: String) = withCore { mpv ->
        val tracks = mpv.tracks()
        mpv.set("aid", trackId(id))
        val language = options(tracks, "audio").firstOrNull { it.id == id }?.language
        if (language == null) {
            autoAudio = false
        } else {
            preference = preference.copy(audio = language)
            savePick { pickedAudio(it, language) }
        }
    }

    override fun selectSubtitle(id: String?) = withCore { mpv ->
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
        val (_, subtitles) = playableSources(current)
        if (item != current || !loaded) return@withContext false
        val subtitle = subtitles.firstOrNull { it.path == path } ?: return@withContext false
        sidecars = subtitles
        if (path !in added) {
            if (mpv.command("sub-add", path, "select", if (subtitle.online) "Online" else "File", subtitle.language ?: "") < 0) {
                return@withContext false
            }
            added[path] = Added(subtitle.language, forced = false, preferred = false)
        } else {
            mpv.tracks().firstOrNull { it.type == "sub" && it.externalFile == path }?.let { mpv.set("sid", it.id.toString()) }
        }
        autoText = false
        subtitle.language?.let { language ->
            preference = preference.copy(subtitle = language, subtitlesOff = false, subtitleWhenForeign = false)
            savePick { pickedSubtitle(it, language) }
        }
        refresh()
        true
    }

    override fun close() {
        playJob?.cancel()
        subtitleJob?.cancel()
        requested = null
        scope.launch {
            // The last position goes out first, so it is the one saved.
            refresh()
            ticker?.cancel()
            core?.command("stop")
            core?.renderer?.clear()
            item = null
            loaded = false
            added.clear()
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
            }
        }
    }

    private fun refresh() {
        val mpv = core ?: return
        val item = item ?: return
        val tracks = if (loaded) mpv.tracks() else emptyList()
        val paused = mpv.flag("pause")
        val ended = loaded && mpv.flag("eof-reached")
        val waiting = mpv.flag("paused-for-cache") || mpv.flag("seeking") || (!loaded && error == null)
        val position = mpv.double("time-pos")?.let { (it * 1000).toLong() }
        _state.value = VideoState(
            item = item,
            playing = loaded && !paused && !ended && !waiting && error == null,
            positionMs = position ?: _state.value.positionMs,
            durationMs = mpv.double("duration")?.let { (it * 1000).toLong() } ?: item.durationMs,
            buffering = waiting && error == null,
            ended = ended,
            error = error,
            speed = mpv.double("speed")?.toFloat() ?: 1f,
            audioTracks = options(tracks, "audio"),
            subtitleTracks = options(tracks, "sub"),
        )
    }

    /** The video's own file, else its cached file or stream, and the subtitle files it can show. */
    private suspend fun playableSources(item: Playable): Pair<String?, List<MediaSource.Subtitle>> = withContext(Dispatchers.IO) {
        val sources = library.sources(item.id).map { it.source }
        val file = sources.firstNotNullOfOrNull { it as? MediaSource.UserFile }?.path
            ?: runCatching { streamUri(item.id) }.getOrNull()
        // A downloaded file deleted since is left out.
        file to sources.filterIsInstance<MediaSource.Subtitle>().filter { !it.online || File(it.path).isFile }
    }

    private companion object {
        const val TICK_MS = 250L
        const val HANDOFF_WAIT_MS = 3_000L
    }
}

/** mpv's track id from a menu option's id, such as `3` from `sub:3`. */
internal fun trackId(optionId: String): String = optionId.substringAfter(':')

/**
 * The menu's options for one type's tracks, in mpv's order, labelled with the language's name and
 * the track's own title, else [unnamed] numbered, as in "Track 1".
 */
internal fun trackOptions(tracks: List<MpvTrack>, unnamed: String): List<MediaTrackOption> =
    tracks.mapIndexed { n, t ->
        val language = t.language?.takeIf { it.isNotBlank() && it != "und" }
        val name = language?.let { java.util.Locale.forLanguageTag(it).displayLanguage.takeIf(String::isNotBlank) ?: it }
        val label = listOfNotNull(name, t.title?.takeIf { it.isNotBlank() && it != name }).joinToString(" · ").ifEmpty { "$unnamed ${n + 1}" }
        MediaTrackOption("${t.type}:${t.id}", label, language, t.selected, forced = t.forced)
    }

/**
 * Whether the preferred subtitle, in [subtitle]'s language, shows by itself: not when the audio
 * is already in that language. Audio of unknown language counts as another language.
 */
internal fun showsPreferred(audio: String?, subtitle: String?): Boolean =
    ca.taibo.mediaplayer.playback.languageBase(audio) == null || !ca.taibo.mediaplayer.playback.sameLanguage(audio, subtitle)
