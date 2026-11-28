import java.util.Base64

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.androidKmpLibrary)
}

kotlin {
    jvmToolchain(17)
    android {
        namespace = "ca.taibo.mediaplayer.shared"
        compileSdk = 37
        minSdk = 26
    }
    jvm("desktop")

    sourceSets {
        commonMain.dependencies {
            api(project(":runtime:js"))
            api(project(":search"))
            api(project(":library"))
            api(project(":storage"))
            implementation(libs.kotlinx.io)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.coroutines.test)
        }
    }
}

// Plugins under /plugins ship inside the app as optional installs. They're still
// JavaScript plugins: the user reviews and installs them like any other.
val pluginsDir = rootProject.layout.projectDirectory.dir("plugins").asFile
val bundledOut = layout.buildDirectory.dir("generated/bundled/kotlin")
val generateBundledPlugins = tasks.register("generateBundledPlugins") {
    inputs.dir(pluginsDir)
    outputs.dir(bundledOut)
    val outDir = bundledOut.get().asFile
    val source = pluginsDir
    doLast {
        val encoder = Base64.getEncoder()
        val entries = source.listFiles().orEmpty().filter { File(it, "manifest.json").isFile }.sortedBy { it.name }.map { dir ->
            val manifest = File(dir, "manifest.json").readText()
            val entry = Regex(""""entry"\s*:\s*"([^"]+)"""").find(manifest)?.groupValues?.get(1) ?: "plugin.js"
            "    BundledPlugin(\"${dir.name}\", \"${encoder.encodeToString(manifest.toByteArray())}\", \"${encoder.encodeToString(File(dir, entry).readBytes())}\"),"
        }
        val file = File(outDir, "ca/taibo/mediaplayer/app/BundledPlugins.kt")
        file.parentFile.mkdirs()
        file.writeText(
            "package ca.taibo.mediaplayer.app\n\n" +
                "// Generated from /plugins by generateBundledPlugins. Don't edit.\n" +
                "internal val bundledPluginSources = listOf(\n" + entries.joinToString("\n") + "\n)\n",
        )
    }
}
kotlin.sourceSets.commonMain { kotlin.srcDir(generateBundledPlugins) }
