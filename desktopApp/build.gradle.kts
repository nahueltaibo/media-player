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
