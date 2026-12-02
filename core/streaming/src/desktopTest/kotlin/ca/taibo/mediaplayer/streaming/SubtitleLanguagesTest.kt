package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.openMediaLibrary
import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleLanguagesTest {
    private val library = openMediaLibrary(null)

    @Test
    fun theDefaultsApplyUntilTheUserPicks() {
        val languages = SubtitleLanguages(library, listOf("es", "en"))
        assertEquals(listOf("es", "en"), languages.get())
        languages.set(listOf("FR", "en", "fr", "not a code"))
        assertEquals(listOf("fr", "en"), languages.get())
        assertEquals(listOf("fr", "en"), SubtitleLanguages(library, listOf("de")).get())
        languages.set(emptyList())
        assertEquals(listOf("es", "en"), languages.get())
    }

    @Test
    fun theDevicesLanguageComesFirstThenEnglish() {
        assertEquals(listOf("es", "en"), SubtitleLanguages.defaultsFor("es", "AR"))
        assertEquals(listOf("en"), SubtitleLanguages.defaultsFor("en", "CA"))
        assertEquals(listOf("pt-br", "en"), SubtitleLanguages.defaultsFor("pt", "BR"))
        assertEquals(listOf("pt-pt", "en"), SubtitleLanguages.defaultsFor("pt", "PT"))
        assertEquals(listOf("zh-tw", "en"), SubtitleLanguages.defaultsFor("zh", "TW"))
        assertEquals(listOf("en"), SubtitleLanguages.defaultsFor("", ""))
    }
}
