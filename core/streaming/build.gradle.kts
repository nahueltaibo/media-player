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
            implementation(project(":core:library"))
            api(libs.coroutines.core)
        }
        // The cache's file moves are plain java.io, shared by both targets.
        androidMain {
            kotlin.srcDir("src/jvmShared/kotlin")
        }
        getByName("desktopMain") {
            kotlin.srcDir("src/jvmShared/kotlin")
        }
        getByName("desktopTest").dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.coroutines.test)
        }
    }
}
