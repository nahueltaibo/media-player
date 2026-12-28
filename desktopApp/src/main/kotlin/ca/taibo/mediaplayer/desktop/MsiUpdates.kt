package ca.taibo.mediaplayer.desktop

import ca.taibo.mediaplayer.app.update.DEFAULT_UPDATE_FEED
import ca.taibo.mediaplayer.app.update.InstallProblem
import ca.taibo.mediaplayer.app.update.Release
import ca.taibo.mediaplayer.app.update.UpdateInstaller
import ca.taibo.mediaplayer.app.update.UpdateTarget
import ca.taibo.mediaplayer.app.update.Updater
import ca.taibo.mediaplayer.app.update.UrlReleaseHttp
import kotlinx.coroutines.CoroutineScope
import java.io.File

/**
 * The updater for the Windows app: the release's MSI, installed by "Restart to update". Null
 * elsewhere, where the app isn't installed from an MSI.
 */
fun desktopUpdater(scope: CoroutineScope, exit: () -> Unit): Updater? {
    if (!System.getProperty("os.name").lowercase().startsWith("windows")) return null
    val build = builtInBuildNumber()
    val dir = File(System.getProperty("java.io.tmpdir"), "media-player-update").apply {
        listFiles()?.forEach { it.delete() }
    }
    return Updater(
        installedBuild = build,
        installedVersion = "0.2.$build",
        target = UpdateTarget.Windows,
        // QA points a build at its own feed with this variable.
        feedUrl = System.getenv("MEDIAPLAYER_UPDATE_FEED")?.takeIf { it.isNotBlank() } ?: DEFAULT_UPDATE_FEED,
        http = UrlReleaseHttp(),
        installer = MsiInstaller(exit),
        downloadDir = dir.absolutePath,
        scope = scope,
        log = { System.err.println("Updates: $it") },
    )
}

// Written into the jar by the build: CI's run number, as in the MSI's version; 0 for local builds.
internal fun builtInBuildNumber(): Int =
    Thread.currentThread().contextClassLoader.getResourceAsStream("build.number")
        ?.use { it.readBytes().decodeToString().trim().toIntOrNull() } ?: 0

/**
 * Installs an MSI once the app has closed. A small script waits for this process to end, so
 * Windows never reports "Files in Use", runs msiexec with its progress bar (Windows may ask for
 * admin rights), then starts the updated app again.
 */
class MsiInstaller(private val exit: () -> Unit) : UpdateInstaller {
    override val needsRestart = true

    override suspend fun install(file: String, release: Release): InstallProblem? {
        val msi = File(file)
        if (!msi.isFile) return InstallProblem.Failed("The downloaded installer is missing.")
        val pid = ProcessHandle.current().pid()
        // The jpackage launcher, MediaPlayer.exe, hosts the JVM; a dev run (java.exe) isn't started again.
        val exe = ProcessHandle.current().info().command().orElse(null)?.takeIf { it.endsWith("MediaPlayer.exe", ignoreCase = true) }
        val log = File(msi.parentFile, "install.log")
        val script = File(msi.parentFile, "install-update.cmd")
        script.writeText(
            buildString {
                appendLine("@echo off")
                appendLine("title Updating Media Player")
                appendLine(":wait")
                appendLine("tasklist /FI \"PID eq $pid\" /NH | find \"$pid\" >nul && (timeout /t 1 /nobreak >nul & goto wait)")
                appendLine("msiexec /i \"${msi.absolutePath}\" /passive /norestart /l*v \"${log.absolutePath}\"")
                if (exe != null) appendLine("start \"\" \"$exe\"")
            }.replace("\n", "\r\n"),
        )
        return try {
            // Its own console, which outlives this process; nothing reads its output once the app is gone.
            ProcessBuilder("cmd.exe", "/c", script.absolutePath)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            exit()
            null
        } catch (e: Exception) {
            InstallProblem.Failed("The installer didn't start: ${e.message}")
        }
    }
}
