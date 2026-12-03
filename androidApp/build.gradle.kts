plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
}

val minSdkVersion = libs.versions.minSdk.get().toInt()

android {
    namespace = "ca.taibo.mediaplayer"
    compileSdk = 37
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        applicationId = "ca.taibo.mediaplayer"
        minSdk = minSdkVersion
        targetSdk = 36
        // CI passes the run number so every release installs over the last one.
        val build = System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 1
        versionCode = build
        versionName = "0.2.$build"
        // Only ABIs the engine is built for; JNA alone would add more that can't load it.
        ndk { abiFilters += providers.gradleProperty("rustAbis").get().split(",").map(String::trim) }
    }

    signingConfigs {
        // One debug key for every machine and run, so any debug build installs over another.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("release") {
            val keystore = System.getenv("SIGNING_KEYSTORE")
            if (keystore != null) {
                storeFile = file(keystore)
                storePassword = System.getenv("SIGNING_PASSWORD")
                keyAlias = System.getenv("SIGNING_ALIAS") ?: "release"
                keyPassword = System.getenv("SIGNING_PASSWORD")
            }
        }
    }

    buildTypes {
        // Debug builds install beside the release app, so QA never replaces or wipes the owner's copy.
        debug {
            applicationIdSuffix = ".debug"
            manifestPlaceholders["appLabel"] = "Media Player Debug"
        }
        release {
            manifestPlaceholders["appLabel"] = "Media Player"
            // Without a release key, sign with the debug key so the APK still installs.
            signingConfig = if (System.getenv("SIGNING_KEYSTORE") != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val cargoBuildAndroid = tasks.register<CargoAndroidBuild>("cargoBuildAndroid") {
    description = "Cross-compiles the engine library for the app's Android ABIs."
    workspace.set(rootProject.layout.projectDirectory.dir("engine"))
    ndkDirectory.set(androidComponents.sdkComponents.ndkDirectory)
    sources.from(engineSources())
    profile.set(providers.gradleProperty("rustProfile"))
    abis.set(providers.gradleProperty("rustAbis").map { it.split(",").map(String::trim) })
    minSdk.set(minSdkVersion)
    outputDir.set(layout.buildDirectory.dir("generated/rust/jniLibs"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(cargoBuildAndroid, CargoAndroidBuild::outputDir)
        variant.buildConfigFields?.put(
            "TMDB_API_KEY",
            tmdbApiKey().map { com.android.build.api.variant.BuildConfigField("String", "\"$it\"", "TMDB key, or empty") },
        )
        variant.buildConfigFields?.put(
            "OPENSUBTITLES_API_KEY",
            openSubtitlesApiKey().map { com.android.build.api.variant.BuildConfigField("String", "\"$it\"", "OpenSubtitles key, or empty") },
        )
        variant.buildConfigFields?.put(
            "PODCASTINDEX_API_KEY",
            podcastIndexApiKey().map { com.android.build.api.variant.BuildConfigField("String", javaString(it), "Podcast Index key, or empty") },
        )
        variant.buildConfigFields?.put(
            "PODCASTINDEX_API_SECRET",
            podcastIndexApiSecret().map { com.android.build.api.variant.BuildConfigField("String", javaString(it), "Podcast Index secret, or empty") },
        )
    }
}

dependencies {
    implementation(project(":ui:app"))
    implementation(project(":core:engine"))
    implementation(project(":core:db"))
    implementation(project(":core:streaming"))
    implementation(project(":core:cast"))
    implementation(project(":player:android"))
    implementation(libs.activity.compose)
    implementation(libs.media3.ui)
}
