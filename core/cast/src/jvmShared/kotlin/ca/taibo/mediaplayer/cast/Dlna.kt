package ca.taibo.mediaplayer.cast

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Locale

/** A UPnP media renderer as its description reads. */
data class DlnaDescription(
    val udn: String,
    val name: String,
    val model: String?,
    val avTransport: DlnaService,
    val renderingControl: DlnaService?,
) {
    val host: String get() = URI(avTransport.controlUrl).host
}

data class DlnaService(val type: String, val controlUrl: String)

object Ssdp {
    private const val RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
    private val group = InetSocketAddress("239.255.255.250", 1900)

    /** Asks the network for media renderers and returns each answer's LOCATION, with who sent it. */
    fun search(waitMs: Int = 3_000): List<Pair<String, InetAddress>> {
        val message = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $RENDERER\r\n\r\n"
            .toByteArray(Charsets.US_ASCII)
        val found = mutableListOf<Pair<String, InetAddress>>()
        DatagramSocket().use { socket ->
            // UDP drops packets; a second ask catches devices that missed the first.
            repeat(2) { socket.send(DatagramPacket(message, message.size, group)) }
            val end = System.currentTimeMillis() + waitMs
            val buffer = ByteArray(2048)
            while (true) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                socket.soTimeout = left.toInt()
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    break
                }
                val text = String(packet.data, 0, packet.length, Charsets.ISO_8859_1)
                location(text)?.let { found += it to packet.address }
            }
        }
        return found.distinctBy { it.first }
    }

    fun location(reply: String): String? = reply.lineSequence()
        .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
        ?.substringAfter(':')?.trim()?.takeIf { it.isNotEmpty() }

    /** Reads a renderer's description; null when it can't play media through AVTransport. */
    fun describe(location: String, xml: String): DlnaDescription? {
        val device = Xml.blocks(xml, "device").firstOrNull() ?: return null
        val udn = Xml.text(device, "UDN") ?: return null
        val name = Xml.text(device, "friendlyName") ?: return null
        val base = Xml.text(xml, "URLBase")?.takeIf { it.startsWith("http://") } ?: location
        val services = Xml.blocks(xml, "service").mapNotNull { block ->
            val type = Xml.text(block, "serviceType") ?: return@mapNotNull null
            val control = Xml.text(block, "controlURL") ?: return@mapNotNull null
            DlnaService(type, URI(base).resolve(control).toString())
        }
        val av = services.firstOrNull { it.type.startsWith("urn:schemas-upnp-org:service:AVTransport:") } ?: return null
        val rendering = services.firstOrNull { it.type.startsWith("urn:schemas-upnp-org:service:RenderingControl:") }
        // Control URLs must stay on the device that described them.
        if (URI(av.controlUrl).host != URI(location).host) return null
        return DlnaDescription(udn, name, Xml.text(device, "modelName"), av, rendering?.takeIf { URI(it.controlUrl).host == URI(location).host })
    }
}

/**
 * Finds DLNA renderers with SSDP while searching. A device not heard from for a few rounds
 * drops off the list.
 */
class DlnaFinder(private val scope: CoroutineScope) : DeviceFinder {
    override val kind = DeviceKind.Dlna
    private val _devices = MutableStateFlow<List<CastDevice>>(emptyList())
    override val devices: StateFlow<List<CastDevice>> = _devices.asStateFlow()

    private val known = mutableMapOf<String, Pair<DlnaDescription, Long>>()
    private val described = mutableMapOf<String, DlnaDescription>()
    private var search: Job? = null

    // Ends the wait between rounds early, so a rescan never runs two rounds at once.
    private val wake = Channel<Unit>(Channel.CONFLATED)

