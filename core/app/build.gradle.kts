plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKmpLibrary)
}

kotlin {
    jvmToolchain(17)
    android {
        namespace = "ca.taibo.mediaplayer.core.app"
        compileSdk = 37
        minSdk = libs.versions.minSdk.get().toInt()
    }
    jvm("desktop")

    sourceSets {
        commonMain.dependencies {
            api(project(":core:cast"))
            api(project(":core:jellyfin"))
            api(project(":core:library"))
            api(project(":core:playback"))
            api(project(":core:streaming"))
            api(project(":core:music"))
            api(project(":core:video"))
            api(libs.coroutines.core)
        }
        // The update checker's HTTP client is plain java.net, shared by both targets.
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
