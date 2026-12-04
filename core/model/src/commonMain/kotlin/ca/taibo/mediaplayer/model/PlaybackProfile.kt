package ca.taibo.mediaplayer.model

/** What the player does after an item ends. */
enum class NextItem {
    /** The next track starts with no gap. */
    Gapless,

    /** A card counts down, then the next episode plays unless the user stops it. */
    Countdown,

    /** The next episode or chapter plays at once. */
    Immediate,

    /** Playback stops. */
    Stop,
}

/** How playback reacts when another app takes audio focus briefly. */
enum class FocusLoss { Duck, Pause }

/**
 * Player behaviour for one [MediaKind], so the same player feels like a music app, a video app or
 * a podcast app depending on what plays.
 */
data class PlaybackProfile(
    val kind: MediaKind,
    val resumesPosition: Boolean,
    val skipBackMs: Long,
    val skipForwardMs: Long,
    val speedChoices: List<Float>,
    /** Speed controls sit on the main player screen rather than in a menu. */
    val speedOnPlayer: Boolean,
    val shuffleAndRepeat: Boolean,
    val sleepTimer: Boolean,
    val focusLoss: FocusLoss,
    /** Rewound on resume after a pause, so a sentence isn't lost. */
    val rewindOnResumeMs: Long,
    /** How many queued items to download ahead. */
    val prefetchItems: Int,
    private val playedFraction: Double,
    private val playedAfterMs: Long?,
    /**
     * When set, an item counts as played only within this much of its end, whatever its length:
     * at 95 % a 30 h book would start over with 1.5 h left.
     */
    private val playedBeforeEndMs: Long? = null,
) {
    /** What happens when [item]'s playback ends. Movies stop; episodes of a show count down. */
    fun nextAfter(item: Playable): NextItem = when (item) {
        is Track -> NextItem.Gapless
        is Movie -> NextItem.Stop
        is Episode -> NextItem.Countdown
        is PodcastEpisode, is Book, is BookPart -> NextItem.Immediate
    }

    /** Whether a play reaching [positionMs] counts as played, for history and "mark played". */
    fun isPlayed(positionMs: Long, durationMs: Long?): Boolean {
        if (playedAfterMs != null && positionMs >= playedAfterMs) return true
        if (durationMs == null || durationMs <= 0) return false
        if (playedBeforeEndMs != null) return positionMs >= durationMs - playedBeforeEndMs
        return positionMs.toDouble() / durationMs >= playedFraction
    }

    companion object {
        /** Seconds the next-episode card counts down before it plays. */
        const val COUNTDOWN_SECONDS = 10

        private val spokenSpeeds = listOf(0.5f, 0.8f, 1f, 1.2f, 1.5f, 1.8f, 2f, 2.5f, 3f)

        val Music = PlaybackProfile(
            kind = MediaKind.Music,
            resumesPosition = false,
            skipBackMs = 0,
            skipForwardMs = 0,
            speedChoices = listOf(1f),
            speedOnPlayer = false,
            shuffleAndRepeat = true,
            sleepTimer = true,
            focusLoss = FocusLoss.Duck,
            rewindOnResumeMs = 0,
            prefetchItems = 2,
            playedFraction = 0.5,
            playedAfterMs = 4 * 60_000,
        )

        val Video = PlaybackProfile(
            kind = MediaKind.Video,
            resumesPosition = true,
            skipBackMs = 10_000,
            skipForwardMs = 10_000,
            speedChoices = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f),
            speedOnPlayer = false,
            shuffleAndRepeat = false,
            sleepTimer = false,
            focusLoss = FocusLoss.Pause,
            rewindOnResumeMs = 0,
            prefetchItems = 1,
            playedFraction = 0.9,
            playedAfterMs = null,
        )

        val Podcast = PlaybackProfile(
            kind = MediaKind.Podcast,
            resumesPosition = true,
            skipBackMs = 15_000,
            skipForwardMs = 30_000,
            speedChoices = spokenSpeeds,
            speedOnPlayer = true,
            shuffleAndRepeat = false,
            sleepTimer = true,
            focusLoss = FocusLoss.Pause,
            rewindOnResumeMs = 3_000,
            prefetchItems = 1,
            playedFraction = 0.95,
            playedAfterMs = null,
        )

        val Audiobook = Podcast.copy(kind = MediaKind.Audiobook, playedBeforeEndMs = 30_000)

        fun of(kind: MediaKind) = when (kind) {
            MediaKind.Music -> Music
            MediaKind.Video -> Video
            MediaKind.Podcast -> Podcast
            MediaKind.Audiobook -> Audiobook
        }
    }
}

/** The profile for what [this] is: the catalog entry decides, never the file type. */
val Playable.profile: PlaybackProfile get() = PlaybackProfile.of(kind)
