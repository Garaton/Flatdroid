package com.garathon.flatdroid.ui.home

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.garathon.flatdroid.alpine.AlpineEnvironment
import com.garathon.flatdroid.alpine.programs.AlpineProgramIds
import com.garathon.flatdroid.flatpak.catalog.Catalog
import com.garathon.flatdroid.flatpak.integrity.PendingReinstall
import com.garathon.flatdroid.shortcuts.Shortcuts
import com.garathon.flatdroid.storage.AppData
import com.garathon.flatdroid.flatpak.FlatpakInstallation
import com.garathon.flatdroid.flatpak.tasks.FlatpakTask
import com.garathon.flatdroid.flatpak.tasks.FlatpakTasks
import com.garathon.flatdroid.flatpak.InstalledApp
import com.garathon.flatdroid.flatpak.InstalledApps
import com.garathon.flatdroid.session.Sensor
import com.garathon.flatdroid.session.SessionController
import com.garathon.flatdroid.session.SessionState
import com.garathon.flatdroid.setup.PackageGroup
import com.garathon.flatdroid.setup.SetupController
import com.garathon.flatdroid.setup.rootfs.AndroidTarFs
import com.garathon.flatdroid.setup.rootfs.deleteTree
import com.garathon.flatdroid.storage.AppFiles
import com.garathon.flatdroid.storage.sizes.AppStorage
import com.garathon.flatdroid.ui.home.FlatdroidStorage.Part
import com.garathon.flatdroid.storage.sizes.SavedSizes
import com.garathon.flatdroid.storage.sizes.StorageSizes
import com.garathon.flatdroid.storage.tasks.StorageTasks
import com.garathon.flatdroid.util.debug.DebugLog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

/** A launch on hold while the user answers a question. */
data class PendingLaunch(
    val appId: String,
    val prepareElectron: Boolean,
    /** The Alpine packages the user agreed to add before this launch ([SessionState.PackagesOffer]). */
    val addPackages: PackageGroup? = null,
    /** The app's terminal instead of the app ([com.garathon.flatdroid.launcher.LaunchOptions.shell]). */
    val shell: Boolean = false,
)

/**
 * A launch on hold for the microphone and camera questions asked before it (notifications off):
 * [remaining] to ask, the first now, and the [answers] so far.
 */
data class LaunchQuestions(val launch: PendingLaunch, val remaining: List<Sensor>, val answers: Map<Sensor, Boolean>) {
    val asking: Sensor get() = remaining.first()
}

