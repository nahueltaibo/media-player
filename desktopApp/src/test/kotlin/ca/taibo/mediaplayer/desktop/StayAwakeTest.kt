package ca.taibo.mediaplayer.desktop

import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.VideoState
import kotlin.test.Test
import kotlin.test.assertEquals

class StayAwakeTest {
    private val item = Movie(MediaId("local:movie:1"), "Episode")
    private val idle = PlayerState()

    @Test
    fun aVideoPlayingHereKeepsTheScreenOn() {
        assertEquals(Awake.Display, awakeFor(VideoState(item, playing = true), idle))
        assertEquals(Awake.Display, awakeFor(VideoState(item, buffering = true), idle))
    }

    @Test
    fun aVideoOnACastDeviceKeepsOnlyThePcOn() {
        assertEquals(Awake.System, awakeFor(VideoState(item, playing = true, castingTo = "Living room TV"), idle))
    }

    @Test
    fun musicKeepsOnlyThePcOn() {
        assertEquals(Awake.System, awakeFor(null, PlayerState(playing = true)))
        assertEquals(Awake.System, awakeFor(VideoState(), PlayerState(playing = true)))
    }

    @Test
    fun nothingIsHeldWhilePausedEndedOrFailed() {
        assertEquals(Awake.None, awakeFor(null, idle))
        assertEquals(Awake.None, awakeFor(VideoState(item), idle))
        assertEquals(Awake.None, awakeFor(VideoState(item, playing = true, ended = true), idle))
        assertEquals(Awake.None, awakeFor(VideoState(item, buffering = true, error = "Can't play"), idle))
    }

    @Test
    fun aPowerRequestExistsOnlyOnWindows() {
        val request = WindowsPowerRequest.create { error(it) }
        assertEquals(WindowsPowerRequest.available, request != null)
        request?.hold(Awake.Display)
        request?.hold(Awake.System)
        request?.hold(Awake.None)
    }
}
