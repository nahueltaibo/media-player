package ca.taibo.mediaplayer

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import ca.taibo.mediaplayer.video.PcmSink
import ca.taibo.mediaplayer.video.SpeechAudio
import java.nio.ByteOrder

/**
 * Decodes a video's audio for the subtitle timing check with the phone's own decoders, as fast
 * as they go, from a file, a content URI or the loopback stream. A format the phone has no
 * decoder for (DTS, and Dolby on some phones) can't be checked.
 */
class MediaCodecSpeechAudio(private val context: Context, private val log: (String) -> Unit = {}) : SpeechAudio {
    override fun decode(location: String, lengthMs: Long, sink: PcmSink): Boolean {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            val uri = Uri.parse(location)
            if (uri.scheme == null || uri.scheme == "file") extractor.setDataSource(uri.path ?: location) else extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return false
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return false
            codec = runCatching { MediaCodec.createDecoderByType(mime) }.getOrElse {
                log("No decoder for $mime")
                return false
            }
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            codec.configure(format, null, null, 0)
            codec.start()
            return pump(extractor, codec, format, lengthMs * 1000, sink)
        } catch (e: Exception) {
            log("Couldn't decode $location: ${e.message}")
            return false
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    private fun pump(extractor: MediaExtractor, codec: MediaCodec, input: MediaFormat, endUs: Long, sink: PcmSink): Boolean {
        var rate = input.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = input.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var float = false
        var told = false
        var inputDone = false
        var buffer = ByteArray(0)
        val info = MediaCodec.BufferInfo()
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (!inputDone) {
                val i = codec.dequeueInputBuffer(WAIT_US)
                if (i >= 0) {
                    val into = codec.getInputBuffer(i) ?: return false
                    val n = extractor.readSampleData(into, 0)
                    if (n < 0 || extractor.sampleTime > endUs) {
                        codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val o = codec.dequeueOutputBuffer(info, WAIT_US)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val out = codec.outputFormat
                rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                float = out.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                    out.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            } else if (o >= 0) {
                val out = codec.getOutputBuffer(o)
                if (out != null && info.size > 0) {
                    if (!told) {
                        sink.format(rate, channels)
                        told = true
                    }
                    out.position(info.offset)
                    out.limit(info.offset + info.size)
                    val size = if (float) info.size / 2 else info.size
                    if (buffer.size < size) buffer = ByteArray(size)
                    if (float) {
                        // 32-bit float to 16-bit little-endian.
                        val floats = out.order(ByteOrder.nativeOrder()).asFloatBuffer()
                        var b = 0
                        while (floats.hasRemaining()) {
                            val s = (floats.get().coerceIn(-1f, 1f) * 32767f).toInt()
                            buffer[b++] = (s and 0xff).toByte()
                            buffer[b++] = (s shr 8 and 0xff).toByte()
                        }
                    } else {
                        out.get(buffer, 0, size)
                    }
                    sink.pcm(buffer, size)
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return told
            }
        }
        // Out of time, as with a slow stream: what was decoded so far still counts.
        return told
    }

    private companion object {
        const val WAIT_US = 10_000L
        const val TIMEOUT_MS = 5 * 60_000L
    }
}
