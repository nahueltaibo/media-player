package ca.taibo.mediaplayer.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ModelTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun normalizesDecorations() {
        assertEquals("bohemian rhapsody", normalizeName("Bohemian Rhapsody - Remastered 2011"))
        assertEquals("sorry", normalizeName("Sorry (feat. Someone)"))
        assertEquals("cancion", normalizeName("Canción"))
    }

    @Test
    fun strongestSharedKeyDecides() {
        val a = Song(id = "1", title = "Song", artist = "Band", mbid = "m1", durationMs = 200_000)
        assertFalse(a.isSameRecordingAs(a.copy(mbid = "m2")), "different MusicBrainz IDs never merge")
        assertTrue(a.isSameRecordingAs(a.copy(mbid = null, isrc = "X")), "falls back to names")
        assertTrue(a.isSameRecordingAs(Song(id = "2", title = "song (Remastered)", artist = "BAND", durationMs = 202_000)))
        assertFalse(a.isSameRecordingAs(Song(id = "2", title = "Song", artist = "Band", durationMs = 260_000)), "live cut")
    }

    @Test
    fun sourcesKeepUnknownKindsForTransports() {
        val source = json.decodeFromString(Source.serializer(), """{"kind":"torrent","infoHash":"abc","fileIndex":3}""")
        assertIs<Source.Transported>(source)
        assertEquals("abc", source.infoHash)
        val back = json.decodeFromString(Source.serializer(), json.encodeToString(Source.serializer(), source))
        assertEquals(source, back)
        assertEquals(Source.Url("https://x/a.mp3"), json.decodeFromString(Source.serializer(), """{"kind":"url","url":"https://x/a.mp3"}"""))
    }
}
