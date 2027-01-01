package com.garathon.flatdroid.setup

import android.content.Context
import com.garathon.flatdroid.alpine.AlpineEnvironment
import com.garathon.flatdroid.alpine.programs.AlpineChanges
import com.garathon.flatdroid.setup.rootfs.AndroidTarFs
import com.garathon.flatdroid.storage.AppData
import com.garathon.flatdroid.launcher.electron.ElectronSwap
import com.garathon.flatdroid.settings.LiveSettings
import com.garathon.flatdroid.settings.UserSettings
import com.garathon.flatdroid.settings.UserSettingsStore
import com.garathon.flatdroid.util.appScope
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.util.io.LineBuffer
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.garathon.flatdroid.storage.TempHomes
import java.io.File

/** Setup as the UI shows it. */
data class SetupUi(
    val running: Boolean = false,
    val completed: Set<SetupStep> = emptySet(),
    val current: SetupStep? = null,
    val failed: SetupStep? = null,
    val error: String? = null,
    val fraction: Float? = null,
    val detail: String = "",
    val log: List<String> = emptyList(),
    /** The user chose their settings for this setup; until then the settings screen shows. */
    val settingsChosen: Boolean = false,
    /** The Alpine environment is being reset (requested, or finishing after a restart): its own screen shows. */
    val resetting: Boolean = false,
) {
    val isComplete: Boolean get() = completed.containsAll(SetupStep.entries)
}

/** Process-wide setup state: written by [SetupService], read by the UI. */
object SetupController {
    private const val MAX_LOG_LINES = 400
    const val SETTINGS_FILE = "settings.properties"

    private val _state = MutableStateFlow(SetupUi())
    val state: StateFlow<SetupUi> = _state.asStateFlow()

    // Like the session's and the tasks' logs: lines are added cheaply and the list reaches the state a few times a second.
    private val logBuffer = LineBuffer(MAX_LOG_LINES, appScope)

    init {
        appScope.launch { logBuffer.lines.collect { lines -> _state.update { it.copy(log = lines) } } }
    }

    fun store(context: Context) = SetupStateStore(File(context.filesDir, "setup.properties"))
    fun settings(context: Context) = UserSettingsStore(File(context.filesDir, SETTINGS_FILE))

    /**
     * Flatdroid's saved settings, from the live copy ([LiveSettings.user]) when there is one, so
     * the main thread needn't read the file (null: none are saved yet). Anything that writes or
     * deletes the file goes through [UserSettingsStore.save] or [UserSettingsStore.loadLive].
     */
    fun saved(context: Context): UserSettings? = LiveSettings.user.value ?: settings(context).load()

    fun reset(context: Context, env: AlpineEnvironment = AlpineEnvironment.get(context)) = AlpineReset(
        pendingFile = File(context.filesDir, "alpine/reset-pending"),
        installer = env.installer,
        state = store(context),
        // Apps' caches go in every mode: an app that isn't installed again has its cache removed at
        // the next start anyway (Leftovers).
        temporary = env.temporaryFiles() + listOf(AppData.rootsDir(context), AppData.appTmpDir(context), AppData.sessionDir(context), TempHomes.root(context)) +
            ElectronSwap.temporaryFiles(env.cacheDir) + AppData.cacheRoot(context),
        flatpakFiles = listOf(
            AppData.electronDir(context), AppData.integrityDir(context), AppData.extraDataState(context), AppData.pendingReinstall(context),
        ),
        userData = listOf(
            AppData.root(context), AppData.launcherDir(context), AppData.settingsDir(context), File(context.filesDir, SETTINGS_FILE),
        ),
        fs = AndroidTarFs,
        userPackages = userPackagesFile(context),
        worldBeforeProgram = AlpineChanges.worldBeforeProgram(context),
    )

    /** The Alpine packages a reset noted for setup to add back. */
    fun userPackagesFile(context: Context) = File(context.filesDir, "alpine/user-packages")

    /**
     * Loads finished steps from disk, unless setup is running in this process. A pending reset
     * counts as nothing finished.
     */
    fun refresh(context: Context) {
        val saved = if (reset(context).isPending()) SetupState() else store(context).load()
        _state.update { if (it.running) it else it.copy(completed = saved.completed, settingsChosen = saved.settingsChosen) }
    }

    /** Records that setup started with the user's chosen settings. */
    fun settingsChosen(context: Context) {
        val store = store(context)
        store.save(store.load().copy(settingsChosen = true))
        _state.update { it.copy(settingsChosen = true) }
    }

    /** After a reset: nothing finished, but keep the log and the running flag. */
    fun cleared() = _state.update {
        it.copy(completed = emptySet(), settingsChosen = false, failed = null, error = null, current = null, fraction = null, detail = "", resetting = false)
    }

    /** A reset is under way, from the moment it is requested. */
    fun beginReset() = _state.update { it.copy(resetting = true, error = null) }

    /** Marks setup as running; false when it already was. */
    fun begin(): Boolean {
        var started = false
        _state.update {
            if (it.running) it else {
                started = true
                it.copy(running = true, failed = null, error = null, fraction = null, detail = "")
            }
        }
        if (started) logBuffer.clear()
        return started
    }

    fun end() = _state.update { it.copy(running = false, current = null, fraction = null, resetting = false) }

    /** An error outside any setup step, e.g. while resetting. */
    fun error(message: String) {
        DebugLog.w(message)
        _state.update { it.copy(error = message) }
    }

    val reporter = object : SetupReporter {
        override fun stepStarted(step: SetupStep) =
            _state.update { it.copy(current = step, fraction = null, detail = "") }

        override fun progress(fraction: Float?, detail: String) =
            _state.update { it.copy(fraction = fraction, detail = detail) }

        override fun log(line: String) {
            DebugLog.i(line)
            logBuffer.add(line)
        }

        override fun stepFinished(step: SetupStep) =
            _state.update { it.copy(completed = it.completed + step, current = null, fraction = null, detail = "") }

        override fun failed(step: SetupStep, message: String) {
            DebugLog.w { "Setup step $step failed: $message" }
            _state.update { it.copy(failed = step, error = message, current = null, fraction = null) }
        }
    }
}