    @Synchronized
    override fun startSearch() {
        if (search?.isActive == true) return
        search = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { round() }
                withTimeoutOrNull(ROUND_MS) { wake.receive() }
            }
        }
    }

    override fun rescan() {
        wake.trySend(Unit)
    }

    @Synchronized
    override fun stopSearch() {
        search?.cancel()
        search = null
    }

    override suspend fun connect(device: CastDevice): Renderer {
        val description = synchronized(known) { known[device.id]?.first } ?: throw IOException("${device.name} is no longer on the network")
        return DlnaRenderer(device, description)
    }

    private fun round() {
        val now = System.currentTimeMillis()
        for ((location, from) in Ssdp.search()) {
            val host = runCatching { InetAddress.getByName(URI(location).host) }.getOrNull() ?: continue
            if (host != from || !LanMediaServer.isPrivate(host)) continue
            val description = described[location]
                ?: runCatching { Ssdp.describe(location, LanHttp.request(location).body) }.getOrNull()?.also { described[location] = it }
            if (description != null) synchronized(known) { known[description.udn] = description to now }
        }
        synchronized(known) {
            known.entries.removeAll { now - it.value.second > FORGET_MS }
            _devices.value = known.values.map { (d, _) -> CastDevice(d.udn, d.name, DeviceKind.Dlna, d.model) }
        }
    }

    private companion object {
        const val ROUND_MS = 10_000L
        const val FORGET_MS = 45_000L
    }
}

/** Drives a renderer through UPnP AVTransport and RenderingControl. */
class DlnaRenderer(override val device: CastDevice, private val description: DlnaDescription) : Renderer {
    override val host: String = description.host

    @Volatile private var sawPlaying = false

    @Volatile private var stopped = false

    @Volatile private var video = false

    override suspend fun load(media: RemoteMedia, startMs: Long, play: Boolean) = io {
        video = media.video != null
        runCatching { av("Stop") }
        sawPlaying = false
        stopped = false
        av("SetAVTransportURI", "CurrentURI" to media.url, "CurrentURIMetaData" to didl(media))
        if (play || startMs > 0) {
            av("Play", "Speed" to "1")
            if (startMs > 0) {
                awaitStarted()
                av("Seek", "Unit" to "REL_TIME", "Target" to formatTime(startMs))
            }
            if (!play) av("Pause")
        }
        Unit
    }

    override suspend fun play() = io {
        stopped = false
        av("Play", "Speed" to "1")
        Unit
    }

    override suspend fun pause() = io { av("Pause"); Unit }

    override suspend fun seek(positionMs: Long) = io { av("Seek", "Unit" to "REL_TIME", "Target" to formatTime(positionMs)); Unit }