/** Installed apps for the home list; reloaded after Flatpak tasks, sessions and setup. */
class HomeViewModel(app: Application) : AndroidViewModel(app) {
    private val _apps = MutableStateFlow<List<InstalledApp>?>(null)
    /** Apps whose uninstall has started: gone from the list at once, back if the task ends with them still installed. */
    private val uninstalling = MutableStateFlow<Set<String>>(emptySet())
    /** Null until first loaded. */
    val apps: StateFlow<List<InstalledApp>?> = combine(_apps, uninstalling) { list, gone -> list?.filter { it.id !in gone } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The app the user started from Flatdroid's window and whose viewer hasn't opened yet: it opens once the app is up and the window is in front (kept through rotation). */
    @Volatile var autoOpenApp: String? = null

    /**
     * What waits for an answer, kept here because the window is rebuilt by a rotation and the
     * question or Android's permission dialog shouldn't be lost to it.
     * An app to launch once the notification permission has been answered.
     */
    @Volatile var pendingLaunch: String? = null

    /** Setup's first Start is waiting for the notification permission's answer. */
    @Volatile var pendingSetup = false

    /** A launch waiting for the microphone and camera questions. */
    var launchQuestions by mutableStateOf<LaunchQuestions?>(null)

    /** The same while Android's permission dialog, opened by an Allow, is up. */
    @Volatile var launchPermission: LaunchQuestions? = null

    /** Installs or updates waiting for the answer to the mobile data question, in order. */
    var meteredQuestion by mutableStateOf<List<FlatpakTask>?>(null)

    private val _installLink = MutableStateFlow<String?>(null)

    /** The Flathub app ID a link asked to install, until the user confirms or dismisses it. */
    val installLink: StateFlow<String?> = _installLink.asStateFlow()

    fun requestInstall(appId: String) { _installLink.value = appId }

    fun clearInstallLink() { _installLink.value = null }

    private val _shortcutLaunch = MutableStateFlow<String?>(null)

    /** The app a home-screen shortcut asked to start, until the window has started (or refused) it. */
    val shortcutLaunch: StateFlow<String?> = _shortcutLaunch.asStateFlow()

    fun requestShortcutLaunch(appId: String) {
        _shortcutLaunch.value = appId
        _launchCover.value = appId
    }

    fun clearShortcutLaunch() { _shortcutLaunch.value = null }

    private val _launchCover = MutableStateFlow<String?>(null)

    /**
     * The app a shortcut started, while its start covers the window ([LaunchCover]): from the first
     * frame until its viewer opens, so the window's own moves (back to Home) aren't seen.
     */
    val launchCover: StateFlow<String?> = _launchCover.asStateFlow()

    fun clearLaunchCover() { _launchCover.value = null }

    /** The last app handed to the session (set as the launch starts, after any question). */
    @Volatile var lastStarted: String? = null

    /** An uninstall of [appIds] has started (at once, or from the queue): they leave the list now, not when the task ends. */
    private fun uninstallStarted(appIds: List<String>) {
        hiddenSince = FlatpakTasks.ui.value.generation
        uninstalling.update { it + appIds }
    }

    /** The task generation the apps were hidden in: they are listed again once a task has ended since. */
    @Volatile private var hiddenSince = 0

    init {
        viewModelScope.launch {
            FlatpakTasks.ui.map { it.running as? FlatpakTask.Uninstall }.distinctUntilChanged().collect { task -> task?.let { uninstallStarted(it.appIds) } }
        }
        viewModelScope.launch {
            merge(
                FlatpakTasks.ui.distinctUntilChangedBy { it.generation }.map { },
                // A launch records the last-opened time.
                SessionController.ui.distinctUntilChangedBy { it.state is SessionState.Running }.map { },
                // Setup after a reset brings kept Flatpaks back while the screen stays open.
                SetupController.state.distinctUntilChangedBy { it.isComplete && !it.running }.map { },
            ).collect { reload() }
        }
    }

    /** The reload under way: a newer one replaces it, so a slow read from before a change can't overwrite a later one. */
    private var reloadJob: Job? = null

    fun reload() {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch(Dispatchers.IO) {
            val list = try {
                InstalledApps(getApplication()).list()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            ensureActive()
            // A failed read keeps the list there was (a half-deployed install must not read as "no apps").
            if (list != null) _apps.value = list else if (_apps.value == null) _apps.value = emptyList()
            // Home-screen shortcuts follow what is installed (an uninstall from the terminal too).
            if (list != null) Shortcuts.sync(getApplication(), list)
            // The task is over: what is still installed (an uninstall that was cancelled) is listed again.
            val tasks = FlatpakTasks.ui.value
            if (tasks.running == null && tasks.generation > hiddenSince) uninstalling.value = emptySet()
        }
    }

    private val _storage = MutableStateFlow<Map<String, AppStorage>>(emptyMap())
    /** Measured storage by app ID; an app is missing until [measureStorage] has run for it. */
    val storage: StateFlow<Map<String, AppStorage>> = _storage.asStateFlow()

    private val _flatdroidStorage = MutableStateFlow<FlatdroidStorage?>(null)
    val flatdroidStorage: StateFlow<FlatdroidStorage?> = _flatdroidStorage.asStateFlow()

    fun measureStorage(appId: String) {
        // The last sizes stay shown, marked as measuring, until the new ones are in.
        _storage.update { m -> m[appId]?.let { m + (appId to it.copy(measuring = true)) } ?: m }
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            // Not while a Flatpak task or setup changes everything; measured again once it ends.
            val saved = SavedSizes.app(context, appId) ?: return@launch
            val measured = AppStorage(
                app = saved.app,
                cache = StorageSizes.contents(File(AppData.cacheRoot(context), appId)) + StorageSizes.contents(File(AppData.runningCacheRoot(context), appId)),
                privateHome = saved.privateHome,
                settings = saved.settings,
            )
            _storage.update { it + (appId to measured) }
        }
    }

    /**
     * Flatdroid's storage, part by part: what was measured before shows at once, marked as being
     * measured again, and each part replaces it as soon as it is in (the shared hidden files, then
     * the apps, the cache, and last the runtimes and the rest, the slowest).
     */
    fun measureFlatdroid() {
        // One run at a time: a newer one replaces the run under way, which would mark parts fresh
        // that the newer one is about to measure again (and walk the same folders twice).
        synchronized(this) {
            measureJob?.cancel()
            measureJob = viewModelScope.launch(Dispatchers.IO) {
                val context = getApplication<Application>()
                val installed = installedIds()
                val ids = SavedSizes.appIds(context)
                _flatdroidStorage.update { (it ?: lastKnownStorage(context, ids, installed)).copy(stale = Part.entries.toSet()) }
                fun done(part: Part, change: (FlatdroidStorage) -> FlatdroidStorage) {
                    // The walks can't be interrupted: a run that was replaced meanwhile drops its result.
                    ensureActive()
                    _flatdroidStorage.update { it?.let { s -> change(s).copy(stale = s.stale - part) } }
                }
                done(Part.SHARED_DOTFILES) { it.copy(sharedDotfiles = StorageSizes.of(AppData.sharedDotfilesDir(context))) }
                // Not while a Flatpak task changes everything: the parts left keep their earlier sizes, marked.
                val apps = ids.associateWith { SavedSizes.app(context, it) ?: return@launch }
                done(Part.APPS) { it.withApps(apps, installed) }
                // With the browser's index, which Clear all caches removes too.
                done(Part.CACHE) { it.copy(cache = StorageSizes.of(context.cacheDir) + StorageSizes.of(AppData.workDir(context)) + StorageSizes.of(Catalog.dir(context))) }
                val shared = SavedSizes.shared(context) ?: return@launch
                val runtimeSizes = SavedSizes.runtimes(context) ?: return@launch
                val unusedRuntimes = unusedRuntimes(runtimeSizes.keys)
                done(Part.SHARED) { it.copy(runtimes = shared.runtimes, other = shared.other, runtimeSizes = runtimeSizes, unusedRuntimes = unusedRuntimes) }
            }
        }
    }

    private var measureJob: Job? = null

    /** The parts saved before (perhaps from before a change), for showing until measured again. */
    private fun lastKnownStorage(context: Application, ids: Set<String>, installed: Set<String>): FlatdroidStorage {
        var storage = FlatdroidStorage()
        val apps = ids.associateWith { SavedSizes.lastApp(context, it) }
        if (apps.values.none { it == null }) storage = storage.withApps(apps.mapValues { it.value!! }, installed)
        SavedSizes.lastShared(context)?.let { storage = storage.copy(runtimes = it.runtimes, other = it.other) }
        SavedSizes.lastRuntimes(context)?.let { storage = storage.copy(runtimeSizes = it, unusedRuntimes = unusedRuntimes(it.keys)) }
        return storage
    }


    /** Deletes the app's cache; not while it runs. */
    fun clearCache(appId: String) = whileIdle(appId) {
        AndroidTarFs.deleteTree(File(AppData.cacheRoot(getApplication()), appId))
    }

    /** The hidden files apps share when they opt in; not while an app runs or a storage task uses files. */
    fun resetSharedDotfiles() {
        if (SessionController.isBusy || StorageTasks.busy) return
        viewModelScope.launch(Dispatchers.IO) {
            AndroidTarFs.deleteTree(AppData.sharedDotfilesDir(getApplication()))
            measureFlatdroid()
        }
    }

    /** Every app's cache, and the browser's index and screenshots; not while an app runs. */
    fun clearAllCaches() {
        if (SessionController.isBusy) return
        viewModelScope.launch(Dispatchers.IO) {
            AndroidTarFs.deleteTree(AppData.cacheRoot(getApplication()))
            Catalog.clear(getApplication())
            _storage.update { m -> m.mapValues { it.value.copy(measuring = true) } }
            measureFlatdroid()
        }
    }

    /** Deletes the settings and other files ([AppFiles]) of apps that aren't installed; not while anything runs. */
    fun clearUnusedAppData() = whileAllIdle { context, appId ->
        AppFiles.dirs(File(AppData.root(context), appId), appId).forEach { AndroidTarFs.deleteTree(it) }
        AppData.settingsFile(context, appId).delete()
        AppData.scrollFile(context, appId).delete()
    }

    /**
     * For an app that isn't installed: deletes its private home ([privateHome]) or its app data
     * with Flatdroid's settings for it; its folder goes when nothing is left, and so does its row.
     */
    fun deleteUninstalled(appId: String, privateHome: Boolean) {
        if (StorageTasks.busyWith(appId)) return
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            if (appId in installedIds() || appId in returning(context)) return@launch
            SavedSizes.forget(context, appId)
            try {
                if (privateHome) {
                    AndroidTarFs.deleteTree(AppData.privateHome(context, appId))
                } else {
                    AppFiles.dirs(File(AppData.root(context), appId), appId).forEach { AndroidTarFs.deleteTree(it) }
                    AppData.settingsFile(context, appId).delete()
                    AppData.scrollFile(context, appId).delete()
                }
                // Nothing left of it: its folder goes too, with an Alpine program's link store.
                File(AppData.root(context), appId).let { if (AppFiles.onlyLinkStoreLeft(it)) AndroidTarFs.deleteTree(it) }
            } catch (e: IOException) {
                DebugLog.w { "Could not delete $appId's files: $e" }
            } finally {
                if (appId in SavedSizes.appIds(context)) SavedSizes.changed(context, appId) else SavedSizes.forget(context, appId)
            }
            measureFlatdroid()
        }
    }

