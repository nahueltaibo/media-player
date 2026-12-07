package ca.taibo.mediaplayer.app.update

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun releaseJson(tag: String, vararg assets: String, prerelease: Boolean = false) = """
    {"tag_name":"$tag","draft":false,"prerelease":$prerelease,"body":"Fixes \"things\"\nand more é",
     "assets":[${assets.joinToString(",") { """{"name":"$it","size":1234,"browser_download_url":"https://example.test/$it","uploader":null}""" }}]}
"""

private fun latest(build: Int) = releaseJson(
    "v0.2.$build", "media-player-v0.2.$build-32bit.apk", "media-player-v0.2.$build.apk", "media-player-v0.2.$build.msi",
)

class ReleasesTest {
    @Test
    fun readsGitHubsAnswer() {
        val release = parseRelease(latest(215))!!
        assertEquals(215, release.build)
        assertEquals("0.2.215", release.version)
        assertEquals("Fixes \"things\"\nand more é", release.notes)
        assertEquals(3, release.assets.size)
        assertEquals(1234L, release.assets[0].size)
    }

    @Test
    fun picksTheFileForEachDevice() {
        val release = parseRelease(latest(215))!!
        assertEquals("media-player-v0.2.215.apk", UpdateTarget.Android64.pick(release)?.name)
        assertEquals("media-player-v0.2.215-32bit.apk", UpdateTarget.Android32.pick(release)?.name)
        assertEquals("media-player-v0.2.215.msi", UpdateTarget.Windows.pick(release)?.name)
        assertNull(UpdateTarget.Windows.pick(parseRelease(releaseJson("v0.2.9", "a.apk"))!!))
    }

    @Test
    fun skipsPreReleasesAndOddTags() {
        assertNull(parseRelease(releaseJson("v0.2.300", "a.apk", prerelease = true)))
        assertNull(parseRelease(releaseJson("qa-demos", "a.apk")))
        assertEquals(12, buildNumberOf("v0.2.12"))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class UpdaterTest {
    private class FakeHttp(var feed: String) : ReleaseHttp {
        var fail: Exception? = null
        val downloads = mutableListOf<String>()
        override suspend fun text(url: String): String = fail?.let { throw it } ?: feed
        override suspend fun download(url: String, file: String, onProgress: (Float?) -> Unit) {
            onProgress(0.5f)
            downloads += url
        }
    }

    private class FakeInstaller(override val needsRestart: Boolean) : UpdateInstaller {
        val installed = mutableListOf<String>()
        var answer: InstallProblem? = null
        override suspend fun install(file: String, release: Release): InstallProblem? = answer.also { installed += file }
    }

    private fun TestScope.updater(http: ReleaseHttp, installer: UpdateInstaller, build: Int = 210, target: UpdateTarget = UpdateTarget.Android64) =
        Updater(build, "0.2.$build", target, "https://feed.test", http, installer, "/tmp/u", backgroundScope)

    @Test
    fun findsANewerRelease() = runTest(UnconfinedTestDispatcher()) {
        val found = mutableListOf<Int>()
        val u = updater(FakeHttp(latest(215)), FakeInstaller(false)).apply { onFound = { found += it.build } }
        u.check().join()
        assertEquals(215, assertIs<UpdateState.Available>(u.state.value).release.build)
        u.check().join()
        assertEquals(listOf(215), found, "one notification per release")
    }

    @Test
    fun sameOrOlderIsUpToDate() = runTest(UnconfinedTestDispatcher()) {
        val u = updater(FakeHttp(latest(210)), FakeInstaller(false))
        u.check().join()
        assertIs<UpdateState.UpToDate>(u.state.value)
    }

    @Test
    fun aFailedCheckSaysWhy() = runTest(UnconfinedTestDispatcher()) {
        val http = FakeHttp(latest(215)).apply { fail = IOException("HTTP 404 from api.github.com") }
        val u = updater(http, FakeInstaller(false))
        u.check().join()
        val failed = assertIs<UpdateState.Failed>(u.state.value)
        assertTrue("404" in failed.message)
        assertNull(failed.release)
    }

    @Test
    fun androidDownloadsTheRightApkAndInstallsAtOnce() = runTest(UnconfinedTestDispatcher()) {
        val http = FakeHttp(latest(215))
        val installer = FakeInstaller(needsRestart = false)
        val u = updater(http, installer, target = UpdateTarget.Android32)
        u.check().join()
        u.update()
        runCurrent()
        assertEquals(listOf("https://example.test/media-player-v0.2.215-32bit.apk"), http.downloads)
        assertEquals(listOf("/tmp/u/media-player-v0.2.215-32bit.apk"), installer.installed)
        assertIs<UpdateState.Installing>(u.state.value)
        u.installFinished(null)
        assertIs<UpdateState.UpToDate>(u.state.value)
    }

    @Test
    fun windowsWaitsForRestart() = runTest(UnconfinedTestDispatcher()) {
        val installer = FakeInstaller(needsRestart = true)
        val u = updater(FakeHttp(latest(215)), installer, target = UpdateTarget.Windows)
        u.check().join()
        u.update()
        runCurrent()
        assertEquals("/tmp/u/media-player-v0.2.215.msi", assertIs<UpdateState.Ready>(u.state.value).file)
        assertTrue(installer.installed.isEmpty())
        u.update()
        runCurrent()
        assertEquals(listOf("/tmp/u/media-player-v0.2.215.msi"), installer.installed)
    }

    @Test
    fun missingPermissionRetriesWithoutDownloadingAgain() = runTest(UnconfinedTestDispatcher()) {
        val http = FakeHttp(latest(215))
        val installer = FakeInstaller(false).apply { answer = InstallProblem.NeedsPermission("Allow it") }
        val u = updater(http, installer)
        u.check().join()
        u.update()
        runCurrent()
        assertTrue(assertIs<UpdateState.Failed>(u.state.value).needsPermission)
        installer.answer = null
        u.update()
        runCurrent()
        assertEquals(1, http.downloads.size)
        assertEquals(2, installer.installed.size)
        assertIs<UpdateState.Installing>(u.state.value)
    }

    @Test
    fun dismissHidesThatRelease() = runTest(UnconfinedTestDispatcher()) {
        val u = updater(FakeHttp(latest(215)), FakeInstaller(false))
        u.check().join()
        u.dismiss()
        assertEquals(215, u.dismissed.value)
    }

    @Test
    fun localBuildsOnlyCheckWhenAsked() = runTest(UnconfinedTestDispatcher()) {
        val u = updater(FakeHttp(latest(215)), FakeInstaller(false), build = 0)
        u.start(firstDelayMs = 10)
        advanceTimeBy(1_000)
        assertEquals(UpdateState.Idle, u.state.value)
        val ci = updater(FakeHttp(latest(215)), FakeInstaller(false), build = 210)
        ci.start(firstDelayMs = 10)
        advanceTimeBy(1_000)
        assertIs<UpdateState.Available>(ci.state.value)
    }
}
