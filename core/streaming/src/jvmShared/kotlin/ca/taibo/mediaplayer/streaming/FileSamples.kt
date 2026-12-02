package ca.taibo.mediaplayer.streaming

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

private const val CHUNK = 64 * 1024

/** The size and first and last 64 KiB of what [channel] reads; null for a file under 64 KiB. */
fun sampleChannel(channel: FileChannel): FileSample? {
    val size = channel.size()
    if (size < CHUNK) return null
    fun read(at: Long): ByteArray {
        val buffer = ByteBuffer.allocate(CHUNK)
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, at + buffer.position()) < 0) error("The file ended early.")
        }
        return buffer.array()
    }
    return FileSample(size, read(0), read(size - CHUNK))
}

/** [sampleChannel] for a plain file path. */
fun sampleFile(path: String): FileSample? =
    File(path).takeIf { it.isFile }?.let { file -> RandomAccessFile(file, "r").use { sampleChannel(it.channel) } }
