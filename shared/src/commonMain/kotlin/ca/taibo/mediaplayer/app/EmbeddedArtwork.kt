package ca.taibo.mediaplayer.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.Source
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

/** Reads the picture stored in a local file's tags. [uri] is a song id from the local files plugin. */
fun interface EmbeddedArtwork {
    suspend fun read(uri: String): ByteArray?
}

/** Reads ID3v2 (MP3) and FLAC pictures from plain file paths. Other URIs and formats give null. */
object TagArtworkReader : EmbeddedArtwork {
    override suspend fun read(uri: String): ByteArray? = withContext(Dispatchers.IO) {
        val path = Path(uri)
        if (uri.contains("://") || !SystemFileSystem.exists(path)) return@withContext null
        runCatching { SystemFileSystem.source(path).buffered().use(TagPictures::read) }.getOrNull()
    }
}

/** Parsers for the picture blocks in audio file headers. Front covers win over other pictures. */
object TagPictures {
    private const val FRONT_COVER = 3
    private const val MAX_TAG = 32 * 1024 * 1024

    fun read(source: Source): ByteArray? {
        val magic = source.peek().readByteArray(4)
        return when {
            magic.size >= 3 && magic.decodeToString(0, 3) == "ID3" -> id3(source)
            magic.size == 4 && magic.decodeToString() == "fLaC" -> flac(source)
            else -> null
        }
    }

    private fun id3(source: Source): ByteArray? {
        val header = source.readByteArray(10)
        val version = header[3].toInt()
        val flags = header[5].toInt()
        val size = syncsafe(header, 6)
        if (size > MAX_TAG || version !in 2..4) return null
        var tag = source.readByteArray(size)
        if (flags and 0x80 != 0 && version < 4) tag = unsync(tag)
        var pos = 0
        if (flags and 0x40 != 0 && version >= 3) pos = if (version == 3) 4 + int(tag, 0) else syncsafe(tag, 0)
        val idLen = if (version == 2) 3 else 4
        val headerLen = if (version == 2) 6 else 10
        var best: Pair<Int, ByteArray>? = null
        while (pos + headerLen <= tag.size && tag[pos] != 0.toByte()) {
            val id = tag.decodeToString(pos, pos + idLen)
            val len = when (version) {
                2 -> ((tag[pos + 3].toInt() and 0xff) shl 16) or ((tag[pos + 4].toInt() and 0xff) shl 8) or (tag[pos + 5].toInt() and 0xff)
                3 -> int(tag, pos + 4)
                else -> syncsafe(tag, pos + 4)
            }
            val start = pos + headerLen
            if (len <= 0 || start + len > tag.size) break
            var body = tag.copyOfRange(start, start + len)
            if (version == 4 && tag[pos + 9].toInt() and 0x02 != 0) body = unsync(body)
            val picture = when (id) {
                "APIC" -> apic(body)
                "PIC" -> pic(body)
                else -> null
            }
            if (picture != null && (best == null || picture.first == FRONT_COVER && best.first != FRONT_COVER)) best = picture
            pos = start + len
        }
        return best?.second
    }

    /** encoding, MIME type ending in 0, picture type, description, data. */
    private fun apic(body: ByteArray): Pair<Int, ByteArray>? {
        val mimeEnd = body.zeroAt(1).takeIf { it >= 0 } ?: return null
        val type = body.getOrNull(mimeEnd + 1)?.toInt() ?: return null
        val dataStart = afterText(body, body[0].toInt(), mimeEnd + 2) ?: return null
        return type to body.copyOfRange(dataStart, body.size)
    }

    /** ID3v2.2: encoding, three-letter format, picture type, description, data. */
    private fun pic(body: ByteArray): Pair<Int, ByteArray>? {
        if (body.size < 6) return null
        val dataStart = afterText(body, body[0].toInt(), 5) ?: return null
        return body[4].toInt() to body.copyOfRange(dataStart, body.size)
    }

    /** Skips a terminated string: one zero byte for Latin-1 and UTF-8, two aligned ones for UTF-16. */
    private fun afterText(body: ByteArray, encoding: Int, from: Int): Int? {
        if (encoding == 1 || encoding == 2) {
            var i = from
            while (i + 1 < body.size) {
                if (body[i] == 0.toByte() && body[i + 1] == 0.toByte()) return i + 2
                i += 2
            }
            return null
        }
        return body.zeroAt(from).takeIf { it >= 0 }?.plus(1)
    }

    private fun flac(source: Source): ByteArray? {
        source.skip(4)
        var best: Pair<Int, ByteArray>? = null
        while (true) {
            val header = source.readByteArray(4)
            val last = header[0].toInt() and 0x80 != 0
            val type = header[0].toInt() and 0x7f
            val len = ((header[1].toInt() and 0xff) shl 16) or ((header[2].toInt() and 0xff) shl 8) or (header[3].toInt() and 0xff)
            if (type == 6) {
                val block = source.readByteArray(len)
                val pictureType = int(block, 0)
                var p = 4
                p += 4 + int(block, p)
                p += 4 + int(block, p)
                p += 16
                val dataLen = int(block, p)
                val data = block.copyOfRange(p + 4, p + 4 + dataLen)
                if (best == null || pictureType == FRONT_COVER && best.first != FRONT_COVER) best = pictureType to data
            } else {
                source.skip(len.toLong())
            }
            if (last) return best?.second
        }
    }

    private fun int(b: ByteArray, at: Int) =
        ((b[at].toInt() and 0xff) shl 24) or ((b[at + 1].toInt() and 0xff) shl 16) or ((b[at + 2].toInt() and 0xff) shl 8) or (b[at + 3].toInt() and 0xff)

    private fun syncsafe(b: ByteArray, at: Int) =
        ((b[at].toInt() and 0x7f) shl 21) or ((b[at + 1].toInt() and 0x7f) shl 14) or ((b[at + 2].toInt() and 0x7f) shl 7) or (b[at + 3].toInt() and 0x7f)

    /** Undoes ID3 unsynchronisation, where every 0xFF is followed by an inserted 0x00. */
    private fun unsync(b: ByteArray): ByteArray {
        val out = ByteArray(b.size)
        var n = 0
        var i = 0
        while (i < b.size) {
            out[n++] = b[i]
            if (b[i] == 0xFF.toByte() && i + 1 < b.size && b[i + 1] == 0.toByte()) i++
            i++
        }
        return out.copyOf(n)
    }

    private fun ByteArray.zeroAt(from: Int): Int {
        for (i in from until size) if (this[i] == 0.toByte()) return i
        return -1
    }
}
