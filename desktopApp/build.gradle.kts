import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.net.URI
import java.security.MessageDigest
import java.time.Duration

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":ui:app"))
    implementation(project(":core:engine"))
    implementation(project(":core:db"))
    implementation(project(":core:streaming"))
    implementation(project(":core:cast"))
    implementation(project(":core:app"))
    implementation(compose.desktop.currentOs)
    implementation(libs.coroutines.swing)
    // The generated engine bindings expose JNA types.
    implementation(libs.jna)
    testImplementation(libs.kotlin.test)
}

// The tests drive libmpv, and a call stuck in there would hold up CI until its job runs out of time.
tasks.test {
    timeout = Duration.ofMinutes(15)
}

// The service keys ship in the jar as the APK ships them in BuildConfig.
val keyResources = tasks.register("keyResources") {
    val keys = mapOf("tmdb.key" to tmdbApiKey(), "opensubtitles.key" to openSubtitlesApiKey())
    val dir = layout.buildDirectory.dir("generated/keys")
    // Hashes, so the keys themselves stay out of Gradle's task history.
    keys.forEach { (name, key) -> inputs.property("$name.hash", key.map(::sha256)) }
    outputs.dir(dir)
    doLast { keys.forEach { (name, key) -> dir.get().file(name).asFile.apply { parentFile.mkdirs() }.writeText(key.get()) } }
}

// The build number, as in the MSI's version, so the app can tell when a release is newer.
val buildNumberResource = tasks.register("buildNumberResource") {
    val number = System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 0
    val dir = layout.buildDirectory.dir("generated/build-number")
    inputs.property("number", number)
    outputs.dir(dir)
    doLast { dir.get().file("build.number").asFile.apply { parentFile.mkdirs() }.writeText(number.toString()) }
}

sourceSets.main { resources.srcDir(keyResources); resources.srcDir(buildNumberResource) }

// Video plays through libmpv. The Windows installer carries a pinned build of it beside the app;
// elsewhere the system's libmpv is used, as from `apt install libmpv2`.
val libmpvUrl = "https://downloads.sourceforge.net/project/mpv-player-windows/libmpv/mpv-dev-x86_64-20261108-git-55d3feb45c.7z"
val libmpvSha256 = "7c147cb7ceaba717414e782ef4398de728f679db6e86daaa8aeb175670cb7994"
val windowsHost = System.getProperty("os.name").lowercase().startsWith("windows")
val libmpv = tasks.register("libmpv") {
    val dir = layout.buildDirectory.dir("libmpv")
    val archive = layout.buildDirectory.file("downloads/mpv-dev.7z")
    val windows = windowsHost
    val url = libmpvUrl
    val expected = libmpvSha256
    inputs.property("url", libmpvUrl)
    inputs.property("windows", windows)
    outputs.dir(dir)
    doLast {
        val out = dir.get().asFile.apply { deleteRecursively(); mkdirs() }
        if (!windows) return@doLast
        val file = archive.get().asFile
        fun sum() = MessageDigest.getInstance("SHA-256").let { md ->
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    md.update(buffer, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }
        if (!file.isFile || sum() != expected) {
            file.parentFile.mkdirs()
            URI(url).toURL().openStream().use { input -> file.outputStream().use { input.copyTo(it) } }
        }
        val sum = sum()
        check(sum == expected) { "libmpv download has SHA-256 $sum, expected $expected" }
        // Windows' own tar is bsdtar, which reads 7z.
        val target = File(out, "windows").apply { mkdirs() }
        val tar = ProcessBuilder("tar", "-xf", file.absolutePath, "-C", target.absolutePath, "libmpv-2.dll").inheritIO().start()
        check(tar.waitFor() == 0) { "tar couldn't extract libmpv-2.dll" }
    }
}

compose.desktop {
    application {
        mainClass = "ca.taibo.mediaplayer.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            // jlink only bundles the modules listed here. Without java.sql the installed app crashes at start
            // (SQLDelight's SQLite JDBC driver); the rest cover HTTPS, JNA and the JVM's own diagnostics.
            modules("java.sql", "java.naming", "java.management", "java.net.http", "jdk.unsupported", "jdk.crypto.ec", "jdk.accessibility")
            appResourcesRootDir.set(layout.dir(libmpv.map { it.outputs.files.singleFile }))
            packageName = "MediaPlayer"
            // The installer's license page, in plain text (jpackage shows Markdown raw). It also keeps the wizard
            // (license, progress, Finish): with no folder page and no license, the MSI installs behind a bare progress box.
            licenseFile.set(project.file("installer/NOTICES.txt"))
            // CI passes the run number, as the APK's versionName does, so every MSI upgrades the last one.
            packageVersion = "0.2.${System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 0}"
            windows {
                iconFile.set(project.file("icons/MediaPlayer.ico"))
                // Fixed, so Windows treats each new MSI as an upgrade of the installed one, not a second app.
                upgradeUuid = "2db2b4ed-581d-472c-aefa-7429276d687d"
                // No install folder page: with it, every upgrade stops to ask whether to install into the existing
                // C:\Program Files\MediaPlayer folder. Upgrades replace the old version in place (upgradeUuid above).
                dirChooser = false
                // Start menu and desktop shortcuts. An empty group puts the Start menu entry at the top level of
                // "All apps", as most apps do; left unset, jpackage files it under a folder named "Unknown".
                menu = true
                menuGroup = ""
                shortcut = true
            }
            linux.iconFile.set(project.file("icons/MediaPlayer.png"))
        }
    }
}