    /** Deletes the private homes of apps that aren't installed; not while anything runs. */
    fun clearUnusedHomes() = whileAllIdle { context, appId -> AndroidTarFs.deleteTree(AppData.privateHome(context, appId)) }

    /** Deletes the app's private home; the next launch or import in Private Home mode makes a new one, with the standard folders. */
    fun resetPrivateHome(appId: String) = whileIdle(appId) {
        AndroidTarFs.deleteTree(AppData.privateHome(getApplication(), appId))
    }

    /** Deletes the app's settings and other files of its own ([AppFiles]). */
    fun resetAppFiles(appId: String) = whileIdle(appId) {
        AppFiles.dirs(File(AppData.root(getApplication()), appId), appId).forEach { AndroidTarFs.deleteTree(it) }
    }

    /** Runs [change] on the app's files unless it runs or a storage task uses them, then measures again. */
    private fun whileIdle(appId: String, change: () -> Unit) {
        if (SessionController.ui.value.state.appIdOrNull == appId || StorageTasks.busyWith(appId)) return
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            SavedSizes.forget(context, appId)
            try {
                change()
            } catch (e: IOException) {
                DebugLog.w { "Could not delete $appId's files: $e" }
            } finally {
                SavedSizes.changed(context, appId)
            }
            measureStorage(appId)
        }
    }

    /**
     * Runs [change] on each app that isn't installed but has files here (with [onlyUninstalled] off,
     * on every app with files), unless an app, a Flatpak task or a storage task runs, then measures again.
     */
    private fun whileAllIdle(onlyUninstalled: Boolean = true, change: (Application, String) -> Unit) {
        if (SessionController.isBusy || FlatpakTasks.ui.value.running != null || StorageTasks.busy) return
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            // One a reinstall took away counts as installed: it comes back to its files.
            val installed = installedIds() + returning(context)
            for (appId in if (onlyUninstalled) SavedSizes.appIds(context) - installed else SavedSizes.appIds(context)) {
                SavedSizes.forget(context, appId)
                try {
                    change(context, appId)
                    // Nothing left of it: its folder goes too, with the link store of an Alpine program that isn't installed.
                    val dir = File(AppData.root(context), appId)
                    if (appId !in installed && AppFiles.onlyLinkStoreLeft(dir)) AndroidTarFs.deleteTree(dir) else dir.delete()
                } catch (e: IOException) {
                    // What is left stays listed; the other apps are still cleared.
                    DebugLog.w { "Could not delete $appId's files: $e" }
                } finally {
                    // Measured again only if something is left (the other of its home and settings).
                    if (appId in SavedSizes.appIds(context)) SavedSizes.changed(context, appId) else SavedSizes.forget(context, appId)
                }
            }
            measureFlatdroid()
        }
    }

    /** Apps an unfinished reinstall uninstalled and is to install again; every app with files here while a task's marker is left. */
    private fun returning(context: Application): Set<String> =
        if (AppData.taskMarker(context).exists()) SavedSizes.appIds(context) else PendingReinstall.read(context).filter { it.isApp }.mapTo(HashSet()) { it.name }

    /**
     * The runtimes among [runtimes] that no installed app uses: not its runtime, and not an
     * extension mounted under it or under the app (the same rules a launch uses).
     */
    private fun unusedRuntimes(runtimes: Set<String>): Set<String> {
        val env = AlpineEnvironment.get(getApplication())
        return FlatpakInstallation(env.flatpakDir, env.arch).unusedRuntimes(runtimes)
    }

    /** Deletes every app's private home, installed or not; not while anything runs. */
    fun resetAllHomes() = whileAllIdle(onlyUninstalled = false) { context, appId -> AndroidTarFs.deleteTree(AppData.privateHome(context, appId)) }

    /** Deletes every app's settings and other files of its own ([AppFiles]), installed or not; not while anything runs. */
    fun resetAllAppData() = whileAllIdle(onlyUninstalled = false) { context, appId ->
        AppFiles.dirs(File(AppData.root(context), appId), appId).forEach { AndroidTarFs.deleteTree(it) }
    }

    /** Flatpaks and Alpine programs: an Alpine program's files are never "not installed". */
    private fun installedIds(): Set<String> = SavedSizes.installedIds(getApplication())
}

