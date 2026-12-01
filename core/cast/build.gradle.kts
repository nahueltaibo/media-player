plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKmpLibrary)
}

kotlin {
    jvmToolchain(17)
    android {
        namespace = "ca.taibo.mediaplayer.core.cast"
        compileSdk = 37
        minSdk = libs.versions.minSdk.get().toInt()
    }
    jvm("desktop")

    sourceSets {
        commonMain.dependencies {
            api(project(":core:playback"))
            api(project(":core:streaming"))
            api(libs.coroutines.core)
        }
        // The LAN server and DLNA client are plain java.net, shared by both targets.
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
