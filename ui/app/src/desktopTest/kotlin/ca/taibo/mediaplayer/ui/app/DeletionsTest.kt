package ca.taibo.mediaplayer.ui.app

import ca.taibo.mediaplayer.app.DeletePlan
import ca.taibo.mediaplayer.app.DeleteResult
import ca.taibo.mediaplayer.app.PlannedDownload
import ca.taibo.mediaplayer.app.PlannedFile
import ca.taibo.mediaplayer.model.MediaId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNull

class DeletionsTest {
    private val id = MediaId("local:movie:m")
    private val gb = 1024L * 1024 * 1024

    private fun plan(files: Int = 0, downloads: Int = 0, torrents: Set<String> = emptySet(), recycles: Boolean = false) = DeletePlan(
        items = setOf(id),
        files = List(files) { PlannedFile(id, "/w/$it.mkv", "/w", 2 * gb) },
        downloads = List(downloads) { PlannedDownload(id, "/c/$it.mkv", gb / 2) },
        torrents = torrents,
        needsAccess = emptySet(),
        recycles = recycles,
    )

    @Test
    fun the_menu_names_the_delete_that_fits_where_the_bytes_are() {
        assertEquals("Delete from device", deleteLabel(plan(files = 1, downloads = 1), streamed = true))
        assertEquals("Remove download", deleteLabel(plan(downloads = 1), streamed = false))
        assertEquals("Remove download", deleteLabel(plan(torrents = setOf("h")), streamed = true))
        assertNull(deleteLabel(plan(torrents = setOf("h")), streamed = false))
        assertNull(deleteLabel(plan(), streamed = false))
    }

    @Test
    fun the_dialog_says_where_the_files_go() {
        assertEquals("2 files (4.0 GB) will go to the Recycle Bin.", confirmLine(plan(files = 2, recycles = true)))
        assertEquals(
            "1 file (2.0 GB) will be deleted from this device. This can't be undone.",
            confirmLine(plan(files = 1)),
        )
    }

    @Test
    fun the_result_says_what_happened_and_what_failed() {
        assertEquals("Moved 3 files to the Recycle Bin", resultLine(DeleteResult(0, 3, 0, 0, emptyList())))
        assertEquals("Deleted 1 file. Removed 2 downloads", resultLine(DeleteResult(1, 0, 2, 0, emptyList())))
        assertEquals(
            "Deleted 10 files. 2 files couldn't be deleted (read-only)",
            resultLine(DeleteResult(10, 0, 0, 0, listOf("a.mkv: read-only", "b.mkv: read-only"))),
        )
        assertEquals("1 file couldn't be deleted", resultLine(DeleteResult(0, 0, 0, 0, listOf("a.mkv"))))
        assertEquals("Removed the downloaded data", resultLine(DeleteResult(0, 0, 0, 1, emptyList())))
    }

    @Test
    fun sizes_read_in_megabytes_or_gigabytes() {
        assertEquals("820 MB", bytesLabel(820L * 1024 * 1024))
        assertEquals("8.4 GB", bytesLabel((8.44 * gb).toLong()))
        assertEquals("12 KB", bytesLabel(12 * 1024))
    }

    @Test
    fun sizes_round_instead_of_cutting_off() {
        val mb = 1024L * 1024
        assertEquals("3.1 MB", bytesLabel((3.12 * mb).toLong()))
        assertEquals("2.5 MB", bytesLabel((2.46 * mb).toLong()))
        assertEquals("609 KB", bytesLabel(609L * 1024))
        assertEquals("1 KB", bytesLabel(10))
        assertEquals("1.0 MB", bytesLabel(1000L * 1024))
        assertEquals("1.0 GB", bytesLabel(1000L * mb))
        assertEquals("15 MB", bytesLabel((14.6 * mb).toLong()))
    }

    @Test
    fun folder_access_names_the_folders_and_what_to_tap() {
        assertEquals("Movies and Camera", andList(listOf("Movies", "Camera")))
        assertEquals("A, B and C", andList(listOf("A", "B", "C")))
        val one = accessLine(listOf("Movies"))
        assertTrue("Movies" in one && "Use this folder" in one && "Allow" in one, one)
    }
}