/** Flatdroid's storage, in bytes, by part. */
data class FlatdroidStorage(
    val runtimes: Long? = null,
    /** Installed apps' own files: Flatpaks' (with Electron swaps) and what Alpine programs' Uninstall frees. */
    val apps: Long? = null,
    /** Apps' settings and other files of their own, installed or not. */
    val appData: Long? = null,
    val privateHomes: Long? = null,
    val cache: Long? = null,
    /** Flatdroid's environment: Alpine, Flatpak's repository and Flatdroid's own files. */
    val other: Long? = null,
    /** Of [appData], what apps that aren't installed have. */
    val unusedAppData: Unused? = null,
    /** Of [privateHomes], what apps that aren't installed have. */
    val unusedHomes: Unused? = null,
    /** The hidden files apps share when they opt in (developer setting); counted in [total]. */
    val sharedDotfiles: Long? = null,
    /** Each app's sizes (installed or with files left), for the Storage lists. */
    val perApp: Map<String, SavedSizes.App> = emptyMap(),
    /** Each runtime's size by ID, and the ones no installed app needs; null until measured. */
    val runtimeSizes: Map<String, Long>? = null,
    val unusedRuntimes: Set<String> = emptySet(),
    /** Parts shown from an earlier measurement while they are measured again. A null size isn't known yet. */
    val stale: Set<Part> = emptySet(),
) {
    /** Which sizes are measured together: [APPS] is [apps], [appData], [privateHomes] and the unused ones; [SHARED] is [runtimes] and [other]. */
    enum class Part { APPS, SHARED, CACHE, SHARED_DOTFILES }

    /** Null until every part is known. */
    val total: Long? get() = listOf(runtimes, apps, appData, privateHomes, cache, other, sharedDotfiles)
        .takeIf { parts -> parts.all { it != null } }?.sumOf { it!! }

    /** The apps' part from each app's saved sizes; [installed] tells the unused ones. */
    fun withApps(apps: Map<String, SavedSizes.App>, installed: Set<String>): FlatdroidStorage {
        val unused = apps.filterKeys { it !in installed }.values
        return copy(
            perApp = apps,
            // An Alpine package with several programs counts once ([SavedSizes.App.flatpak]).
            apps = apps.entries.sumOf { (id, sizes) -> if (AlpineProgramIds.isId(id)) sizes.flatpak else sizes.app },
            appData = apps.values.sumOf { it.settings },
            privateHomes = apps.values.sumOf { it.privateHome },
            unusedAppData = Unused(unused.count { it.settings > 0 }, unused.sumOf { it.settings }),
            unusedHomes = Unused(unused.count { it.privateHome > 0 }, unused.sumOf { it.privateHome }),
        )
    }
}

/** Files of [apps] apps that aren't installed, [bytes] in all. */
data class Unused(val apps: Int, val bytes: Long)
