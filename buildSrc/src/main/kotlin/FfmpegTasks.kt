import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import javax.inject.Inject

/**
 * Builds Media3's FFmpeg decoder extension with `player/ffmpeg/build-ffmpeg.sh`. Builds are kept in
 * [cacheDir] by a key of their inputs, so CI can cache that folder and skip the slow FFmpeg build.
 * On Windows the script runs in Docker, since FFmpeg's configure needs a POSIX shell and make.
 */
abstract class FfmpegAndroidBuild : DefaultTask() {
    @get:Inject abstract val exec: ExecOperations

    @get:Inject abstract val fs: FileSystemOperations

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val script: RegularFileProperty

    @get:Internal abstract val rootDir: DirectoryProperty

    @get:Internal abstract val ndkDirectory: DirectoryProperty

    @get:Input abstract val ndkVersion: Property<String>

    @get:Input abstract val media3Version: Property<String>

    @get:Input abstract val minSdk: Property<Int>

    @get:Input abstract val abis: ListProperty<String>

    /** Licence notices that must quote the build: its flags, the NDK version and minSdk. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val notices: ConfigurableFileCollection

    @get:Internal abstract val cacheDir: DirectoryProperty

    @get:OutputDirectory abstract val javaDir: DirectoryProperty

    @get:OutputDirectory abstract val jniLibsDir: DirectoryProperty

    @TaskAction
    fun build() {
        val key = MessageDigest.getInstance("SHA-256").run {
            update(script.get().asFile.readBytes())
            update("${media3Version.get()}|${ndkVersion.get()}|${minSdk.get()}".toByteArray())
            digest().joinToString("") { "%02x".format(it) }.take(16)
        }
        val root = cacheDir.get().asFile
        val cache = File(root, key)
        val missing = abis.get().filterNot {
            File(cache, "jniLibs/$it/libffmpegJNI.so").exists() && File(cache, "flags/$it.txt").exists()
        }
        if (missing.isNotEmpty() || !File(cache, "java").exists()) {
            run(cache, missing)
            root.listFiles()?.filter { it.name != key }?.forEach { it.deleteRecursively() }
        }
        checkNotices(cache)
        fs.sync {
            from(File(cache, "java"))
            into(javaDir)
        }
        fs.sync {
            into(jniLibsDir)
            for (abi in abis.get()) {
                from(File(cache, "jniLibs/$abi")) {
                    include("libffmpegJNI.so")
                    into(abi)
                }
            }
        }
    }

    private fun checkNotices(cache: File) {
        val required = abis.get().flatMap { File(cache, "flags/$it.txt").readLines() }.filter { it.isNotBlank() }.toSet() +
            listOf(ndkVersion.get(), "<target>${minSdk.get()}-")
        for (notice in notices) {
            // Notices may quote flags or wrap the link command with backslashes.
            val text = notice.readText().replace("\\\n", " ").replace("\"", "").replace(Regex("\\s+"), " ")
            val absent = required.filterNot { text.contains(it) }
            if (absent.isNotEmpty()) throw GradleException("${notice.name} doesn't match the FFmpeg build; add: ${absent.joinToString(" ")}")
        }
    }

    private fun run(cache: File, abis: List<String>) {
        val args = listOf(minSdk.get().toString(), media3Version.get()) + abis
        val windows = System.getProperty("os.name").lowercase().startsWith("windows")
        if (windows) requireDocker()
        exec.exec {
            if (windows) {
                val root = rootDir.get().asFile
                val rel = { f: File -> f.relativeTo(root).invariantSeparatorsPath }
                val command = "apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq " +
                    "--no-install-recommends ca-certificates curl git make unzip xz-utils >/dev/null && " +
                    (listOf("bash", rel(script.get().asFile), rel(cache), ndkVersion.get()) + args).joinToString(" ")
                commandLine(
                    "docker", "run", "--rm", "-v", "${root.absolutePath}:/src", "-v", "media-player-ndk:/ndk",
                    "-e", "NDK_CACHE=/ndk", "-w", "/src", DOCKER_IMAGE, "bash", "-c", command,
                )
            } else {
                commandLine(
                    listOf("bash", script.get().asFile.absolutePath, cache.absolutePath, ndkDirectory.get().asFile.absolutePath) + args,
                )
            }
        }
    }

    private fun requireDocker() {
        val running = runCatching {
            exec.exec {
                commandLine("docker", "info")
                isIgnoreExitValue = true
                standardOutput = OutputStream.nullOutputStream()
                errorOutput = OutputStream.nullOutputStream()
            }.exitValue == 0
        }.getOrDefault(false)
        if (!running) throw GradleException("Docker Desktop must be running to build FFmpeg on Windows")
    }

    private companion object {
        const val DOCKER_IMAGE = "ubuntu:24.04"
    }
}
