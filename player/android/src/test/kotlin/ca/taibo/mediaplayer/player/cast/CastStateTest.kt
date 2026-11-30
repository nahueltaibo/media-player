package ca.taibo.mediaplayer.player.cast

import ca.taibo.mediaplayer.cast.RemoteState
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
}
