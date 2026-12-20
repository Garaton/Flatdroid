package com.garathon.flatdroid.storage

import android.content.Context
import android.os.Process
import android.system.Os
import com.garathon.flatdroid.flatpak.integrity.FileIntegrityCheck
import com.garathon.flatdroid.flatpak.tasks.ExtraData
import com.garathon.flatdroid.flatpak.tasks.FlatpakTask
import com.garathon.flatdroid.launcher.LauncherFiles
import com.garathon.flatdroid.settings.AppDefaults
import com.garathon.flatdroid.settings.AppSettingsStore
import com.garathon.flatdroid.setup.SetupController
import com.garathon.flatdroid.setup.rootfs.AndroidTarFs
import java.io.File

/**
 * Where each Flatpak's private files live, in Flatdroid's private storage rather than the shared
 * home. Settings and data persist and are backed up (end-to-end encrypted only); caches go to the
 * cache directory, which Android may clear and never backs up.
 */
object AppData {
    /**
     * Settings and data: `files/appdata/<ID>/`, bound over the app's .config, .local, .pki and
     * .var/app/<ID> (whose config and data are also /var/config and /var/data), and its private
     * home (`home`, used in Private Home mode). Kept by a reset that keeps
     * Flatpaks, deleted by one that wipes everything.
     */
    fun root(context: Context): File = File(context.filesDir.canonicalFile, "appdata")

    /** The app's private home (Private Home mode), shown in the Files app (see HomesProvider). */
    fun privateHome(context: Context, appId: String): File = File(root(context), "$appId/home")

    /**
     * Hidden config and key files (.ssh, .gnupg, shell start-up, .gitconfig, …) shared by the apps
     * that opt in, in any home mode (the developer setting [AppSettings.shareHiddenFiles]). A
     * leading dot keeps it from colliding with an app ID directory.
     */
    fun sharedDotfilesDir(context: Context): File = File(root(context), ".shared-dotfiles")

    /**
     * Caches: `cache/appcache/<ID>/`, bound over the app's .cache, its XDG_CACHE_HOME
     * (.var/app/<ID>/cache) and /var/cache, with /var/tmp in it. In [runningCacheRoot] while the
     * app runs. Deleted by every reset.
     */
    fun cacheRoot(context: Context): File = File(context.cacheDir.canonicalFile, "appcache")

    /** The running app's cache (`work/appcache/<ID>/`, [RunningCache]): Android empties the cache when storage runs low, also while its files are in use. */
    fun runningCacheRoot(context: Context): File = File(workDir(context), "appcache")

    fun runningCache(context: Context) = RunningCache(cacheRoot(context), runningCacheRoot(context), AndroidTarFs)

    /** Files the launcher shares between all Flatpaks (see [LauncherFiles]). */
    fun launcherDir(context: Context): File = File(context.filesDir.canonicalFile, "launcher")

    fun launcherFiles(context: Context) = LauncherFiles(File(launcherDir(context), "etc"), Process.myUid(), Os.getgid())

    /**
     * Flatdroid's own per-app settings (`files/appsettings/<ID>.properties`). Not in [root]: the
     * app can write there, and these choose how it is launched.
     */
    fun settingsDir(context: Context): File = File(context.filesDir.canonicalFile, "appsettings")

    fun settingsFile(context: Context, appId: String): File = File(settingsDir(context), "$appId.properties")

    /**
     * The touch scroll speeds Flatdroid learnt for the app (`appsettings/<ID>.scroll`,
     * [com.garathon.flatdroid.viewer.input.ScrollFile]): beside its settings and gone with them,
     * but not in a settings zip, as they belong to this device's screen.
     */
    fun scrollFile(context: Context, appId: String): File = File(settingsDir(context), "$appId.scroll")

    /** The app's settings, with what those the user hasn't changed follow (the security level's defaults). */
    fun settings(context: Context, appId: String) = AppSettingsStore(
        settingsFile(context, appId),
        SetupController.settings(context).load()?.appDefaults ?: AppDefaults(),
    )

    /** Electron builds prepared for apps that ship another architecture's (`files/electron/<ID>`). */
    fun electronDir(context: Context): File = File(context.filesDir.canonicalFile, "electron")

    /**
     * Temporary files that a running session or storage task can't do without, or that hold the
     * user's files until they are answered for. Only those: Android empties the cache when storage
     * runs low, also while its files are in use, so whatever a run can start again after losing
     * stays in the cache. Each user deletes its own, and a start sets aside what isn't kept
     * across runs (`FlatdroidApplication`).
     */
    fun workDir(context: Context): File = File(context.noBackupFilesDir.canonicalFile, "work")

    /** Built for each launch and removed when the session ends: each app's root and private /tmp. */
    fun rootsDir(context: Context): File = File(workDir(context), "roots")
    fun appTmpDir(context: Context): File = File(workDir(context), "apptmp")

    /**
     * Present while an update, uninstall or repair runs; removed when it ends. Still there at the
     * next start, it means the process was killed in the middle (a force-stop), so the repository
     * is cleaned up before anything else (see FlatpakTask.Repair).
     */
    fun taskMarker(context: Context): File = File(context.filesDir.canonicalFile, "flatpak-task-running")

    /**
     * Written by a task that ends by recording file baselines (with the file check on) and removed
     * once it finished (or the user cancelled it): still there at start, the baselines are recorded then (FlatpakTask.BaselineAll).
     */
    fun baselineMarker(context: Context): File = File(context.filesDir.canonicalFile, "file-check-baselines-pending")

    /** The packages a file check's reinstall hasn't finished with ([com.garathon.flatdroid.flatpak.integrity.PendingReinstall]). */
    fun pendingReinstall(context: Context): File = File(context.filesDir.canonicalFile, "file-check-reinstall-pending")

    /** The running session's sockets, VNC password file and generated /etc files. */
    fun sessionDir(context: Context): File = File(workDir(context), "session")

    /** File-integrity baselines, one manifest per deployment commit (see FileIntegrityCheck). */
    fun integrityDir(context: Context): File = File(context.filesDir.canonicalFile, "integrity")

    /** The deployments whose extra-data script ran (see ExtraData). */
    fun extraDataState(context: Context): File = File(context.filesDir.canonicalFile, "extra-data-applied")
}
