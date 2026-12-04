plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKmpLibrary)
}

kotlin {
    jvmToolchain(17)
    android {
        namespace = "ca.taibo.mediaplayer.core.video"
        compileSdk = 37
        minSdk = libs.versions.minSdk.get().toInt()
    }
    jvm("desktop")

    sourceSets {
        commonMain.dependencies {
            api(project(":core:streaming"))
            implementation(project(":core:library"))
            api(libs.coroutines.core)
        }
        // Subtitle files and file samples are plain java.io, shared by both targets.
        androidMain {
            kotlin.srcDir("src/jvmShared/kotlin")
        }
        getByName("desktopMain") {
            kotlin.srcDir("src/jvmShared/kotlin")
        }
        getByName("desktopTest") {
            // The fake engine and cache files, shared with the music and video tests.
            kotlin.srcDir("../streaming/src/testShared/kotlin")
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.coroutines.test)
            }
        }
    }
}
