package ca.taibo.mediaplayer.cast

import ca.taibo.mediaplayer.playback.MediaTrackOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrackMapTest {
    private fun option(id: String, label: String) = MediaTrackOption(id, label, null, selected = false)

    private val english = option("0:0", "English")
    private val spanish = option("0:1", "Spanish")
    private val embedded = option("2:0", "English · SDH")
    private val sidecar = option("3:0", "File")
    private val torrent = option("4:0", "Spanish")
    private val served = listOf(
        RemoteSubtitle(1, "/v/movie.en.srt", "http://lan/1.vtt", null, "en", "File"),
        RemoteSubtitle(2, "torrent:Subs/es.srt", "http://lan/2.vtt", null, "es", "Spanish"),
    )
    private val text = listOf(embedded to null, sidecar to "/v/movie.en.srt", torrent to "torrent:Subs/es.srt")

    @Test
    fun subtitleFilesMapToTheirServedTracks() {
        val map = TrackMap.build(listOf(english), text, served, receiver = emptyList())
        assertEquals(1L, map.text("/v/movie.en.srt")?.receiverId)
        assertEquals(2L, map.text("4:0")?.receiverId)
        assertEquals("torrent:Subs/es.srt", map.text("4:0")?.key)
        // An embedded subtitle the device doesn't list can't show there.
        assertNull(map.text("2:0")?.receiverId)
        assertNull(map.audio("0:0")?.receiverId)
    }

    @Test
    fun embeddedAndAudioTracksMapByPositionWhenTheDeviceListsAsMany() {
        val receiver = listOf(
            ReceiverTrack(1, TrackKind.Text, "en", "File"),
            ReceiverTrack(2, TrackKind.Text, "es", "Spanish"),
            ReceiverTrack(10, TrackKind.Audio, "en", null),
            ReceiverTrack(11, TrackKind.Audio, "es", null),
            ReceiverTrack(12, TrackKind.Text, "en", null),
        )
        val map = TrackMap.build(listOf(english, spanish), text, served, receiver)
        assertEquals(11L, map.audio("0:1")?.receiverId)
        assertEquals(12L, map.text("2:0")?.receiverId)
        // One audio track fewer on the device: none can be switched.
        val fewer = TrackMap.build(listOf(english, spanish), text, served, receiver.filter { it.id != 11L })
        assertNull(fewer.audio("0:0")?.receiverId)
        assertNull(fewer.audio("0:1")?.receiverId)
    }
}
