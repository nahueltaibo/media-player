import org.jetbrains.compose.desktop.application.dsl.TargetFormat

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

// The TMDB key ships in the jar as the APK ships it in BuildConfig.
val tmdbKeyResource = tasks.register("tmdbKeyResource") {
    val key = tmdbApiKey()
    val dir = layout.buildDirectory.dir("generated/tmdb")
    // A hash, so the key itself stays out of Gradle's task history.
    inputs.property("keyHash", key.map(::sha256))
    outputs.dir(dir)
    doLast { dir.get().file("tmdb.key").asFile.apply { parentFile.mkdirs() }.writeText(key.get()) }
}

sourceSets.main { resources.srcDir(tmdbKeyResource) }

compose.desktop {
    application {
        mainClass = "ca.taibo.mediaplayer.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "MediaPlayer"
            // CI passes the run number, as the APK's versionName does, so every MSI upgrades the last one.
            packageVersion = "0.2.${System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 0}"
            windows {
                iconFile.set(project.file("icons/MediaPlayer.ico"))
                // Fixed, so Windows treats each new MSI as an upgrade of the installed one, not a second app.
                upgradeUuid = "2db2b4ed-581d-472c-aefa-7429276d687d"
                menu = true
                shortcut = true
            }
            linux.iconFile.set(project.file("icons/MediaPlayer.png"))
        }
    }
}
