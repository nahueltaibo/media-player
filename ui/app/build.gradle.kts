plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.androidKmpLibrary)
}

kotlin {
    jvmToolchain(17)
    android {
        namespace = "ca.taibo.mediaplayer.ui.app"
        compileSdk = 37
        minSdk = libs.versions.minSdk.get().toInt()
    }
    jvm("desktop")

    sourceSets {
        commonMain.dependencies {
            api(project(":ui:design"))
            api(project(":core:library"))
            api(project(":core:playback"))
            api(project(":core:streaming"))
            api(project(":core:cast"))
            api(project(":core:app"))
            implementation(libs.navigationevent.compose)
            implementation(libs.coil.compose)
            implementation(libs.reorderable)
        }
        androidMain.dependencies {
            implementation(libs.coil.network)
        }
        getByName("desktopMain").dependencies {
            implementation(libs.coil.network)
        }
        getByName("desktopTest").dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.coroutines.test)
        }
    }
}
