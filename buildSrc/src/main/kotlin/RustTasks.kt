import org.gradle.api.DefaultTask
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
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import javax.inject.Inject

/** File name and JNA resource folder of the engine library on the machine running Gradle. */
object RustHost {
    private val os = System.getProperty("os.name").lowercase()
    private val arm = System.getProperty("os.arch").let { it == "aarch64" || it == "arm64" }

    val libraryFile: String = when {
        os.startsWith("windows") -> "mediaplayer_ffi.dll"
        os.startsWith("mac") -> "libmediaplayer_ffi.dylib"
        else -> "libmediaplayer_ffi.so"
    }

    /** Where JNA looks for the library on the classpath. */
    val jnaPrefix: String = when {
        os.startsWith("windows") -> "win32-x86-64"
        os.startsWith("mac") -> if (arm) "darwin-aarch64" else "darwin-x86-64"
        else -> if (arm) "linux-aarch64" else "linux-x86-64"
    }
}

/** Builds `mediaplayer-ffi` for the machine running Gradle: the desktop app and the JVM tests. */
abstract class CargoHostBuild : DefaultTask() {
    @get:Inject abstract val exec: ExecOperations

    @get:Internal abstract val workspace: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input abstract val profile: Property<String>

    @get:OutputFile abstract val library: RegularFileProperty

    @TaskAction
    fun build() {
        exec.exec {
            workingDir = workspace.get().asFile
            commandLine("cargo", "build", "--locked", "-p", "mediaplayer-ffi", "--profile", profile.get())
        }
    }
}

/** Generates the Kotlin bindings from a built `mediaplayer-ffi` library. */
abstract class UniffiBindgen : DefaultTask() {
    @get:Inject abstract val exec: ExecOperations

    @get:Inject abstract val fs: FileSystemOperations

    @get:Internal abstract val workspace: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val library: RegularFileProperty

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        // The generator is a build tool, so it builds unoptimized. With the library's thin-LTO profile,
        // rustc hung for an hour optimizing it on the Windows runner.
        fs.delete { delete(outputDir) }
        exec.exec {
            workingDir = workspace.get().asFile
            commandLine(
                "cargo", "run", "--locked", "-q", "-p", "uniffi-bindgen", "--profile", "dev", "--",
                "generate", "--library", library.get().asFile.absolutePath, "--language", "kotlin",
                "--out-dir", outputDir.get().asFile.absolutePath, "--no-format",
            )
        }
    }
}

/** Cross-compiles `mediaplayer-ffi` for Android with cargo-ndk and lays it out as `jniLibs`. */
abstract class CargoAndroidBuild : DefaultTask() {
    @get:Inject abstract val exec: ExecOperations

    @get:Inject abstract val fs: FileSystemOperations

    @get:Internal abstract val workspace: DirectoryProperty

    @get:Internal abstract val ndkDirectory: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input abstract val profile: Property<String>

    @get:Input abstract val abis: ListProperty<String>

    @get:Input abstract val minSdk: Property<Int>

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun build() {
        val targets = abis.get().flatMap { listOf("-t", it) }
        exec.exec {
            workingDir = workspace.get().asFile
            environment("ANDROID_NDK_HOME", ndkDirectory.get().asFile.absolutePath)
            commandLine(
                listOf("cargo", "ndk") + targets + listOf("-P", minSdk.get().toString(), "build", "--locked") +
                    listOf("-p", "mediaplayer-ffi", "--profile", profile.get()),
            )
        }
        // cargo-ndk's own copy step would also take dependencies' cdylibs; copy only ours.
        fs.sync {
            into(outputDir)
            for (abi in abis.get()) {
                from(workspace.dir("target/${triple(abi)}/${profile.get()}")) {
                    include("libmediaplayer_ffi.so")
                    into(abi)
                }
            }
        }
    }

    private fun triple(abi: String) = when (abi) {
        "arm64-v8a" -> "aarch64-linux-android"
        "armeabi-v7a" -> "armv7-linux-androideabi"
        "x86_64" -> "x86_64-linux-android"
        "x86" -> "i686-linux-android"
        else -> error("Unknown Android ABI: $abi")
    }
}

/** The engine's Rust sources, so Cargo reruns only when they change. */
fun org.gradle.api.Project.engineSources(): ConfigurableFileCollection {
    val engine = rootProject.layout.projectDirectory.dir("engine")
    return files(
        fileTree(engine) {
            include("Cargo.toml", "Cargo.lock", "rust-toolchain.toml", ".cargo/**", "crates/**", "vendor/**")
            exclude("**/target/**")
        },
    )
}
