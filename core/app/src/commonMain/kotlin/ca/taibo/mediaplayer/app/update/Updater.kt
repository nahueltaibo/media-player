package ca.taibo.mediaplayer.app.update

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Fetches the release feed and downloads files; the platform's HTTP client. */
interface ReleaseHttp {
    /** The text at [url]. Throws on a network or HTTP error. */
    suspend fun text(url: String): String

    /** Saves [url] to [file], reporting the fraction done where the size is known. Throws on failure. */
    suspend fun download(url: String, file: String, onProgress: (Float?) -> Unit)
}

/** How a downloaded update gets onto the device. */
interface UpdateInstaller {
    /**
     * True where installing closes the app, as on Windows: the update waits for the user to choose
     * "Restart to update". False where the system installs it over the running app, as on Android.
     */
    val needsRestart: Boolean

    /** Installs [file]. Returns null once it is installing, or why it couldn't. */
    suspend fun install(file: String, release: Release): InstallProblem?
}

/** Why an update didn't install. */
sealed interface InstallProblem {
    val message: String

    /** The user has yet to let the app install apps; the platform showed where to. */
    data class NeedsPermission(override val message: String) : InstallProblem

    data class Failed(override val message: String) : InstallProblem
}

/** Where the update stands, for Settings and the banner. */
sealed interface UpdateState {
    data object Idle : UpdateState

    data object Checking : UpdateState

    /** The installed build is the newest. */
    data class UpToDate(val latest: String?) : UpdateState

    data class Available(val release: Release) : UpdateState

    /** [fraction] is null while the size is unknown. */
    data class Downloading(val release: Release, val fraction: Float?) : UpdateState

    /** Downloaded and waiting for the user to restart the app into it. */
    data class Ready(val release: Release, val file: String) : UpdateState

    /** Handed to the system, which may ask the user to confirm. */
    data class Installing(val release: Release) : UpdateState

    /**
     * [release] is set when the failure came after a new version was found, so Update can retry;
     * [file] when it was downloaded already, so the retry only installs.
     */
    data class Failed(
        val message: String,
        val release: Release?,
        val needsPermission: Boolean = false,
        val file: String? = null,
    ) : UpdateState
}

/**
 * Finds newer releases and installs them. It checks a while after launch and then every few hours,
 * and the user can check from Settings. [installedBuild] is this build's number; builds made
 * outside CI have none (0 or 1) and only check when asked.
 */
class Updater(
    val installedBuild: Int,
    val installedVersion: String,
    private val target: UpdateTarget,
    private val feedUrl: String,
    private val http: ReleaseHttp,
    private val installer: UpdateInstaller,
    /** A folder for downloads; the platform clears it as it likes. */
    private val downloadDir: String,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    /** The build whose banner the user closed; it stays in Settings. */
    private val _dismissed = MutableStateFlow<Int?>(null)
    val dismissed: StateFlow<Int?> = _dismissed.asStateFlow()

    val needsRestart get() = installer.needsRestart

    /** Called once per new release found, for a system notification. */
    var onFound: (Release) -> Unit = {}

    private var job: Job? = null
    private var announced: Int? = null
    private var installing: String? = null

    /** True for CI builds, which check on their own; a local build only checks when asked. */
    val checksOnItsOwn get() = installedBuild > 1

    /** Checks [firstDelayMs] after launch, then every [everyMs]. Builds outside CI never start this. */
    fun start(firstDelayMs: Long = 15_000, everyMs: Long = 6 * 60 * 60 * 1000L) {
        if (!checksOnItsOwn) return
        scope.launch {
            delay(firstDelayMs)
            while (true) {
                if (idle()) check().join()
                delay(everyMs)
            }
        }
    }

    // A background check never interrupts a download or an install.
    private fun idle() = when (_state.value) {
        is UpdateState.Downloading, is UpdateState.Installing, is UpdateState.Ready, UpdateState.Checking -> false
        else -> true
    }

    /** Looks for a newer release now. */
    fun check(): Job {
        job?.takeIf { it.isActive && _state.value == UpdateState.Checking }?.let { return it }
        _state.value = UpdateState.Checking
        return scope.launch {
            _state.value = try {
                val release = parseRelease(http.text(feedUrl))
                val asset = release?.let(target::pick)
                when {
                    release == null || release.build <= installedBuild || asset == null -> {
                        log("Update check: ${release?.tag ?: "no release"}; installed $installedBuild")
                        UpdateState.UpToDate(release?.version)
                    }
                    else -> {
                        log("Update check: ${release.tag} is newer than $installedBuild")
                        if (announced != release.build) {
                            announced = release.build
                            onFound(release)
                        }
                        UpdateState.Available(release)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Update check failed: $e")
                UpdateState.Failed("Couldn't check for updates: ${e.message ?: e::class.simpleName}", null)
            }
        }.also { job = it }
    }

    /** Downloads the update found, then installs it, or waits for [restart] where installing closes the app. */
    fun update() {
        val release = when (val s = _state.value) {
            is UpdateState.Available -> s.release
            is UpdateState.Failed -> {
                val release = s.release ?: return
                s.file?.let { file ->
                    job = scope.launch { install(release, file) }
                    return
                }
                release
            }
            is UpdateState.Ready -> return restart()
            else -> return
        }
        val asset = target.pick(release) ?: return
        job = scope.launch {
            _state.value = UpdateState.Downloading(release, null)
            val file = "$downloadDir/${asset.name}"
            try {
                http.download(asset.url, file) { fraction -> _state.value = UpdateState.Downloading(release, fraction) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Update download failed: $e")
                _state.value = UpdateState.Failed("The download failed: ${e.message ?: e::class.simpleName}", release)
                return@launch
            }
            if (installer.needsRestart) {
                _state.value = UpdateState.Ready(release, file)
            } else {
                install(release, file)
            }
        }
    }

    /** Closes the app and installs the downloaded update. */
    fun restart() {
        val ready = _state.value as? UpdateState.Ready ?: return
        scope.launch { install(ready.release, ready.file) }
    }

    private suspend fun install(release: Release, file: String) {
        installing = file
        _state.value = UpdateState.Installing(release)
        val problem = try {
            installer.install(file, release)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            InstallProblem.Failed(e.message ?: e::class.simpleName.orEmpty())
        }
        if (problem != null) {
            log("Update install failed: $problem")
            _state.value = UpdateState.Failed(problem.message, release, problem is InstallProblem.NeedsPermission, file)
        }
    }

    /** The system finished or abandoned an install it was confirming. */
    fun installFinished(problem: InstallProblem?) {
        val release = (_state.value as? UpdateState.Installing)?.release ?: return
        _state.value = if (problem == null) UpdateState.UpToDate(release.version) else UpdateState.Failed(problem.message, release, file = installing)
    }

    /** Hides the banner for this release. */
    fun dismiss() {
        _dismissed.value = when (val s = _state.value) {
            is UpdateState.Available -> s.release.build
            is UpdateState.Failed -> s.release?.build
            else -> null
        } ?: _dismissed.value
    }
}
