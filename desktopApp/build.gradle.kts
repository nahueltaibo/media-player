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

// Podcast Index's key and secret ship the same way, each hashed as the task's input.
val podcastIndexKeyResource = tasks.register("podcastIndexKeyResource") {
    val key = podcastIndexApiKey()
    val secret = podcastIndexApiSecret()
    val dir = layout.buildDirectory.dir("generated/podcastindex")
    inputs.property("keyHash", key.map(::sha256))
    inputs.property("secretHash", secret.map(::sha256))
    outputs.dir(dir)
    doLast {
        dir.get().file("podcastindex.key").asFile.apply { parentFile.mkdirs() }.writeText(key.get())
        dir.get().file("podcastindex.secret").asFile.writeText(secret.get())
    }
}
sourceSets.main { resources.srcDir(tmdbKeyResource) }
sourceSets.main { resources.srcDir(podcastIndexKeyResource) }

compose.desktop {
    application {
        mainClass = "ca.taibo.mediaplayer.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "MediaPlayer"
            packageVersion = "0.2.0"
            windows.iconFile.set(project.file("icons/MediaPlayer.ico"))
            linux.iconFile.set(project.file("icons/MediaPlayer.png"))
        }
    }
}
