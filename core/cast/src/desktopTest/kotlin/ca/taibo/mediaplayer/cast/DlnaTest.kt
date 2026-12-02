package ca.taibo.mediaplayer.cast

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DlnaTest {
    private val description = """
        <?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
            <friendlyName>Living Room &amp; Kitchen</friendlyName>
            <modelName>AVR-X</modelName>
            <UDN>uuid:1234</UDN>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                <controlURL>/upnp/control/rc</controlURL>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL>upnp/control/av</controlURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    @Test
    fun readsARendererDescription() {
        val d = Ssdp.describe("http://192.168.1.30:49152/desc.xml", description)!!
        assertEquals("uuid:1234", d.udn)
        assertEquals("Living Room & Kitchen", d.name)
        assertEquals("AVR-X", d.model)
        assertEquals("http://192.168.1.30:49152/upnp/control/av", d.avTransport.controlUrl)
        assertEquals("http://192.168.1.30:49152/upnp/control/rc", d.renderingControl?.controlUrl)
        assertEquals("192.168.1.30", d.host)
    }

    @Test
    fun ignoresDevicesThatCantPlayOrPointElsewhere() {
        assertNull(Ssdp.describe("http://192.168.1.30/d.xml", description.replace("AVTransport", "ConnectionManager")))
        val elsewhere = description.replace("upnp/control/av", "http://203.0.113.9/av")
        assertNull(Ssdp.describe("http://192.168.1.30/d.xml", elsewhere))
    }

    @Test
    fun readsTheLocationOfAnSsdpReply() {
        val reply = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nLocation: http://192.168.1.30:1400/xml/device.xml\r\nST: x\r\n\r\n"
        assertEquals("http://192.168.1.30:1400/xml/device.xml", Ssdp.location(reply))
        assertNull(Ssdp.location("HTTP/1.1 200 OK\r\n\r\n"))
    }

    @Test
    fun mapsTransportStates() {
        assertEquals(RemoteState.Playing, dlnaState("PLAYING", "OK", playedSinceLoad = false))
        assertEquals(RemoteState.Paused, dlnaState("PAUSED_PLAYBACK", "OK", playedSinceLoad = true))
        assertEquals(RemoteState.Buffering, dlnaState("TRANSITIONING", "OK", playedSinceLoad = false))
        assertEquals(RemoteState.Idle, dlnaState("STOPPED", "OK", playedSinceLoad = false))
        assertEquals(RemoteState.Ended, dlnaState("STOPPED", "OK", playedSinceLoad = true))
        assertEquals(RemoteState.Ended, dlnaState("NO_MEDIA_PRESENT", null, playedSinceLoad = true))
        assertEquals(RemoteState.Error, dlnaState("STOPPED", "ERROR_OCCURRED", playedSinceLoad = true))
        assertEquals(RemoteState.Idle, dlnaState("SOMETHING_ELSE", null, playedSinceLoad = false))
    }

    @Test
    fun readsAndWritesUpnpTimes() {
        assertEquals(3_723_000, parseTime("1:02:03"))
        assertEquals(63_500, parseTime("0:01:03.500"))
        assertNull(parseTime("NOT_IMPLEMENTED"))
        assertNull(parseTime(null))
        assertEquals("1:02:03", formatTime(3_723_999))
        assertEquals("0:00:00", formatTime(-5))
    }

    @Test
    fun escapesMetadata() {
        val media = RemoteMedia("http://192.168.1.2:4000/t/1.mp3?a=1&b=2", "audio/mpeg", "Rock <&> Roll", "A\"B", null, null, 61_000)
        val xml = didl(media)
        assertTrue("Rock &lt;&amp;&gt; Roll" in xml)
        assertTrue("A&quot;B" in xml)
        assertTrue("a=1&amp;b=2" in xml)
        assertTrue("http-get:*:audio/mpeg:*" in xml)
        assertTrue("duration=\"0:01:01\"" in xml)
        assertEquals("Rock <&> Roll", Xml.text(xml, "title"))
    }

    @Test
    fun readsChunkedAndSizedReplies() {
        val chunked = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n"
        assertEquals("hello world", LanHttp.read(chunked.byteInputStream()).body)
        val sized = "HTTP/1.1 500 Error\r\nContent-Length: 2\r\n\r\nokEXTRA"
        val reply = LanHttp.read(sized.byteInputStream())
        assertEquals(500, reply.status)
        assertEquals("ok", reply.body)
    }

    @Test
    fun refusesToLeaveTheLan() {
        assertFailsWith<IOException> { LanHttp.request("http://8.8.8.8/desc.xml") }
        assertFailsWith<IOException> { LanHttp.request("https://192.168.1.1/desc.xml") }
    }

    @Test
    fun decodesEntitiesWithoutExpandingOthers() {
        assertEquals("a<b>&\"'é", Xml.unescape("a&lt;b&gt;&amp;&quot;&apos;&#233;"))
        assertEquals("&custom;", Xml.unescape("&custom;"))
    }

    private val episode = RemoteMedia(
        "http://192.168.1.2:4000/t/1.mkv", "video/x-matroska", "Pilot", null, null, null, 2_700_000,
        video = VideoMeta("Pilot", 2_700_000, seriesTitle = "The Show", season = 1, episode = 1),
        subtitles = listOf(
            RemoteSubtitle(1, "/v/pilot.en.srt", "http://192.168.1.2:4000/t/2.vtt", "http://192.168.1.2:4000/t/3.srt", "en", "File"),
            RemoteSubtitle(2, "torrent:Subs/es.vtt", "http://192.168.1.2:4000/t/4.vtt", null, "es", "Spanish"),
        ),
    )

    @Test
    fun describesAVideoWithItsShownSubtitle() {
        val xml = didl(episode.copy(activeTrackIds = listOf(1)))
        assertEquals("object.item.videoItem", Xml.text(xml, "class"))
        assertEquals("The Show", Xml.text(xml, "seriesTitle"))
        assertTrue("http-get:*:video/x-matroska:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=0170" in xml)
        assertTrue("duration=\"0:45:00\"" in xml)
        assertTrue("<res protocolInfo=\"http-get:*:text/srt:*\">http://192.168.1.2:4000/t/3.srt</res>" in xml)
        assertEquals("http://192.168.1.2:4000/t/3.srt", Xml.text(xml, "CaptionInfoEx"))
        assertTrue("<res protocolInfo=\"http-get:*:text/vtt:*\">http://192.168.1.2:4000/t/2.vtt</res>" in xml)
        assertFalse("t/4.vtt" in xml)
        assertTrue("xmlns:sec=" in xml)
    }

    @Test
    fun aVideoWithNoShownSubtitleListsNone() {
        val xml = didl(episode)
        assertFalse("text/" in xml)
        assertFalse("CaptionInfoEx" in xml)
        val vttOnly = didl(episode.copy(activeTrackIds = listOf(2)))
        assertFalse("CaptionInfoEx" in vttOnly)
        assertTrue("http://192.168.1.2:4000/t/4.vtt" in vttOnly)
    }
}
