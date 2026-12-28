package ca.taibo.mediaplayer.jellyfin

/** The most the server may send: [Original] sends the file as it is when the device plays it. */
enum class ServerQuality(val label: String, val maxWidth: Int?, val maxBitrate: Int?) {
    Original("Original", null, null),
    P1080("1080p", 1920, 12_000_000),
    P720("720p", 1280, 5_000_000),
    P480("480p", 854, 2_000_000),
}

/** The networks a quality is set for. */
enum class ServerNetwork(internal val key: String, internal val default: ServerQuality) {
    Wifi("server.quality.wifi", ServerQuality.Original),
    Mobile("server.quality.mobile", ServerQuality.P720),
}

/** A video [codec] the device decodes, by the server's name for it, such as `hevc`. */
data class VideoFormat(val codec: String, val tenBit: Boolean = false, val maxWidth: Int? = null)
