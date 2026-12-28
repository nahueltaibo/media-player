plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKmpLibrary)
}

kotlin {
    jvmToolchain(17)
    android {
        namespace = "ca.taibo.mediaplayer.core.jellyfin"
        compileSdk = 37
        minSdk = libs.versions.minSdk.get().toInt()
    }
    jvm("desktop")

    sourceSets {
        commonMain.dependencies {
            api(project(":core:streaming"))
            api(libs.coroutines.core)
        }
        // The Jellyfin SDK is JVM only, so the code that calls it is shared by both targets.
        androidMain {
            kotlin.srcDir("src/jvmShared/kotlin")
            dependencies {
                implementation(libs.jellyfin.api)
                implementation(libs.jellyfin.model)
                implementation(libs.jellyfin.okhttp)
                runtimeOnly(libs.slf4j.nop)
            }
        }
        getByName("desktopMain") {
            kotlin.srcDir("src/jvmShared/kotlin")
            dependencies {
                implementation(libs.jellyfin.api)
                implementation(libs.jellyfin.model)
                implementation(libs.jellyfin.okhttp)
                runtimeOnly(libs.slf4j.nop)
            }
        }
        getByName("desktopTest").dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.coroutines.test)
        }
    }
}
