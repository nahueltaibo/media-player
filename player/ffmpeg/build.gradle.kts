plugins {
    alias(libs.plugins.androidLibrary)
}

val minSdkVersion = libs.versions.minSdk.get().toInt()

android {
    namespace = "androidx.media3.decoder.ffmpeg"
    compileSdk = 37
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        minSdk = minSdkVersion
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val buildFfmpeg = tasks.register<FfmpegAndroidBuild>("buildFfmpeg") {
    description = "Builds Media3's FFmpeg audio decoder for the app's Android ABIs."
    script.set(layout.projectDirectory.file("build-ffmpeg.sh"))
    rootDir.set(rootProject.layout.projectDirectory)
    ndkDirectory.set(androidComponents.sdkComponents.ndkDirectory)
    ndkVersion.set(libs.versions.ndk)
    media3Version.set(libs.versions.media3)
    minSdk.set(minSdkVersion)
    abis.set(providers.gradleProperty("rustAbis").map { it.split(",").map(String::trim) })
    notices.from("src/main/assets/licenses/NOTICE.txt", rootProject.file("THIRD_PARTY_NOTICES.md"))
    cacheDir.set(rootProject.layout.projectDirectory.dir(".cache/ffmpeg"))
    javaDir.set(layout.buildDirectory.dir("generated/ffmpeg/java"))
    jniLibsDir.set(layout.buildDirectory.dir("generated/ffmpeg/jniLibs"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.java?.addGeneratedSourceDirectory(buildFfmpeg, FfmpegAndroidBuild::javaDir)
        variant.sources.jniLibs?.addGeneratedSourceDirectory(buildFfmpeg, FfmpegAndroidBuild::jniLibsDir)
    }
}

dependencies {
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.decoder)
    implementation(libs.androidx.annotation)
    compileOnly(libs.checker.qual)
}
