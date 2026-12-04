package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.model.Chapter
import java.io.InputStream
import java.nio.charset.Charset

/**
 * The ID3v2.3 or v2.4 `CHAP` frames at the start of [input], titled by their embedded `TIT2`, in
 * order. Empty when there is no ID3v2 tag or no chapters. Only the tag is read, not the audio.
 */
fun readId3Chapters(input: InputStream): List<Chapter> {
    val header = input.readNBytes(10)
    if (header.size < 10 || header[0] != 'I'.code.toByte() || header[1] != 'D'.code.toByte() || header[2] != '3'.code.toByte()) {
        return emptyList()
    }
    val version = header[3].toInt()
    if (version != 3 && version != 4) return emptyList()
    val size = syncsafe(header, 6)
    val tag = input.readNBytes(size)
    return frames(tag, 0, tag.size, version)
        .filter { it.id == "CHAP" }
        .mapNotNull { chapterOf(tag, it, version) }
        .sortedBy { it.startMs }
}

private class Frame(val id: String, val start: Int, val size: Int)

private fun frames(data: ByteArray, from: Int, to: Int, version: Int): List<Frame> {
    val out = mutableListOf<Frame>()
    var at = from
    while (at + 10 <= to) {
        val id = String(data, at, 4, Charsets.ISO_8859_1)
        if (!id.all { it in 'A'..'Z' || it in '0'..'9' }) break
        val size = if (version == 4) syncsafe(data, at + 4) else int(data, at + 4)
        if (size < 0 || at + 10 + size > to) break
        out += Frame(id, at + 10, size)
        at += 10 + size
    }
    return out
}

private fun chapterOf(data: ByteArray, frame: Frame, version: Int): Chapter? {
    val end = frame.start + frame.size
    var at = frame.start
    while (at < end && data[at] != 0.toByte()) at++
    at++ // the element id's terminator
    if (at + 16 > end) return null
    val startMs = int(data, at).toLong() and 0xffffffffL
    at += 16 // start and end times, start and end offsets
    val title = frames(data, at, end, version).firstOrNull { it.id == "TIT2" }?.let { text(data, it) }
    return Chapter(title.orEmpty(), startMs)
}

private fun text(data: ByteArray, frame: Frame): String? {
    if (frame.size < 1) return null
    val charset: Charset = when (data[frame.start].toInt()) {
        1 -> Charsets.UTF_16
        2 -> Charsets.UTF_16BE
        3 -> Charsets.UTF_8
        else -> Charsets.ISO_8859_1
    }
    return String(data, frame.start + 1, frame.size - 1, charset).trimEnd('\u0000').trim().ifEmpty { null }
}

private fun int(b: ByteArray, at: Int) =
    (b[at].toInt() and 0xff shl 24) or (b[at + 1].toInt() and 0xff shl 16) or (b[at + 2].toInt() and 0xff shl 8) or (b[at + 3].toInt() and 0xff)

private fun syncsafe(b: ByteArray, at: Int) =
    (b[at].toInt() and 0x7f shl 21) or (b[at + 1].toInt() and 0x7f shl 14) or (b[at + 2].toInt() and 0x7f shl 7) or (b[at + 3].toInt() and 0x7f)
