package ca.taibo.mediaplayer.streaming

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class FileCacheTest {
    private val dir = createTempDirectory("media-cache").toFile()

    private fun file(name: String) = File(dir, name).apply {
        parentFile.mkdirs()
        writeText("1")
    }

    @Test
    fun episodeFilesAndPartialDownloadsAreRemovedAndTheRestKept() {
        file("downloads/pod_ep_1.download.mp3.part")
        file("pod_ep_2.mp3")
        val track = file("mb_track_3.flac")
        val book = file("local_book_4.m4b")

        FileCache(dir).removeEpisodeFiles()

        assertFalse(File(dir, "downloads").exists())
        assertEquals(setOf(track.name, book.name), dir.list()!!.toSet())
    }

    @Test
    fun aMissingCacheFolderIsFine() {
        FileCache(File(dir, "absent")).removeEpisodeFiles()
    }
}
