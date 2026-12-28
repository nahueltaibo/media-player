package ca.taibo.mediaplayer

import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.os.Build
import ca.taibo.mediaplayer.jellyfin.VideoFormat

/**
 * The video this device decodes in hardware, for the user's server to know what to convert.
 * Software decoders are left out: they stutter on most movies and drain the battery.
 */
internal fun videoFormats(): List<VideoFormat> {
    val decoders = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos }.getOrDefault(emptyArray())
        .filter { !it.isEncoder && it.inHardware }
    return FORMATS.mapNotNull { f ->
        val able = decoders.filter { d -> d.supportedTypes.any { it.equals(f.mime, ignoreCase = true) } }
            .mapNotNull { runCatching { it.getCapabilitiesForType(f.mime) }.getOrNull() }
        if (able.isEmpty()) return@mapNotNull null
        VideoFormat(
            f.name,
            tenBit = able.any { c -> c.profileLevels.any { it.profile in f.tenBitProfiles } },
            maxWidth = able.mapNotNull { it.videoCapabilities?.supportedWidths?.upper }.maxOrNull(),
        )
    }
}

private val MediaCodecInfo.inHardware: Boolean
    get() = if (Build.VERSION.SDK_INT >= 29) isHardwareAccelerated else !name.startsWith("OMX.google.") && !name.startsWith("c2.android.")

private class Format(val name: String, val mime: String, vararg val tenBitProfiles: Int)

// Named as Jellyfin names them.
private val FORMATS = listOf(
    Format("h264", "video/avc", CodecProfileLevel.AVCProfileHigh10),
    Format("hevc", "video/hevc", CodecProfileLevel.HEVCProfileMain10, CodecProfileLevel.HEVCProfileMain10HDR10),
    Format("vp8", "video/x-vnd.on2.vp8"),
    Format("vp9", "video/x-vnd.on2.vp9", CodecProfileLevel.VP9Profile2, CodecProfileLevel.VP9Profile2HDR),
    // 0x2 and 0x1000: AV1ProfileMain10 and its HDR10 form, named only from Android 10.
    Format("av1", "video/av01", 0x2, 0x1000),
    Format("mpeg4", "video/mp4v-es"),
    Format("mpeg2video", "video/mpeg2"),
)
