plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKmpLibrary)
}

val engineDir: Directory = rootProject.layout.projectDirectory.dir("engine")
val rustProfile: Provider<String> = providers.gradleProperty("rustProfile")

val cargoBuildHost = tasks.register<CargoHostBuild>("cargoBuildHost") {
    description = "Builds the engine library for this machine."
    workspace.set(engineDir)
    sources.from(engineSources())
    profile.set(rustProfile)
    library.set(engineDir.file(rustProfile.map { "target/$it/${RustHost.libraryFile}" }))
}

val generateBindings = tasks.register<UniffiBindgen>("generateBindings") {
    description = "Generates the Kotlin bindings from the engine library."
    workspace.set(engineDir)
    profile.set(rustProfile)
    library.set(cargoBuildHost.flatMap { it.library })
    outputDir.set(layout.buildDirectory.dir("generated/uniffi"))
}

// JNA finds the desktop library on the classpath under its platform folder.
val hostLibrary = tasks.register<Sync>("hostLibrary") {
    from(cargoBuildHost.flatMap { it.library })
    into(layout.buildDirectory.dir("generated/rust/desktop/${RustHost.jnaPrefix}"))
}

kotlin {
    jvmToolchain(17)
    android {
        namespace = "ca.taibo.mediaplayer.core.engine"
        compileSdk = 37
        minSdk = libs.versions.minSdk.get().toInt()
    }
    jvm("desktop")

    sourceSets {
        // The generated bindings and the code calling them are JVM Kotlin, shared by both targets.
        androidMain {
            kotlin.srcDir(generateBindings.flatMap { it.outputDir })
            kotlin.srcDir("src/jvmShared/kotlin")
            dependencies {
                implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")
            }
        }
        getByName("desktopMain") {
            kotlin.srcDir(generateBindings.flatMap { it.outputDir })
            kotlin.srcDir("src/jvmShared/kotlin")
            resources.srcDir(hostLibrary.map { it.destinationDir.parentFile })
            dependencies {
                implementation(libs.jna)
            }
        }
        getByName("desktopTest").dependencies {
            implementation(libs.kotlin.test)
        }
    }
}