    override suspend fun setVolume(volume: Float): Unit = io {
        val rc = description.renderingControl ?: throw IOException("${device.name} has no volume control")
        soap(rc, "SetVolume", "InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to (volume * 100).toInt().coerceIn(0, 100).toString())
    }

    override suspend fun status(): RendererStatus = io {
        val transport = av("GetTransportInfo")
        val position = av("GetPositionInfo")
        val volume = description.renderingControl?.let { rc ->
            runCatching { soap(rc, "GetVolume", "InstanceID" to "0", "Channel" to "Master") }.getOrNull()
                ?.let { Xml.text(it, "CurrentVolume")?.toIntOrNull() }?.let { it / 100f }
        }
        val transportState = Xml.text(transport, "CurrentTransportState") ?: "STOPPED"
        val state = dlnaState(transportState, Xml.text(transport, "CurrentTransportStatus"), sawPlaying && !stopped)
        if (state == RemoteState.Playing) sawPlaying = true
        RendererStatus(
            state = state,
            positionMs = parseTime(Xml.text(position, "RelTime")) ?: 0,
            durationMs = parseTime(Xml.text(position, "TrackDuration"))?.takeIf { it > 0 },
            volume = volume,
            error = if (state == RemoteState.Error) "${device.name} couldn't play this ${if (video) "video" else "track"}" else null,
        )
    }

    override suspend fun stop() = io {
        stopped = true
        av("Stop")
        Unit
    }

    private fun awaitStarted() {
        repeat(START_POLLS) {
            val state = Xml.text(av("GetTransportInfo"), "CurrentTransportState")
            if (state == "PLAYING" || state == "PAUSED_PLAYBACK") return
            Thread.sleep(START_POLL_MS)
        }
    }

    private fun av(action: String, vararg args: Pair<String, String>) =
        soap(description.avTransport, action, "InstanceID" to "0", *args)

    private fun soap(service: DlnaService, action: String, vararg args: Pair<String, String>): String {
        val body = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>")
            append("<u:$action xmlns:u=\"${service.type}\">")
            args.forEach { (k, v) -> append("<$k>${Xml.escape(v)}</$k>") }
            append("</u:$action></s:Body></s:Envelope>")
        }
        val reply = LanHttp.request(
            service.controlUrl,
            "POST",
            mapOf("Content-Type" to "text/xml; charset=\"utf-8\"", "SOAPAction" to "\"${service.type}#$action\""),
            body,
        )
        if (reply.status != 200) {
            val why = Xml.text(reply.body, "errorDescription") ?: "error ${reply.status}"
            throw IOException("${device.name} refused $action: $why")
        }
        return reply.body
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private companion object {
        const val START_POLLS = 20
        const val START_POLL_MS = 250L
    }
}

/**
 * Maps a UPnP transport state to ours. Renderers report STOPPED when a track ends, so a stop
 * after [playedSinceLoad] counts as the end, unless we asked for it.
 */
fun dlnaState(transportState: String, transportStatus: String?, playedSinceLoad: Boolean): RemoteState = when {
    transportStatus == "ERROR_OCCURRED" -> RemoteState.Error
    transportState == "PLAYING" -> RemoteState.Playing
    transportState == "PAUSED_PLAYBACK" || transportState == "PAUSED_RECORDING" -> RemoteState.Paused
    transportState == "TRANSITIONING" -> RemoteState.Buffering
    (transportState == "STOPPED" || transportState == "NO_MEDIA_PRESENT") && playedSinceLoad -> RemoteState.Ended
    else -> RemoteState.Idle
}

/** Parses UPnP's `H+:MM:SS[.F]`; null for NOT_IMPLEMENTED and other junk. */
fun parseTime(text: String?): Long? {
    val parts = text?.trim()?.split(':')?.takeIf { it.size == 3 } ?: return null
    val h = parts[0].toLongOrNull() ?: return null
    val m = parts[1].toLongOrNull() ?: return null
    val s = parts[2].toDoubleOrNull() ?: return null
    return (h * 3600 + m * 60) * 1000 + (s * 1000).toLong()
}

fun formatTime(ms: Long): String {
    val total = ms.coerceAtLeast(0) / 1000
    return "%d:%02d:%02d".format(Locale.ROOT, total / 3600, total / 60 % 60, total % 60)
}

/**
 * DIDL-Lite metadata, which many renderers need before they'll play a URL. A video says so in
 * its class and protocol info, and lists its shown subtitle as a resource and in Samsung's
 * CaptionInfoEx, which TVs read as they please.
 */
fun didl(media: RemoteMedia): String = buildString {
    val video = media.video != null || media.mimeType.startsWith("video/")
    append("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"")
    if (video) append(" xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\" xmlns:sec=\"http://www.sec.co.kr/\"")
    append(">")
    append("<item id=\"0\" parentID=\"-1\" restricted=\"1\">")
    append("<dc:title>${Xml.escape(media.title)}</dc:title>")
    media.artist?.let { append("<upnp:artist>${Xml.escape(it)}</upnp:artist>") }
    media.album?.let { append("<upnp:album>${Xml.escape(it)}</upnp:album>") }
    media.video?.seriesTitle?.let { append("<upnp:seriesTitle>${Xml.escape(it)}</upnp:seriesTitle>") }
    media.video?.episode?.let { append("<upnp:episodeNumber>$it</upnp:episodeNumber>") }
    media.artworkUrl?.let { append("<upnp:albumArtURI>${Xml.escape(it)}</upnp:albumArtURI>") }
    append("<upnp:class>${if (video) "object.item.videoItem" else "object.item.audioItem.musicTrack"}</upnp:class>")
    val duration = media.durationMs?.let { " duration=\"${formatTime(it)}\"" } ?: ""
    val features = if (video) DLNA_FEATURES else "*"
    append("<res protocolInfo=\"http-get:*:${media.mimeType}:$features\"$duration>${Xml.escape(media.url)}</res>")
    val subtitle = media.subtitles.firstOrNull { it.trackId in media.activeTrackIds }
    if (video && subtitle != null) {
        val srt = subtitle.srtUrl
        if (srt != null) {
            append("<res protocolInfo=\"http-get:*:text/srt:*\">${Xml.escape(srt)}</res>")
            append("<sec:CaptionInfoEx sec:type=\"srt\">${Xml.escape(srt)}</sec:CaptionInfoEx>")
        }
        append("<res protocolInfo=\"http-get:*:text/vtt:*\">${Xml.escape(subtitle.url)}</res>")
    }
    append("</item></DIDL-Lite>")
}

// Seekable by byte range, streamed as it plays: what the LAN server's headers say too.
private const val DLNA_FEATURES = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
