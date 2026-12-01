plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.androidKmpLibrary)
}

kotlin {
    jvmToolchain(17)
    android {
        namespace = "ca.taibo.mediaplayer.ui.design"
        compileSdk = 37
        minSdk = libs.versions.minSdk.get().toInt()
        // Compose resources (the bundled fonts) ship as Android assets.
        androidResources { enable = true }
    }
    jvm("desktop")

    sourceSets {
        commonMain.dependencies {
            api(libs.compose.runtime)
            api(libs.compose.foundation)
            api(libs.compose.ui)
            api(libs.compose.material3)
            api(libs.compose.icons)
            implementation(libs.compose.resources)
        }
    }
}

compose.resources {
    packageOfResClass = "ca.taibo.mediaplayer.ui.design.resources"
}
