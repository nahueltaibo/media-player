package ca.taibo.mediaplayer.cast

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

enum class SubtitleFormat { Srt, Vtt }

/** How [s] reads, or null when devices can't show it, as with ASS or VobSub files. */
fun subtitleFormat(s: SubtitleSource): SubtitleFormat? {
    if (s.vtt) return SubtitleFormat.Vtt
    // The engine serves a torrent's subtitles as SRT unless it says VTT.
    if (s.loopback) return SubtitleFormat.Srt
    val name = s.id.substringAfterLast('/').substringAfterLast(':')
    return when (name.substringAfterLast('.', "").lowercase()) {
        "srt" -> SubtitleFormat.Srt
        "vtt" -> SubtitleFormat.Vtt
        else -> null
    }
}

/**
 * Text read from a subtitle file, decoded once and kept: a device fetches it again on every
 * seek. [read] may block; a failure is tried again on the next fetch.
 */
class SubtitleText(private val read: () -> ByteArray) {
    @Volatile private var text: String? = null

    fun decoded(): String = text ?: decodeSubtitle(read()).also { text = it }

    fun vtt(format: SubtitleFormat): String = decoded().let { if (format == SubtitleFormat.Vtt) it.removePrefix("﻿") else srtToVtt(it) }
}

/** Serves text made on demand by [text], as UTF-8 typed [mimeType]. */
class TextMedia(private val mimeType: String, private val text: () -> String) : ServedMedia {
    override fun open(range: String?): MediaResponse {
        val bytes = text().toByteArray(Charsets.UTF_8)
        return when (val r = ByteRange.parse(range, bytes.size.toLong())) {
            ByteRange.Whole -> MediaResponse(200, mimeType, bytes.size.toLong(), null, bytes.inputStream())
            is ByteRange.Part -> MediaResponse(
                206, mimeType, r.length, "bytes ${r.first}-${r.last}/${bytes.size}",
                bytes.inputStream(r.first.toInt(), r.length.toInt()),
            )
            ByteRange.Unsatisfiable -> MediaResponse(416, mimeType, 0, "bytes */${bytes.size}", null)
        }
    }
}

/**
 * Decodes a subtitle file: by its byte order mark, else as UTF-8 when it is valid UTF-8, else as
 * Latin-1, which older SRT files often are and which never fails.
 */
fun decodeSubtitle(bytes: ByteArray): String {
    fun starts(vararg b: Int) = bytes.size >= b.size && b.indices.all { bytes[it] == b[it].toByte() }
    return when {
        starts(0xEF, 0xBB, 0xBF) -> String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        starts(0xFF, 0xFE) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        starts(0xFE, 0xFF) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        else -> try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            String(bytes, Charsets.ISO_8859_1)
        }
    }
}

private val srtTime = Regex("""(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""")

/**
 * Converts SubRip text to WebVTT: a header, dots in the times and cue settings dropped. Cue
 * numbers stay as cue identifiers, which WebVTT allows.
 */
fun srtToVtt(srt: String): String {
    val lines = srt.removePrefix("﻿").replace("\r\n", "\n").replace('\r', '\n').split('\n')
    return buildString {
        append("WEBVTT\n\n")
        for (line in lines) {
            if ("-->" in line) {
                val times = srtTime.findAll(line).take(2).toList()
                if (times.size == 2) {
                    append(vttTime(times[0])).append(" --> ").append(vttTime(times[1])).append('\n')
                    continue
                }
            }
            append(line).append('\n')
        }
    }
}

private fun vttTime(m: MatchResult): String {
    val (h, min, s, ms) = m.destructured
    return "${h.padStart(2, '0')}:$min:$s.${ms.padEnd(3, '0')}"
}
