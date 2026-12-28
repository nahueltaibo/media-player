plugins {
    alias(libs.plugins.androidLibrary)
}

android {
    namespace = "ca.taibo.mediaplayer.player"
    compileSdk = 37

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    // Media3 builds items through android.net.Uri, which the plain JVM test jar only stubs.
    testOptions.unitTests.isReturnDefaultValues = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core:playback"))
    api(project(":core:cast"))
    implementation(libs.media3.exoplayer)
    // DefaultMediaSourceFactory finds it by reflection, for .m3u8 URLs.
    runtimeOnly(libs.media3.hls)
    // DefaultRenderersFactory finds FfmpegAudioRenderer by reflection.
    runtimeOnly(project(":player:ffmpeg"))
    implementation(libs.media3.session)
    implementation(libs.coroutines.android)
    implementation(libs.coroutines.guava)
    implementation(libs.cast.framework)
    implementation(libs.mediarouter)
    testImplementation(libs.kotlin.test.junit)
    // An in-memory library for the browse tree's tests.
    testImplementation(libs.sqldelight.jvm)
}
