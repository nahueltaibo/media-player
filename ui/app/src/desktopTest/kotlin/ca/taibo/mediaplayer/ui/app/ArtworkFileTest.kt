package ca.taibo.mediaplayer.ui.app

import coil3.Uri
import coil3.filePath
import coil3.toUri
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class ArtworkFileTest {
    // What FileArtworkStore stores on Windows: File.toURI().toString().
    private val windowsCover = "file:/C:/Users/Nahuel%20T/.media-player/artwork/ab12.img"

    @Test
    fun coilsOwnParserMisreadsAWindowsFileUri() {
        // The bug: the drive letter's colon ends the scheme, so no file fetcher takes it.
        assertNotEquals("file", windowsCover.toUri(separator = "\\").scheme)
    }

    @Test
    fun aWindowsCoverBecomesANativePath() {
        val model = imageModel(windowsCover, separator = "\\") as Uri
        assertEquals("file", model.scheme)
        assertEquals("C:\\Users\\Nahuel T\\.media-player\\artwork\\ab12.img", model.filePath)
    }

    @Test
    fun aUnixCoverKeepsItsPath() {
        val model = imageModel("file:/home/n/.media-player/artwork/ab12.img", separator = "/") as Uri
        assertEquals("file", model.scheme)
        assertEquals("/home/n/.media-player/artwork/ab12.img", model.filePath)
    }

    @Test
    fun anAuthorityIsDropped() {
        assertEquals("/C:/a.img", fileUri("file:///C:/a.img"))
        assertEquals("/data/a.img", fileUri("file://localhost/data/a.img"))
    }

    @Test
    fun accentsAndEscapesDecode() {
        assertEquals("/C:/Música/Café 100%.img", fileUri("file:/C:/M%C3%BAsica/Caf%C3%A9%20100%25.img"))
        assertEquals("/C:/Música/a.img", fileUri("file:/C:/Música/a.img"))
    }

    @Test
    fun otherUrlsPassThrough() {
        val tmdb = "https://image.tmdb.org/t/p/w342/p.jpg"
        assertEquals(tmdb, imageModel(tmdb))
        assertNull(fileUri(tmdb))
    }
}
