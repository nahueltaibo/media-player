plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKmpLibrary)
}

kotlin {
    jvmToolchain(17)
    android {
        namespace = "ca.taibo.mediaplayer.core.streaming"
        compileSdk = 37
        minSdk = libs.versions.minSdk.get().toInt()
    }
    jvm("desktop")

    sourceSets {
        commonMain.dependencies {
            api(project(":core:db"))
            api(project(":core:engine"))
            api(project(":core:playback"))
            // Books from torrents order and name their files as scanned books do, and read their chapters alike.
            api(project(":core:library"))
            api(libs.coroutines.core)
        }
        // The cache's file moves are plain java.io, shared by both targets.
        androidMain {
            kotlin.srcDir("src/jvmShared/kotlin")
        }
        getByName("desktopMain") {
            kotlin.srcDir("src/jvmShared/kotlin")
        }
        getByName("desktopTest") {
            // The fake engine and cache files, shared with the music and video tests.
            kotlin.srcDir("src/testShared/kotlin")
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.coroutines.test)
            }
        }
    }
}
