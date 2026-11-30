plugins {
    alias(libs.plugins.androidLibrary)
}

android {
    namespace = "ca.taibo.mediaplayer.player"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core:playback"))
    api(project(":core:cast"))
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.coroutines.android)
    implementation(libs.coroutines.guava)
    implementation(libs.cast.framework)
    implementation(libs.mediarouter)
    testImplementation(libs.kotlin.test.junit)
}
