package ca.taibo.mediaplayer.engine

import ca.taibo.mediaplayer.engine.ffi.SpeechTrack as FfiSpeechTrack
import ca.taibo.mediaplayer.engine.ffi.SubtitleSyncException as FfiSubtitleSyncException
import ca.taibo.mediaplayer.engine.ffi.SubtitleTiming as FfiSubtitleTiming
import ca.taibo.mediaplayer.engine.ffi.retimeSubtitle as ffiRetimeSubtitle

private class NativeSpeechTrack(private val track: FfiSpeechTrack) : SpeechTrack {
    override fun push(pcm: ByteArray, size: Int) {
        track.push(if (size == pcm.size) pcm else pcm.copyOf(size))
    }

    override val seconds: Double get() = track.seconds()

    override fun check(path: String): SubtitleSync = syncCall {
        val r = track.check(path)
        SubtitleSync(
            when (r.timing) {
                FfiSubtitleTiming.IN_SYNC -> SubtitleTiming.InSync
                FfiSubtitleTiming.FIXABLE -> SubtitleTiming.Fixable
                FfiSubtitleTiming.NO_MATCH -> SubtitleTiming.NoMatch
                FfiSubtitleTiming.OTHER_CUT -> SubtitleTiming.OtherCut
                FfiSubtitleTiming.TOO_FEW_LINES -> SubtitleTiming.TooFewLines
            },
            r.offsetSeconds, r.scale, r.scoreAsIs, r.scoreFixed, r.confidence,
        )
    }
}

private fun <T> syncCall(block: () -> T): T = try {
    block()
} catch (e: FfiSubtitleSyncException) {
    throw CatalogException((e as? FfiSubtitleSyncException.Failed)?.reason ?: "The subtitle couldn't be checked.")
}

actual fun speechTrack(sampleRate: Int, channels: Int, startSeconds: Double): SpeechTrack = try {
    NativeSpeechTrack(FfiSpeechTrack(sampleRate.coerceAtLeast(1).toUInt(), channels.coerceAtLeast(1).toUInt(), startSeconds))
} catch (e: Throwable) {
    throw EngineUnavailableException(e)
}

actual fun retimeSubtitle(source: String, dest: String, scale: Double, offsetSeconds: Double) = syncCall {
    ffiRetimeSubtitle(source, dest, scale, offsetSeconds)
}
