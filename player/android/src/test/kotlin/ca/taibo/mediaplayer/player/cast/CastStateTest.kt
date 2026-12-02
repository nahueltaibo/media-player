package ca.taibo.mediaplayer.player.cast

import ca.taibo.mediaplayer.cast.RemoteState
import ca.taibo.mediaplayer.cast.VideoMeta
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import kotlin.test.Test
import kotlin.test.assertEquals

class CastStateTest {
    @Test
    fun mapsCastPlayerStates() {
        assertEquals(RemoteState.Playing, castState(MediaStatus.PLAYER_STATE_PLAYING, MediaStatus.IDLE_REASON_NONE))
        assertEquals(RemoteState.Paused, castState(MediaStatus.PLAYER_STATE_PAUSED, MediaStatus.IDLE_REASON_NONE))
        assertEquals(RemoteState.Buffering, castState(MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.IDLE_REASON_NONE))
        assertEquals(RemoteState.Buffering, castState(MediaStatus.PLAYER_STATE_LOADING, MediaStatus.IDLE_REASON_NONE))
        assertEquals(RemoteState.Idle, castState(MediaStatus.PLAYER_STATE_UNKNOWN, MediaStatus.IDLE_REASON_NONE))
    }

    @Test
    fun onlyAFinishedIdleEndsTheTrack() {
        assertEquals(RemoteState.Ended, castState(MediaStatus.PLAYER_STATE_IDLE, MediaStatus.IDLE_REASON_FINISHED))
        assertEquals(RemoteState.Error, castState(MediaStatus.PLAYER_STATE_IDLE, MediaStatus.IDLE_REASON_ERROR))
        // Another sender replaced the media: not ours to advance past.
        assertEquals(RemoteState.Idle, castState(MediaStatus.PLAYER_STATE_IDLE, MediaStatus.IDLE_REASON_INTERRUPTED))
        assertEquals(RemoteState.Idle, castState(MediaStatus.PLAYER_STATE_IDLE, MediaStatus.IDLE_REASON_CANCELED))
    }

    @Test
    fun episodesCastAsTvShowsAndTheRestAsMovies() {
        assertEquals(MediaMetadata.MEDIA_TYPE_MOVIE, videoMetadataType(VideoMeta("Sintel", 888_000, year = 2010)))
        val episode = VideoMeta("Pilot", 2_700_000, seriesTitle = "The Show", season = 1, episode = 1)
        assertEquals(MediaMetadata.MEDIA_TYPE_TV_SHOW, videoMetadataType(episode))
    }

    @Test
    fun errorsSayWhatFailedAndWhy() {
        assertEquals("TV couldn't play this track", castError("TV", video = false, detailedCode = null))
        assertEquals("TV couldn't play this video", castError("TV", video = true, detailedCode = null))
        assertEquals(
            "TV can't play this video: its format isn't supported (error ${MediaError.DetailedErrorCode.MEDIA_SRC_NOT_SUPPORTED})",
            castError("TV", video = true, detailedCode = MediaError.DetailedErrorCode.MEDIA_SRC_NOT_SUPPORTED),
        )
        assertEquals(
            "TV couldn't load this video from this phone (error ${MediaError.DetailedErrorCode.MEDIA_NETWORK})",
            castError("TV", video = true, detailedCode = MediaError.DetailedErrorCode.MEDIA_NETWORK),
        )
        assertEquals("TV couldn't play this video (error 905)", castError("TV", video = true, detailedCode = 905))
    }
}
