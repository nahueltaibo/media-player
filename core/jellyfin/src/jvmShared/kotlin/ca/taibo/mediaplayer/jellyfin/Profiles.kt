package ca.taibo.mediaplayer.jellyfin

import org.jellyfin.sdk.model.api.CodecProfile
import org.jellyfin.sdk.model.api.CodecType
import org.jellyfin.sdk.model.api.DeviceProfile
import org.jellyfin.sdk.model.api.DirectPlayProfile
import org.jellyfin.sdk.model.api.DlnaProfileType
import org.jellyfin.sdk.model.api.MediaStreamProtocol
import org.jellyfin.sdk.model.api.ProfileCondition
import org.jellyfin.sdk.model.api.ProfileConditionType
import org.jellyfin.sdk.model.api.ProfileConditionValue
import org.jellyfin.sdk.model.api.SubtitleDeliveryMethod
import org.jellyfin.sdk.model.api.SubtitleProfile
import org.jellyfin.sdk.model.api.TranscodingProfile

// Without a limit Jellyfin takes the network for a very slow one and converts everything.
private const val NO_LIMIT = 1_000_000_000

private const val CONTAINERS = "mp4,m4v,mov,mkv,webm,ts,mpegts,m2ts,avi"
private val TEXT_IN_FILE = listOf("srt", "subrip", "ass", "ssa", "vtt", "webvtt", "mov_text")
private val PICTURES = listOf("pgssub", "dvdsub", "dvbsub")

internal fun bitrateOf(quality: ServerQuality) = quality.maxBitrate ?: NO_LIMIT

/** What to tell Jellyfin of a device that plays [formats], every one when null, with [quality] as the most it wants. */
internal fun profileFor(formats: List<VideoFormat>?, quality: ServerQuality): DeviceProfile {
    fun atMost(what: ProfileConditionValue, value: Int) =
        ProfileCondition(ProfileConditionType.LESS_THAN_EQUAL, what, value.toString(), isRequired = false)
    val limits = buildList {
        quality.maxWidth?.let { add(CodecProfile(CodecType.VIDEO, listOf(atMost(ProfileConditionValue.WIDTH, it)), emptyList())) }
        formats?.forEach { f ->
            val conditions = listOfNotNull(
                atMost(ProfileConditionValue.VIDEO_BIT_DEPTH, 8).takeIf { !f.tenBit },
                f.maxWidth?.let { atMost(ProfileConditionValue.WIDTH, it) },
            )
            if (conditions.isNotEmpty()) add(CodecProfile(CodecType.VIDEO, conditions, emptyList(), codec = f.codec))
        }
    }
    return DeviceProfile(
        name = "Media Player",
        maxStreamingBitrate = bitrateOf(quality),
        // An empty container means any. Audio isn't listed: both players decode every kind.
        directPlayProfiles = when {
            formats == null -> listOf(DirectPlayProfile(container = "", type = DlnaProfileType.VIDEO))
            formats.isEmpty() -> emptyList()
            else -> listOf(DirectPlayProfile(CONTAINERS, videoCodec = formats.joinToString(",") { it.codec }, type = DlnaProfileType.VIDEO))
        },
        transcodingProfiles = listOf(
            TranscodingProfile(
                container = "ts", type = DlnaProfileType.VIDEO, videoCodec = "h264", audioCodec = "aac,ac3,eac3,mp3",
                protocol = MediaStreamProtocol.HLS, conditions = emptyList(),
            ),
        ),
        containerProfiles = emptyList(),
        codecProfiles = limits,
        // In the file when it comes unchanged, as a file beside a converted one, and burned in for pictures then.
        subtitleProfiles = (TEXT_IN_FILE + PICTURES).map { SubtitleProfile(it, SubtitleDeliveryMethod.EMBED) } +
            SubtitleProfile("vtt", SubtitleDeliveryMethod.EXTERNAL) +
            PICTURES.map { SubtitleProfile(it, SubtitleDeliveryMethod.ENCODE) },
    )
}
