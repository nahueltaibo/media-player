package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.cast.TrackPublisher
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.library.FileArtworkStore
import ca.taibo.mediaplayer.library.FileFolderReader
import ca.taibo.mediaplayer.library.JaudiotaggerTagReader
import ca.taibo.mediaplayer.library.LibraryScanner
import ca.taibo.mediaplayer.playback.UnavailablePlayer
import ca.taibo.mediaplayer.streaming.FileCache
import ca.taibo.mediaplayer.streaming.SecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

class AppCoreTest {
    private val dir = Files.createTempDirectory("app-core").toFile()
    private val scope = CoroutineScope(SupervisorJob())
    private val library = openMediaLibrary(null)

    private object NoSecrets : SecretStore {
        override val available = false
        override fun read(name: String): String? = null
        override fun write(name: String, value: String?) = Unit
    }

    @AfterTest
    fun close() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private fun platform(local: UnavailablePlayer) = Platform(
        library = library,
        scanner = LibraryScanner(
            library, FileFolderReader(), JaudiotaggerTagReader(), FileArtworkStore(dir.resolve("artwork")),
            now = { 0L },
        ),
        files = FileCache(dir.resolve("cache")),
        secrets = NoSecrets,
        engineDir = dir.resolve("engine").absolutePath,
        catalogDir = dir.resolve("catalog").absolutePath,
        tmdbKey = "",
        scope = scope,
        castScope = scope,
        unmetered = null,
        localPlayer = { _, _ -> local },
        castFinders = { emptyList() },
        publisher = { sources, engine -> TrackPublisher(sources, engine) },
        now = { 0L },
        startEngine = { _, _ -> throw IllegalStateException("load failed", RuntimeException("no library")) },
    )

    @Test
    fun an_engine_that_does_not_load_leaves_local_playback() {
        val core = buildAppCore(platform(UnavailablePlayer()))

        assertNull(core.streaming)
        assertEquals("no library", core.engineError)
        assertFalse(library.streams.value)
        assertSame(core.casting.player, core.player)
    }

    @Test
    fun a_client_that_failed_to_open_is_tried_again_later_not_on_every_use() {
        var clock = 0L
        var attempts = 0
        val opener = Reopening({ clock }, retryMs = 1_000) {
            attempts++
            if (attempts == 1) throw IllegalStateException("no library") else "client"
        }
        assertNull(opener.get())
        clock += 500
        assertNull(opener.get())
        assertEquals(1, attempts)
        clock += 600
        assertEquals("client", opener.get())
        assertEquals("client", opener.get())
        assertEquals(2, attempts)
    }

    @Test
    fun a_platform_without_video_gets_no_video_services() {
        assertNull(buildAppCore(platform(UnavailablePlayer())).video)
    }
}
