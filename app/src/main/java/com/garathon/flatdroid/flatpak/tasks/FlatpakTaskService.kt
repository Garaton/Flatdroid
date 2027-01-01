package com.garathon.flatdroid.flatpak.tasks

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import android.system.Os
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.garathon.flatdroid.MainActivity
import com.garathon.flatdroid.R
import com.garathon.flatdroid.alpine.AlpineCommands
import com.garathon.flatdroid.alpine.AlpineEnvironment
import com.garathon.flatdroid.alpine.programs.AlpinePackages
import com.garathon.flatdroid.alpine.programs.AlpineProgramIds
import com.garathon.flatdroid.alpine.programs.AlpinePrograms
import com.garathon.flatdroid.alpine.dns.ResolvConfRefresher
import com.garathon.flatdroid.flatpak.FlatpakInstallation
import com.garathon.flatdroid.flatpak.FlatpakRef
import com.garathon.flatdroid.flatpak.InstalledApps
import com.garathon.flatdroid.flatpak.integrity.AndroidLinkFs
import com.garathon.flatdroid.flatpak.integrity.BrokenLinks
import com.garathon.flatdroid.flatpak.integrity.ChangedContent
import com.garathon.flatdroid.flatpak.integrity.FileIntegrity
import com.garathon.flatdroid.flatpak.integrity.FileIntegrityCheck
import com.garathon.flatdroid.flatpak.integrity.IntegrityGuard
import com.garathon.flatdroid.flatpak.integrity.PendingPackage
import com.garathon.flatdroid.flatpak.integrity.PendingReinstall
import com.garathon.flatdroid.setup.SetupController
import com.garathon.flatdroid.launcher.electron.ElectronSwap
import com.garathon.flatdroid.proot.processes.LeftoverProcesses
import com.garathon.flatdroid.proot.ProcessResult
import com.garathon.flatdroid.proot.ProotProcess
import com.garathon.flatdroid.proot.RunInterruptedException
import com.garathon.flatdroid.session.SessionController
import com.garathon.flatdroid.settings.MeteredWait
import com.garathon.flatdroid.setup.AlpineSetup
import com.garathon.flatdroid.setup.PackageGroup
import com.garathon.flatdroid.setup.rootfs.AndroidTarFs
import com.garathon.flatdroid.setup.rootfs.deleteTree
import com.garathon.flatdroid.flatpak.catalog.Catalog
import com.garathon.flatdroid.storage.AppData
import com.garathon.flatdroid.storage.sizes.SavedSizes
import com.garathon.flatdroid.storage.TempHomes
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.util.DoneNotice
import com.garathon.flatdroid.util.appScope
import com.garathon.flatdroid.util.io.httpDownload
import com.garathon.flatdroid.util.startDataSyncForeground
import com.garathon.flatdroid.util.io.writeTextAtomically
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/** A file check's reinstall left packages over; they are in [PendingReinstall]. */
private class ReinstallFailed(message: String) : IOException(message)

/**
 * Installs, updates and uninstalls Flatpaks in the foreground (dataSync), so downloads continue
 * while the user is in other apps.
 */
class FlatpakTaskService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    /** A command of the running task had to be killed rather than ending on SIGINT. */
    @Volatile private var killed = false
    /** A Flatpak command of the running task started ([run]): only then can the repository be left half-done. */
    @Volatile private var flatpakRan = false
    /** Android ended the task by its time limit ([onTimeout]); it says so, since a cancel is otherwise the user's own doing. */
    @Volatile private var timedOut = false
    /** The packages the running task's reinstall noted as unfinished ([PendingReinstall]). */
    @Volatile private var restoring = emptySet<String>()
    /** The running task's reinstall uninstalled packages to install them again ([ReinstallPasses]' second pass). */
    @Volatile private var uninstalledToReinstall = false
    /** The newest start this service was given (a task or a cancel): the service stops only by it. */
    @Volatile private var lastStartId = 0
    /** How the tasks ended since the queue last ran dry (task, error or null): told in one notification then. */
    private val results = mutableListOf<Pair<FlatpakTask, String?>>()
    /** The task whose job was launched last, until that job ends: a start for it again is a duplicate. */
    @Volatile private var launched: FlatpakTask? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CONTINUE_METERED) {
            continueOnMobileData()
            if (job?.isActive != true && FlatpakTasks.ui.value.running == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_CANCEL) {
            // flatpak gets time to stop by itself (see ProcessStopper), which can take a while.
            if (job?.isActive == true) FlatpakTasks.cancelling(getString(R.string.task_cancelling))
            job?.cancel()
            // After the cancel, so a task waiting to start a command doesn't start it: a paused command
            // goes on, and gets the stop it would ignore while stopped.
            gate?.close()
            // A cancel from an old notification, with nothing running: nothing keeps the service.
            if (job?.isActive != true && FlatpakTasks.ui.value.running == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        val task = intent?.let(::taskOf) ?: run { stopSelf(startId); return START_NOT_STICKY }
        // Android wants the notification for every foreground start, even one that isn't run.
        if (!startInForeground(notification(task))) {
            // Android 15's daily limit for this kind of service is used up: the task waits for Flatdroid to come to the front
            // ([startNext] on resume), as when Android refuses a start from the background. A repair, baselines or
            // an unfinished reinstall are asked again by themselves.
            FlatpakTasks.abandon(task)
            if (task != FlatpakTask.Repair && task != FlatpakTask.BaselineAll && task != FlatpakTask.Restore(asked = false)) FlatpakTasks.putBack(task)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // start() claimed the task; anything else (a start for a task already launched) isn't run,
        // and the notification goes back to what runs.
        if (FlatpakTasks.ui.value.running != task || launched == task) {
            val running = FlatpakTasks.ui.value.running
            if (job?.isActive == true && running != null) startInForeground(notification(running)) else if (running == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        launched = task
        // The previous job may still be finishing (it started this one from the queue): the new one waits for it.
        val previous = job

        wakeLock?.takeIf { it.isHeld }?.release()
        // Held for the whole task, which is several commands, and let go in its job's end; the service's
        // end (Android's time limit, a stop) and the process's death drop it too. The timeout only
        // backs those up: it matches Android 15's dataSync limit.
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Flatdroid:flatpak")
            .apply { setReferenceCounted(false); acquire(WAKE_LOCK_TIMEOUT_MS) }
        wakeLock = lock
        // Installs are left out: an interrupted download is already safe (see cleanUpAfter); so is a
        // baseline, which changes no Flatpak files.
        val marker = AppData.taskMarker(applicationContext).takeIf {
            task !is FlatpakTask.Install && task != FlatpakTask.BaselineAll && task != FlatpakTask.RefreshCatalog && !task.alpineOnly
        }
        // A task that ends with baselines: if it doesn't finish (cancelled, failed, killed), they are
        // recorded at the next start instead. A Repair finishes them too, if they were pending.
        val baselineMarker = AppData.baselineMarker(applicationContext).takeIf {
            checkFilesOn(this) && task !is FlatpakTask.Uninstall && task !is FlatpakTask.RemoveRuntime && task != FlatpakTask.RefreshCatalog &&
                task !is FlatpakTask.AlpineInstall && task !is FlatpakTask.AlpineRemove &&
                (task != FlatpakTask.Repair || it.exists())
        }
        killed = false
        flatpakRan = false
        timedOut = false
        restoring = emptySet()
        uninstalledToReinstall = false
        job = scope.launch {
            var error: String? = null
            // False while the job waits for the previous one: a cancel then has nothing of its own to clean up.
            var began = false
            var following: Job? = null
            var dns: ResolvConfRefresher? = null
            try {
                previous?.join()
                // Once in this run, however it ends: a resume refused for lack of storage, say, would start again at once.
                if (task == FlatpakTask.Restore(asked = false)) PendingReinstall.resumed = true
                // Before it begins: nothing to clean up after a refusal.
                requireFreeSpace(task)
                began = true
                following = followInNotification(task)
                // Checked now too: a task that waited in the queue may start on mobile data.
                if (task.downloads) gate = MeteredGate(applicationContext) { wait, closed ->
                    FlatpakTasks.meteredWait(wait)
                    if (!closed) FlatpakTasks.log(getString(if (wait == null) R.string.task_log_metered_goes_on else R.string.task_log_metered_paused), status = false)
                    // No CPU is needed while paused; the network's next change wakes Flatdroid (verify).
                    if (wait != null) { if (lock.isHeld) lock.release() } else lock.acquire(WAKE_LOCK_TIMEOUT_MS)
                }.apply { open() }
                // A download can outlast a switch between networks: keep Alpine's resolv.conf current.
                dns = ResolvConfRefresher(applicationContext, listOf(AlpineEnvironment.get(applicationContext).resolvConfFile)).apply { start() }
                // Before the task's file checks; see LeftoverProcesses.killEscaped.
                endEscaped()
                marker?.writeTextAtomically(task.toString())
                baselineMarker?.writeTextAtomically(task.toString())
                // A catalog refresh changes only Flatpak's catalog: the apps' and runtimes' sizes stay.
                if (task != FlatpakTask.RefreshCatalog) {
                    SavedSizes.flatpakChangeBegan(applicationContext)
                    SavedSizes.forgetAll(applicationContext)
                }
                runInterruptible { performRelinking(task) }
                baselineMarker?.delete()
            } catch (e: CancellationException) {
                gate?.close()
                error = getString(if (timedOut) R.string.task_time_limit else R.string.task_cancelled)
                // The user's Cancel: the baselines this task didn't record aren't started again at its
                // end (each app's is recorded when it next starts). Android's time limit keeps them pending.
                if (began && !timedOut && baselineMarker?.delete() == true) FlatpakTasks.log(getString(R.string.task_log_baselines_at_launch))
                // The user's Cancel in a reinstall: what it left over is asked about, not taken up again.
                if (began && !timedOut) runCatching { askAboutUnfinished(task) }
                if (began) withContext(NonCancellable) { runInterruptible { cleanUpAfter(task) } }
            } catch (e: Exception) {
                // The clean-up's commands don't wait for the network.
                gate?.close()
                error = e.message ?: e.toString()
                // Stopped before any Flatpak command (an update's file check, say): no deployment
                // changed, so no baselines are owed. Nor after a reinstall that left packages over,
                // which recorded what it deployed. Recording them next would also hide this error.
                if (!flatpakRan || e is ReinstallFailed) baselineMarker?.delete()
                // However a reinstall Flatdroid took up by itself failed, it is asked about now.
                if (task == FlatpakTask.Restore(asked = false)) runCatching { askAboutUnfinished(task) }
                // As after a cancel: a Cancel pressed now must not cut the clean-up short (the marker goes either way).
                if (began) withContext(NonCancellable) { runInterruptible { cleanUpAfter(task) } }
            } finally {
                // Each step on its own: none of them may keep the task from ending (it would stay "running" until a restart).
                runCatching { gate?.close() }
                gate = null
                // Only for a task that began: otherwise they would touch the previous task's marker and processes.
                if (began) {
                    runCatching { dns?.stop() }
                    runCatching { endEscaped() }
                    runCatching { if (marker != null || uninstalledToReinstall) AppData.taskMarker(applicationContext).delete() }
                    runCatching { if (task != FlatpakTask.RefreshCatalog) SavedSizes.flatpakChangeEnded(applicationContext, finished = error == null) }
                    runCatching {
                        if (task == FlatpakTask.RefreshCatalog) SavedSizes.changedShared(applicationContext) else SavedSizes.changedAll(applicationContext)
                    }
                }
                runCatching { if (lock.isHeld) lock.release() }
                FlatpakTasks.log(error?.let { getString(R.string.task_log_failed, it) } ?: getString(R.string.task_log_done))
                // The rest in one non-cancellable block: a cancelled job coming back from the main thread would
                // get a CancellationException there (withContext resumes promptly cancelled) and never stop the
                // service, so its notification would stay.
                withContext(NonCancellable) {
                    // Not after the end: it would post this task's notification over the next one's.
                    following?.cancelAndJoin()
                    // Before the end: once nothing runs, a new start must not look like a duplicate of this one.
                    launched = null
                    // Before the next task starts.
                    if (error != null) FlatpakTasks.failed(task)
                    FlatpakTasks.end(task, error)
                    // An update that ended before its catalog step: a refresh that joined it runs on its own.
                    if (task == FlatpakTask.UpdateAll && FlatpakTasks.takeCatalogWithUpdate()) FlatpakTasks.enqueue(FlatpakTask.RefreshCatalog)
                    // What waited for this task starts now, unless Android's limit ended it (the next would be refused
                    // too): Flatdroid starts it when it comes to the front. On the main thread, where a launch is also
                    // checked against tasks, so both claims can't pass their checks at once. Without a claimed task, the
                    // service stops by the newest start it was given: a cancel's, say. A start Android
                    // hasn't delivered yet is newer still, so it isn't stopped under that one.
                    if (!timedOut) withContext(Dispatchers.Main) { startNext(applicationContext) }
                    // A cancel is the user's own doing: not told again.
                    synchronized(results) { if (error != getString(R.string.task_cancelled)) results += task to error }
                    if (FlatpakTasks.ui.value.running == null) {
                        tellFinished()
                        stopSelf(lastStartId)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    /**
     * Nothing is left to run: one notification for what ran (the task, or how many; with what
     * failed), when Flatdroid isn't in front ([DoneNotice]).
     */
    private fun tellFinished() {
        val ended = synchronized(results) { results.toList().also { results.clear() } }
        if (ended.isEmpty()) return
        val failed = ended.filter { it.second != null }
        val (title, text) = when {
            ended.size == 1 && failed.isEmpty() -> getString(R.string.task_done, describe(this, ended[0].first)) to null
            ended.size == 1 -> getString(R.string.task_failed_title, describe(this, ended[0].first)) to ended[0].second
            failed.isEmpty() -> resources.getQuantityString(R.plurals.tasks_done, ended.size, ended.size) to
                ended.joinToString("\n") { describe(this, it.first) }
            else -> resources.getQuantityString(R.plurals.tasks_done_failed, ended.size, ended.size, failed.size) to
                failed.joinToString("\n") { getString(R.string.task_failed_title, describe(this, it.first)) }
        }
        DoneNotice.post(applicationContext, DoneNotice.TASKS_ID, title, text, failed = failed.isNotEmpty())
    }

    /**
     * Refuses a task that downloads when storage is nearly full: Flatpak would fail part-way, and
     * Android empties apps' caches by then.
     */
    private fun requireFreeSpace(task: FlatpakTask) {
        val downloads = task is FlatpakTask.Install || task == FlatpakTask.UpdateAll || task is FlatpakTask.Reinstall || task == FlatpakTask.ReinstallAll ||
            task is FlatpakTask.Restore || task is FlatpakTask.AlpineInstall
        if (!downloads) return
        val free = StatFs(filesDir.path).availableBytes
        if (free < MIN_FREE_BYTES) throw IOException(getString(R.string.task_low_storage, free shr 20, MIN_FREE_BYTES shr 20))
    }

    /** Android 15 limits dataSync services to 6 hours a day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut = true
        job?.cancel()
        gate?.close()
        stopSelf()
    }

    /**
     * Runs the extra-data scripts Flatpak's CLI left to Flatdroid ([ExtraData]) and records the
     * baselines of [appIds]' deployments ([baseline]). A script is the app's own code and reaches
     * every Flatpak's files through link2symlink's store, so with the file check on, nothing is
     * baselined after a script that the script could have changed: every deployment but the
     * scripts' own is recorded before they run, each script's own right after it ran, and once any
     * ran, everything [appIds] use must still match, unless [verify] is false (the caller checks
     * afterwards): what differs is reinstalled ([restore]), and said so. An app whose script failed
     * can't run, so the task fails; an extension's failure is only logged.
     */
    private fun applyExtraDataAndBaseline(env: AlpineEnvironment, appIds: List<String>, verify: Boolean = true) {
        val extraData = extraData(env)
        val pending = extraData.pending()
        baseline(env, appIds, skip = pending.map { it.name }.toSet())
        if (pending.isEmpty()) return
        FlatpakTasks.newCommand(getString(R.string.task_extra_data))
        val guard = IntegrityGuard(applicationContext).takeIf { checkFilesOn(this) }
        val results = extraData.applyAll(FlatpakTasks::output) {
            SavedSizes.forgetDeployment(applicationContext, it)
            guard?.recordAfterExtraData(it)
        }
        val failedApp = results.firstOrNull { it.isApp && it.exitCode != 0 }
        if (failedApp != null) {
            throw IOException(getString(R.string.task_extra_data_failed, packageOf(failedApp.deployment), failedApp.exitCode))
        }
        if (!verify) return
        val found = check(env, emptyList(), appIds)
        if (found.isEmpty()) return
        restore(env, found.map { it.ref }, found, appIds, R.string.task_extra_data_changed_files)
        FlatpakTasks.extraDataRestored(
            ExtraDataRestored(results.map { packageOf(it.deployment) }.distinct(), found.map { it.name }.distinct()),
        )
    }

    /** The ID of the package whose deployment (`<ID>/<arch>/<branch>/<commit>`) is [deployment]. */
    private fun packageOf(deployment: File): String = deployment.parentFile!!.parentFile!!.parentFile!!.name

    /**
     * Alpine's packages: upgraded, then setup's list and the groups added since ([PackageGroup])
     * installed when one of them is missing (setup gained a package since this Alpine was set up). Whether one is missing is asked while the
     * upgrade runs: `apk info` only reads the package database, which the upgrade replaces whole,
     * and an upgrade removes none of them. A failure is only logged: Flatpak's update doesn't
     * depend on it.
     */
    private fun updateAlpine(env: AlpineEnvironment) {
        val cache = env.apkCacheDir.apply { mkdirs() }
        val monospace = PackageGroup.ANDROID_MONOSPACE.isFile
        val packages = AlpineSetup.updateList(env.installer.rootfs, monospace)
        var allInstalled = false
        val check = thread(name = "apk-info") {
            allInstalled = runCatching { env.run(listOf("/sbin/apk", "info", "-e") + packages).exitCode == 0 }.getOrDefault(false)
        }
        try {
            for (args in listOf(listOf("upgrade")) + AlpineSetup.updateAdds(env.installer.rootfs, monospace)) {
                if (args.first() == "add") {
                    check.join()
                    if (allInstalled) return
                }
                val command = AlpineSetup.apkCommand(args)
                FlatpakTasks.newCommand(getString(R.string.task_updating_alpine))
                FlatpakTasks.log("$ ${command.joinToString(" ")}", status = false)
                val result = gated { pausedMillis, onStarted ->
                    env.run(
                        command, ALPINE_TIMEOUT_SECONDS, extraBinds = listOf(cache.path to AlpineSetup.APK_CACHE),
                        pausedMillis = pausedMillis, onStarted = onStarted, onLine = FlatpakTasks::output,
                    )
                }
                if (result.timedOut || result.exitCode != 0) {
                    FlatpakTasks.log(getString(R.string.task_alpine_failed, result.output.lineSequence().lastOrNull { it.isNotBlank() } ?: "exit ${result.exitCode}"))
                    return
                }
            }
        } finally {
            // Stopped with the task (an interrupt stops its proot); already over otherwise.
            check.interrupt()
            check.join()
            AndroidTarFs.deleteTree(cache)
        }
    }

    /** One apk command as fake root, its cache in Flatdroid's cache, paused on a metered network as any download; a failure fails the task. */
    private fun apk(env: AlpineEnvironment, args: List<String>) {
        val cache = env.apkCacheDir.apply { mkdirs() }
        try {
            val command = AlpineSetup.apkCommand(args)
            FlatpakTasks.newCommand(null)
            FlatpakTasks.log("$ ${command.joinToString(" ")}", status = false)
            val result = againOnNetworkChange {
                gated { pausedMillis, onStarted ->
                    env.run(
                        command, ALPINE_TIMEOUT_SECONDS, extraBinds = listOf(cache.path to AlpineSetup.APK_CACHE),
                        pausedMillis = pausedMillis, onStarted = onStarted, onLine = FlatpakTasks::output,
                    )
                }
            }
            if (result.timedOut) throw IOException(getString(R.string.task_timed_out))
            if (result.exitCode != 0) throw IOException(result.output.lineSequence().lastOrNull { it.isNotBlank() } ?: "exit ${result.exitCode}")
        } finally {
            AndroidTarFs.deleteTree(cache)
        }
    }

    private fun perform(task: FlatpakTask) {
        val env = AlpineEnvironment.get(applicationContext)
        // Deployments removed since (by the last task, or from the terminal) get their extra data
        // again if they come back.
        extraData(env).prune()
        removeUnfinishedDeploys(env)
        when (task) {
            is FlatpakTask.Install -> try {
                run(env, FlatpakCommands.install(task.appIds))
            } catch (e: IOException) {
                // Data an earlier interrupted removal left half-deleted makes the install fail
                // instead of downloading it again: remove it, then try once more.
                if (!MISSING_REPO_DATA.containsMatchIn(e.message ?: "")) throw e
                // Possibly left by a kill some time before, so the links are checked too.
                cleanRepository(env, checkLinks = true)
                run(env, FlatpakCommands.install(task.appIds))
            }.also {
                // Home sorts a new app first by this, a reinstalled one too.
                FlatpakInstallation(env.flatpakDir, env.arch).let { installation -> task.appIds.forEach(installation::markInstalled) }
                PendingReinstall.update(applicationContext) { record -> PendingReinstall.withoutApps(record, task.appIds) }
                applyExtraDataAndBaseline(env, task.appIds)
                catalogRefreshed(popular = false)
            }
            FlatpakTask.UpdateAll -> {
                // An update reuses every file it doesn't change, so a changed one would end up in the new
                // commit's baseline: check what is installed first.
                requireIntact(FlatpakInstallation(env.flatpakDir, env.arch).appIds(), R.string.task_update_files_changed, FlatpakTasks::changedBeforeUpdate)
                updateAlpine(env)
                // Unused runtimes first, so they aren't downloaded again only to be removed; skipped
                // (it starts Flatpak under proot for nothing) when every installed branch is in use.
                if (FlatpakInstallation(env.flatpakDir, env.arch).unusedRuntimeRefs().isNotEmpty()) {
                    run(env, FlatpakCommands.uninstallUnused, getString(R.string.task_removing_unused))
                }
                run(env, FlatpakCommands.update)
                applyExtraDataAndBaseline(env, FlatpakInstallation(env.flatpakDir, env.arch).appIds())
                // A refresh asked while this update ran or waited joined it (TaskQueue.joinsUpdate).
                if (FlatpakTasks.takeCatalogWithUpdate()) {
                    // The update is done: a failed refresh is only logged, as the catalog's reading is.
                    try {
                        run(env, FlatpakCommands.updateCatalog, getString(R.string.task_refreshing_catalog))
                    } catch (e: IOException) {
                        FlatpakTasks.log(getString(R.string.task_catalog_failed, e.message ?: e.toString()))
                    }
                    catalogRefreshed(popular = true)
                } else {
                    catalogRefreshed(popular = false)
                }
            }
            // After a force stop, which kills processes anywhere.
            FlatpakTask.Repair -> {
                cleanRepository(env, checkLinks = true)
                // Baselines a task before the kill didn't get to record.
                if (AppData.baselineMarker(applicationContext).exists()) baseline(env, FlatpakInstallation(env.flatpakDir, env.arch).appIds())
            }
            FlatpakTask.BaselineAll -> baseline(env, FlatpakInstallation(env.flatpakDir, env.arch).appIds())
            is FlatpakTask.Uninstall -> {
                // One transaction, so the repository is pruned once: the apps, their own extensions, and
                // the runtimes only the apps whose runtimes may go used (read before they go). An app
                // that keeps its runtimes keeps them for the others too; runtimes nothing used before
                // wait for the next update.
                val installation = FlatpakInstallation(env.flatpakDir, env.arch)
                val freeing = task.apps.filterNot { it.keepRuntimes }.map { it.appId }
                val refs = (task.appIds.flatMap(installation::ownExtensionRefs) + installation.freedRuntimeRefs(freeing)).distinct()
                // This architecture's deployment: an app not deployed for it is gone already.
                val apps = task.appIds.mapNotNull { installation.app(it)?.ref }
                if (apps.isNotEmpty() || refs.isNotEmpty()) run(env, FlatpakCommands.uninstall(apps, refs))
                PendingReinstall.update(applicationContext) { record -> PendingReinstall.withoutApps(record, task.appIds, refs.map { "runtime/$it" }) }
                for (app in task.apps) removeAppFiles(app.appId, app.deleteData)
                IntegrityGuard(applicationContext).cleanOrphans()
            }
            FlatpakTask.RefreshCatalog -> {
                run(env, FlatpakCommands.updateCatalog)
                catalogRefreshed(popular = true)
            }
            is FlatpakTask.RemoveRuntime -> {
                // Checked again here: an app installed since the list was shown may use it now.
                val installation = FlatpakInstallation(env.flatpakDir, env.arch)
                if (task.runtimeId !in installation.unusedRuntimes(setOf(task.runtimeId))) {
                    throw IOException(getString(R.string.task_runtime_in_use, task.runtimeId))
                }
                run(env, FlatpakCommands.uninstallRuntime(task.runtimeId))
                PendingReinstall.update(applicationContext) { record -> record.filterNot { !it.isApp && it.name == task.runtimeId } }
                IntegrityGuard(applicationContext).cleanOrphans()
            }
            is FlatpakTask.Reinstall -> {
                if (!checkFilesOn(this)) {
                    // Everything [appId] uses: nothing says what changed.
                    val refs = FlatpakInstallation(env.flatpakDir, env.arch).deploymentsFor(task.appId).map { it.installRef }.distinct()
                    if (refs.isEmpty()) FlatpakTasks.log(getString(R.string.task_log_nothing_changed))
                    else reinstallUnchecked(env, refs, listOf(task.appId))
                    return
                }
                // Only the deployments whose files changed (the app, its runtime or an extension), as
                // the check finds them now.
                val found = check(env, emptyList(), listOf(task.appId))
                if (found.isEmpty()) {
                    FlatpakTasks.log(getString(R.string.task_log_nothing_changed))
                    return
                }
                restore(env, found.map { it.ref }, found, listOf(task.appId), R.string.task_reinstall_not_restored)
            }
            is FlatpakTask.Restore -> {
                val refs = PendingReinstall.read(applicationContext).filter { task.asked || it.auto }.map { it.ref }
                val found = check(env, refs, emptyList())
                val differing = found.map { it.ref }
                // Whole again by now (installed by the user since, say).
                PendingReinstall.update(applicationContext) { PendingReinstall.without(it, refs - differing.toSet()) }
                if (found.isEmpty()) {
                    FlatpakTasks.log(getString(R.string.task_log_nothing_changed))
                    return
                }
                restore(env, differing, found, emptyList(), R.string.task_reinstall_not_restored)
            }
            is FlatpakTask.AlpineInstall -> {
                require(task.packages.isNotEmpty() && task.packages.all(AlpinePackages::isPackageName)) { "Not package names: ${task.packages}" }
                apk(env, listOf("add") + task.packages)
                // The first Alpine program brings the cursor theme programs draw their pointer from.
                if (!File(env.installer.rootfs, AlpineSetup.CURSORS_THEME_DIR).isDirectory) {
                    apk(env, listOf("add", "--virtual", AlpineSetup.CURSORS_VIRTUAL, AlpineSetup.CURSORS))
                }
            }
            is FlatpakTask.AlpineRemove -> {
                // Flatdroid's own aren't listed as programs; refused here too.
                task.packages.firstOrNull { !AlpinePackages.isPackageName(it) || it in AlpinePrograms.FLATDROID_PACKAGES }?.let {
                    throw IOException(getString(R.string.task_alpine_own_package, it))
                }
                apk(env, listOf("del") + task.packages)
                for (program in task.programs) removeAppFiles(program.appId, program.deleteData)
            }
            FlatpakTask.ReinstallAll -> {
                val installation = FlatpakInstallation(env.flatpakDir, env.arch)
                val appIds = installation.appIds()
                // Every deployment, each ref once, so a shared runtime or extension isn't re-downloaded per app.
                val refs = appIds.flatMap(installation::reinstallRefsFor).distinct()
                if (refs.isEmpty()) return
                if (!checkFilesOn(this)) reinstallUnchecked(env, refs, appIds)
                else restore(env, refs, check(env, emptyList(), appIds), appIds, R.string.task_reinstall_not_restored)
            }
        }
    }

    /** A reinstall of [refs] with the file check off: there is nothing to compare them with. */
    private fun reinstallUnchecked(env: AlpineEnvironment, refs: List<String>, appIds: List<String>) {
        val installation = FlatpakInstallation(env.flatpakDir, env.arch)
        for ((remote, group) in refs.groupBy { installation.origin(it) ?: FlatpakCommands.FLATHUB }) {
            run(env, FlatpakCommands.reinstall(remote, group))
        }
        // The same commit comes back at the same path, without what its extra-data script made.
        extraData(env).forget(refs)
        applyExtraDataAndBaseline(env, appIds, verify = false)
    }

    /**
     * A package a reinstall has to restore: [ref] as Flatpak installs it, with what differs; no
     * [problem]: nothing of it is deployed. [origin]: the remote it comes from.
     */
    private data class Differing(val ref: String, val problem: IntegrityGuard.Problem?, val origin: String) {
        val name: String get() = ref.split('/')[1]
        fun pending(auto: Boolean) = PendingPackage(
            ref, auto, missing = problem == null, changed = problem?.tampered.orEmpty(), removed = problem?.removed.orEmpty(), origin = origin,
        )
    }

    /**
     * The remote [ref] is reinstalled from: the one its deployment names, else (nothing of it
     * deployed) the one the unfinished reinstall's record kept, else Flathub.
     */
    private fun originOf(installation: FlatpakInstallation, ref: String): String =
        installation.origin(ref) ?: PendingReinstall.read(applicationContext).firstOrNull { it.ref == ref }?.origin ?: FlatpakCommands.FLATHUB

    /**
     * Those of [refs] that aren't deployed, and, with the file check on, those of their
     * deployments and of the ones [appIds] use that differ from their baselines, each listed in
     * the task's log.
     */
    private fun check(env: AlpineEnvironment, refs: Collection<String>, appIds: List<String>): List<Differing> {
        val installation = FlatpakInstallation(env.flatpakDir, env.arch)
        val missing = refs.filter { installation.byInstallRef(it) == null }.map { Differing(it, null, originOf(installation, it)) }
        if (!checkFilesOn(this) || refs.isEmpty() && appIds.isEmpty()) return missing
        FlatpakTasks.newCommand(getString(R.string.task_checking_files))
        val problems = IntegrityGuard(applicationContext).verifyAll(appIds, refs, ::logCheckProgress)
        logProblems(problems)
        return missing + problems.map { Differing(it.deployment.installRef, it, originOf(installation, it.deployment.installRef)) }
    }

    /**
     * Reinstalls [refs] in [ReinstallPasses], [found] being those that differ or are missing now;
     * the deployments [appIds] use are checked after each pass too. [PendingReinstall] holds what
     * is unfinished meanwhile. Fails with [message] (naming the packages) when some are left over:
     * for lack of a network they are taken up again by themselves, once, else the user is asked.
     */
    private fun restore(env: AlpineEnvironment, refs: List<String>, found: List<Differing>, appIds: List<String>, message: Int) {
        val result = ReinstallPasses(reinstallSteps(env, appIds)).run(refs, found)
        restoring = emptySet()
        if (result.succeeded) {
            PendingReinstall.update(applicationContext) { PendingReinstall.without(it, result.handled) }
            return
        }
        // A reinstall Flatdroid took up by itself that fails again is asked about.
        val auto = result.offline && launched != FlatpakTask.Restore(asked = false)
        PendingReinstall.update(applicationContext) { record ->
            PendingReinstall.with(PendingReinstall.without(record, result.handled), result.left.map { it.pending(auto) })
        }
        val names = result.left.map { it.name }.ifEmpty { result.handled.map { it.split('/')[1] } }.distinct().joinToString(", ")
        throw ReinstallFailed(
            when {
                result.offline -> getString(R.string.task_reinstall_offline, names)
                result.left.isEmpty() -> result.error?.message ?: getString(message, names)
                else -> getString(message, names)
            },
        )
    }

    private fun reinstallSteps(env: AlpineEnvironment, appIds: List<String>) = object : ReinstallPasses.Steps<Differing> {
        private val catalog by lazy { Catalog.indexIfBuilt(applicationContext) }
        private val notOffered = HashSet<String>()
        /** Each package's remote, kept from before an uninstall takes its deployment's record away. */
        private val origins = HashMap<String, String>()

        private fun origin(ref: String) = origins.getOrPut(ref) { originOf(FlatpakInstallation(env.flatpakDir, env.arch), ref) }

        /** Reinstalls [refs], each remote's from that remote. */
        private fun reinstallFromOrigins(refs: List<String>) {
            for ((remote, group) in refs.groupBy(::origin)) runRelinking(env, FlatpakCommands.reinstall(remote, group))
        }

        override fun online(): Boolean {
            val gate = gate ?: return true
            if (!gate.awaitNetwork(NETWORK_WAIT_MS)) return false
            gate.await()
            return true
        }

        /**
         * Flathub's catalog lists its desktop apps only: runtimes, extensions and packages from
         * other remotes pass, as everything does without an index.
         */
        override fun offered(ref: String): Boolean {
            val parts = ref.split('/')
            val offered = parts[0] != "app" || origin(ref) != FlatpakCommands.FLATHUB || catalog?.contains(parts[1]) != false
            if (!offered && notOffered.add(ref)) FlatpakTasks.log(getString(R.string.task_log_not_in_catalog, parts[1]))
            return offered
        }

        override fun check(refs: Collection<String>) = this@FlatpakTaskService.check(env, refs, appIds)

        override fun ref(item: Differing) = item.ref

        override fun begin(items: List<Differing>) {
            for (item in items) origins.putIfAbsent(item.ref, item.origin)
            restoring = restoring + items.map { it.ref }
            PendingReinstall.update(applicationContext) { PendingReinstall.with(it, items.map { item -> item.pending(auto = true) }) }
        }

        override fun reinstall(refs: List<String>, items: List<Differing>) {
            val problems = items.mapNotNull { it.problem }
            discardChanged(env, problems)
            reinstallFromOrigins(refs)
            redeployed(env, refs, appIds, problems)
        }

        override fun installAfresh(items: List<Differing>) {
            val refs = items.map { it.ref }.distinct()
            val problems = items.mapNotNull { it.problem }
            // Read now: the uninstall takes the deployments' records, which name them, away.
            refs.forEach(::origin)
            // What other deployments share stays in the repository: the changed files go here too.
            discardChanged(env, problems)
            val installation = FlatpakInstallation(env.flatpakDir, env.arch)
            val deployed = refs.filter { installation.byInstallRef(it) != null }
            // Home sorts apps by when they were installed, which this doesn't change.
            val installed = deployed.filter { it.startsWith("app/") }.map { it.split('/')[1] }.associateWith { installation.installed(it) }
            if (deployed.isNotEmpty()) {
                // As an uninstall's: a stop in the middle can leave the repository half-pruned, in an install's task too.
                uninstalledToReinstall = true
                AppData.taskMarker(applicationContext).writeTextAtomically(deployed.joinToString("\n"))
                run(env, FlatpakCommands.uninstallForReinstall(deployed), getString(R.string.task_reinstalling_afresh))
                // Whatever only these used leaves the repository, so all of it is downloaded again.
                cleanRepository(env, checkLinks = false)
            }
            reinstallFromOrigins(refs)
            installed.forEach { (id, time) -> time?.let { FlatpakInstallation(env.flatpakDir, env.arch).markInstalled(id, it) } }
            redeployed(env, refs, appIds, problems)
        }

        override fun connectionLost(e: IOException): Boolean {
            val message = e.message ?: return false
            return CONNECTION_ERROR.containsMatchIn(message) || message == getString(R.string.task_timed_out) ||
                getSystemService(ConnectivityManager::class.java)?.activeNetwork == null
        }
    }

    /** After [refs] were deployed again: their extra data, their baselines, and [problems]' downloaded files adopted. */
    private fun redeployed(env: AlpineEnvironment, refs: List<String>, appIds: List<String>, problems: List<IntegrityGuard.Problem>) {
        extraData(env).forget(refs)
        applyExtraDataAndBaseline(env, appIds, verify = false)
        if (!checkFilesOn(this)) return
        val guard = IntegrityGuard(applicationContext)
        // A newer commit of a package no app in [appIds] uses has no baseline yet.
        val installation = FlatpakInstallation(env.flatpakDir, env.arch)
        refs.mapNotNull(installation::byInstallRef).forEach { guard.recordDeployment(it.dir) }
        // The removed files came from Flathub again; everything else must still match its baseline.
        guard.adoptRedownloaded(problems)
    }

    /** [run], once more after a repair if it failed on a stranded link2symlink intermediate ([performRelinking]). */
    private fun runRelinking(env: AlpineEnvironment, command: List<String>) {
        try {
            run(env, command)
        } catch (e: IOException) {
            if (!BrokenLinks.mayBeStranded(e.message) || relinkStranded(env, e.message) == 0) throw e
            FlatpakTasks.log(getString(R.string.task_log_retrying))
            run(env, command)
        }
    }

    /** After a Cancel, or a failed resume: what [task]'s reinstall left over waits for the user's answer. */
    private fun askAboutUnfinished(task: FlatpakTask) {
        // A Restore is about its packages from the start, any other task about those it noted.
        val refs = if (task is FlatpakTask.Restore) PendingReinstall.read(applicationContext).filter { task.asked || it.auto }.mapTo(HashSet()) { it.ref }
            else restoring
        if (refs.isEmpty()) return
        val env = AlpineEnvironment.get(applicationContext)
        val installation = FlatpakInstallation(env.flatpakDir, env.arch)
        PendingReinstall.update(applicationContext) { record ->
            record.map { if (it.ref in refs) it.copy(auto = false, missing = installation.byInstallRef(it.ref) == null) else it }
        }
    }

    /**
     * Flatpak may have downloaded Flathub's catalog again (as an install or update does when it is
     * old): the browser's index is rebuilt if it changed, with Popular ([Catalog.refreshed]); with
     * [popular] (the user's own refresh), Popular is fetched in any case. A failure here is only
     * logged: the task itself did what it was for.
     */
    private fun catalogRefreshed(popular: Boolean) {
        if (!popular && !Catalog.changed(applicationContext)) return
        FlatpakTasks.newCommand(getString(R.string.task_reading_catalog))
        try {
            Catalog.refreshed(applicationContext, popular)
        } catch (e: InterruptedException) {
            throw e // a Cancel, not a failure of the catalog
        } catch (e: Exception) {
            FlatpakTasks.log(getString(R.string.task_catalog_failed, e.message ?: e.toString()))
        }
    }

    /**
     * Records the file-integrity baseline of the given apps (their deployments and runtimes), when
     * the file check is on, except for the commits in [skip]; and removes manifests for
     * deployments no longer present.
     */
    private fun baseline(env: AlpineEnvironment, appIds: List<String>, skip: Set<String> = emptySet()) {
        if (!checkFilesOn(this)) return
        val guard = IntegrityGuard(applicationContext)
        // Shared across apps so a runtime or extension several apps use is hashed once, not per app.
        val baselinedCommits = mutableSetOf<String>()
        // The bar never goes back: each deployment starts its files from 0, and a new command clears
        // the bar, so it keeps what was reached until this deployment gets past it. Deployments are
        // walked on several threads, so the comparison and the post to the bar go together.
        var reached = 0f
        val reachedLock = Any()
        fun reach(fraction: Float) = synchronized(reachedLock) {
            reached = maxOf(reached, fraction)
            FlatpakTasks.progress(reached)
        }
        for ((index, id) in appIds.withIndex()) {
            guard.recordBaseline(
                id,
                baselinedCommits = baselinedCommits,
                skip = skip,
                onStart = {
                    FlatpakTasks.newCommand(getString(R.string.task_recording_baseline))
                    reach(index.toFloat() / appIds.size)
                },
            ) { ref, done, total ->
                if (done == total || done % 1000 == 0) {
                    FlatpakTasks.log(getString(R.string.task_baseline_progress, ref.name, done, total))
                    // Across the apps: this one's files are a share of all of them.
                    if (total > 0) reach((index + done.toFloat() / total) / appIds.size)
                }
            }
        }
        guard.cleanOrphans()
    }

    /**
     * With the file check on, fails the task with [message] (naming the affected packages) unless
     * every deployment [appIds] use matches its baseline; the changed paths go to the task's log,
     * and to [onChanged] when the user is asked about them.
     */
    private fun requireIntact(appIds: List<String>, message: Int, onChanged: (List<IntegrityGuard.Problem>) -> Unit = {}) {
        if (!checkFilesOn(this) || appIds.isEmpty()) return
        FlatpakTasks.newCommand(getString(R.string.task_checking_files))
        val problems = IntegrityGuard(applicationContext).verifyAll(appIds, onProgress = ::logCheckProgress)
        if (problems.isEmpty()) return
        logProblems(problems)
        onChanged(problems)
        throw IOException(getString(message, problems.joinToString(", ") { it.ref.name }))
    }

    /** Each changed and removed path of [problems] in the task's log. */
    private fun logProblems(problems: List<IntegrityGuard.Problem>) {
        for (p in problems) {
            p.tampered.forEach { FlatpakTasks.log(getString(R.string.task_log_changed, p.ref.name, FileIntegrity.escape(it))) }
            p.removed.forEach { FlatpakTasks.log(getString(R.string.task_log_removed_file, p.ref.name, FileIntegrity.escape(it))) }
        }
    }

    /** Ends processes that left proot ([LeftoverProcesses.killEscaped]), saying so in the task's log. */
    private fun endEscaped() {
        val count = LeftoverProcesses.killEscaped()
        if (count > 0) FlatpakTasks.log(resources.getQuantityString(R.plurals.task_log_escaped, count, count))
    }

    /**
     * Before a reinstall: Flatpak reuses every object it already has, and a deployed file and its
     * repository object are one link2symlink file, so changed content would come back as it is.
     * Removes the changed files' links and their repository objects' ([ChangedContent]) and marks
     * their commits partial, so the pull fetches those objects again. Only these links are
     * touched: no scan of the installation and no prune.
     */
    private fun discardChanged(env: AlpineEnvironment, problems: List<IntegrityGuard.Problem>) {
        if (problems.isEmpty()) return
        val links = ChangedContent(File(env.paths().l2sDir), File(env.flatpakDir, "repo/objects"), AndroidLinkFs)
            .discard(problems.flatMap { it.changedFiles })
        FlatpakTasks.log(resources.getQuantityString(R.plurals.task_log_discarded, links, links))
        val state = File(env.flatpakDir, "repo/state").apply { mkdirs() }
        for (p in problems) {
            // A deployment's folder is its commit, sometimes with the subpaths it holds after a dash.
            val commit = p.deployment.dir.name.take(COMMIT_LENGTH).takeIf { it.length == COMMIT_LENGTH && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            commit?.let { File(state, "$it.commitpartial").createNewFile() }
        }
    }

    /** The check's progress in the task's log (its last line shows under the task), every so often. */
    private fun logCheckProgress(ref: FlatpakRef, done: Int, total: Int) {
        if (total > 0 && (done == total || done % 2000 == 0)) {
            FlatpakTasks.log(getString(R.string.task_check_progress, ref.name, done, total))
            FlatpakTasks.progress(done.toFloat() / total)
        }
    }

    private fun extraData(env: AlpineEnvironment) = ExtraData(env, AppData.extraDataState(applicationContext), env.extraDataDir)

    /**
     * After an update or uninstall that stopped part way. flatpak's own SIGINT handling exits in
     * the middle of removing unused repository objects (ostree's prune isn't atomic), which can
     * leave a commit whose files are partly gone, and a hard kill can leave files whose content is
     * gone (see BrokenLinks); a later install then fails rather than downloading them again. Not
     * after installs: an interrupted download is already safe, and cleaning would throw away
     * what it fetched, nor after a baseline, which changes no Flatpak files, nor when no Flatpak
     * command ran (an Alpine package task, an update stopped while Alpine's packages updated).
     * Links are checked only after a kill: a command that ended on SIGINT stopped between system
     * calls, which leaves them whole.
     */
    private fun cleanUpAfter(task: FlatpakTask) {
        // A baseline changes no Flatpak files, so there is nothing half-done to clean up after it either.
        if (task is FlatpakTask.Install && !uninstalledToReinstall || task == FlatpakTask.BaselineAll || !flatpakRan) return
        try {
            cleanRepository(AlpineEnvironment.get(applicationContext), checkLinks = killed)
        } catch (e: Exception) {
            FlatpakTasks.log(getString(R.string.task_log_cleanup_failed, e.message ?: e.toString()))
        }
    }

    /**
     * [perform], and once more if it failed on a stranded link2symlink intermediate
     * ([BrokenLinks.mayBeStranded]) and pointing such intermediates back at their content fixed any.
     * Nothing costly runs otherwise: the check reads `.l2s` only after that error.
     */
    private fun performRelinking(task: FlatpakTask) {
        try {
            perform(task)
        } catch (e: IOException) {
            // A reinstall that left packages over tried that itself ([runRelinking]).
            if (e is ReinstallFailed || !BrokenLinks.mayBeStranded(e.message) || relinkStranded(AlpineEnvironment.get(applicationContext), e.message) == 0) throw e
            FlatpakTasks.log(getString(R.string.task_log_retrying))
            perform(task)
        }
    }

    /**
     * Repairs stranded link2symlink intermediates ([BrokenLinks]): only those of the objects [error]
     * names when it names any and that finds one, else every one in the store. Baselines recorded
     * through them while they were broken are recorded again. Logged; how many were repaired.
     */
    private fun relinkStranded(env: AlpineEnvironment, error: String? = null): Int {
        val links = BrokenLinks(File(env.paths().l2sDir), AndroidLinkFs)
        val named = BrokenLinks.namedObjects(error)
        val relinked = named.takeIf { it.isNotEmpty() }?.let { links.relinkObjects(File(env.flatpakDir, "repo/objects"), it) }?.ifEmpty { null }
            ?: links.relinkStranded()
        if (relinked.isEmpty()) return 0
        FlatpakTasks.log(resources.getQuantityString(R.plurals.task_log_relinked, relinked.size, relinked.size))
        val reread = FileIntegrityCheck(AppData.integrityDir(applicationContext), File(env.paths().l2sDir)).rereadRepaired(relinked)
        if (reread > 0) DebugLog.i { "Baseline entries read again after the repair: $reread" }
        return relinked.size
    }

    /**
     * Removes broken files (from outside proot, which can't) when [checkLinks], after pointing
     * stranded intermediates back at their content (a kill can leave either), then unreferenced data.
     */
    private fun cleanRepository(env: AlpineEnvironment, checkLinks: Boolean) {
        FlatpakTasks.newCommand(getString(R.string.task_cleaning_up))
        if (checkLinks) {
            relinkStranded(env)
            val removed = BrokenLinks(File(env.paths().l2sDir), AndroidLinkFs).removeUnder(env.flatpakDir)
            if (removed > 0) FlatpakTasks.log(resources.getQuantityString(R.plurals.task_log_removed_broken, removed, removed))
        }
        run(env, FlatpakCommands.cleanRepository, getString(R.string.task_cleaning_up))
    }

    /**
     * Deploys an earlier task never finished ([FlatpakInstallation.unfinishedDeploys]): no Flatpak
     * runs now (one task at a time, none during a session). Not through [run]: it downloads
     * nothing, so it doesn't wait for Wi-Fi, and it changes no deployment. A failure is logged,
     * the task goes on.
     */
    private fun removeUnfinishedDeploys(env: AlpineEnvironment) {
        val installation = FlatpakInstallation(env.flatpakDir, env.arch)
        val left = installation.unfinishedDeploys().takeIf { it.isNotEmpty() } ?: return
        val command = FlatpakCommands.removeUnfinishedDeploys(left.map(installation::alpinePath))
        FlatpakTasks.newCommand(getString(R.string.task_cleaning_up))
        FlatpakTasks.log("$ ${command.joinToString(" ")}", status = false)
        val result = env.run(command, timeoutSeconds = TIMEOUT_SECONDS, onLine = FlatpakTasks::output)
        if (result.timedOut || result.exitCode != 0) {
            val error = if (result.timedOut) getString(R.string.task_timed_out) else result.output.lines().lastOrNull { it.isNotBlank() } ?: "exit ${result.exitCode}"
            FlatpakTasks.log(getString(R.string.task_log_cleanup_failed, error))
        }
    }

    private fun run(env: AlpineEnvironment, command: List<String>, phase: String? = null) {
        flatpakRan = true
        FlatpakTasks.newCommand(phase)
        FlatpakTasks.log("$ ${command.joinToString(" ")}", status = false)
        var attempt = command
        val result = try {
            againOnNetworkChange {
                gated { pausedMillis, onStarted ->
                    env.run(attempt, timeoutSeconds = TIMEOUT_SECONDS, pausedMillis = pausedMillis, onStarted = onStarted, onLine = FlatpakTasks::output)
                }.also { if (FlatpakCommands.lostBundle(it.output)) attempt = FlatpakCommands.withoutBundles(command) }
            }
        } catch (e: RunInterruptedException) {
            if (e.killed) killed = true
            throw e
        }
        if (result.killed) killed = true
        when {
            result.timedOut -> throw IOException(getString(R.string.task_timed_out))
            result.exitCode != 0 -> throw IOException(
                result.output.lines().lastOrNull { it.isNotBlank() } ?: "exit ${result.exitCode}"
            )
        }
    }

    /**
     * Runs a command of the task behind its [MeteredGate], when it has one: it starts once the task
     * may download, and is paused with the task.
     */
    private fun <T> gated(command: (pausedMillis: () -> Long, onStarted: (ProotProcess) -> Unit) -> T): T {
        val gate = gate ?: return command({ 0L }, {})
        gate.await()
        var started: ProotProcess? = null
        try {
            return command(gate::pausedMillis) { started = it; gate.started(it) }
        } finally {
            started?.let(gate::ended)
        }
    }

    /**
     * [attempt] (a command of a task that downloads), again when it failed as the network went:
     * Android's default network changed while it ran (Wi-Fi left for mobile data, say), or it failed
     * on the connection itself, the change being told just after. It runs again once there is a
     * network, behind the gate as before: on mobile data it asks or waits as the setting says. What
     * was downloaded stays in Flatpak's repository (apk's cache), so it goes on from there.
     * [NETWORK_TRIES] times in a row at most when nothing came, [DOWNLOAD_TRIES] when some did, with
     * longer pauses; tasks that don't download run once. The file the connection broke over is fetched
     * by itself first ([fetchAlone]).
     */
    private fun againOnNetworkChange(attempt: () -> ProcessResult): ProcessResult {
        var tries = 0
        var empty = 0
        val fetched = HashSet<RepoFile>()
        while (true) {
            val gate = gate
            val before = gate?.changes()
            val result = attempt()
            tries++
            empty = if ((FlatpakTasks.ui.value.step?.percent ?: 0) > 0) 0 else empty + 1
            if (gate == null || result.timedOut || result.exitCode == 0 || empty >= NETWORK_TRIES || tries >= DOWNLOAD_TRIES) return result
            if (gate.changes() == before) {
                if (!CONNECTION_ERROR.containsMatchIn(result.output)) return result
                Thread.sleep(NETWORK_SETTLE_MS * tries)
            }
            if (!gate.awaitNetwork(NETWORK_WAIT_MS)) return result
            // The new network's DNS reaches Alpine's resolv.conf from its own callback.
            Thread.sleep(NETWORK_SETTLE_MS)
            // Another whole file each time, so these tries come to an end by themselves.
            RepoFile.lost(result.output)?.let { if (it !in fetched && fetchAlone(it, gate)) { fetched += it; tries = 0 } }
            FlatpakTasks.log(getString(R.string.task_log_network_retry))
        }
    }

    /**
     * Fetches [file] into Flatpak's repository, going on where a broken connection stopped, for as
     * long as something comes; whether it is there now. What came stays for the task's next start.
     */
    private fun fetchAlone(file: RepoFile, gate: MeteredGate): Boolean {
        val env = AlpineEnvironment.get(applicationContext)
        val dir = File(env.cacheDir, RepoFile.CACHE_DIR)
        val packed = File(dir, file.checksum)
        val part = File(packed.path + ".part")
        dir.listFiles()?.forEach { if (it != part && it != packed) it.delete() }
        FlatpakTasks.log(getString(R.string.task_log_large_file), status = false)
        var stuck = 0
        while (!packed.isFile) {
            val had = part.length()
            try {
                gate.await()
                httpDownload(file.url, packed, RepoFile.MAX_BYTES) { done, total ->
                    gate.await()
                    FlatpakTasks.stepProgress(if (total > 0) done.toFloat() / total else 0f)
                }
            } catch (e: IOException) {
                DebugLog.i { "Large file: $e" }
                stuck = if (part.length() > had) 0 else stuck + 1
                if (stuck >= NETWORK_TRIES || !gate.awaitNetwork(NETWORK_WAIT_MS)) return false
                Thread.sleep(NETWORK_SETTLE_MS * (stuck + 1))
            }
        }
        return try {
            file.unpack(packed, File(env.flatpakDir, "repo")) { unpacked, mode -> Os.chmod(unpacked.path, mode) }
        } catch (e: IOException) {
            // Flatpak downloads it as before.
            DebugLog.i { "Large file: $e" }
            false
        } finally {
            packed.delete()
        }
    }

    /** What Flatdroid kept for the app: always its caches and Electron swap; its data on request. */
    private fun removeAppFiles(appId: String, deleteData: Boolean) {
        val ctx = applicationContext
        val remove = mutableListOf(
            File(AppData.cacheRoot(ctx), appId), File(AppData.rootsDir(ctx), appId), File(AppData.appTmpDir(ctx), appId),
            File(AppData.electronDir(ctx), appId), File(AlpineEnvironment.get(ctx).cacheDir, "${ElectronSwap.BUILD_DIR}/$appId"),
        )
        if (TempHomes.owner(ctx) == appId) TempHomes.delete(ctx)
        if (deleteData) {
            remove += File(AppData.root(ctx), appId)
            AppData.settings(ctx, appId).delete()
            AppData.scrollFile(ctx, appId).delete()
            SavedSizes.removed(ctx, appId)
        }
        remove.forEach { AndroidTarFs.deleteTree(it) }
    }

    private fun startInForeground(notification: Notification): Boolean = startDataSyncForeground(NOTIFICATION_ID, notification)

    /**
     * The task's notification: its name (or what it does now, [FlatpakTaskUi.phase]), the step or
     * status under it, and a progress bar that fills when the task can say how far it is (a
     * download's percent, baselines and checks), moving without an end otherwise. While
     * [cancelling], only what it does: nothing is left to press or to measure.
     */
    private fun notification(
        task: FlatpakTask, title: String? = null, detail: String? = null, fraction: Float? = null, wait: MeteredWait? = null, cancelling: Boolean = false,
    ): Notification {
        createChannel()
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, FlatpakTaskService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title ?: describe(this, task))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (cancelling) return builder.build()
        return builder
            .apply { if (!detail.isNullOrBlank()) setContentText(detail) }
            .setProgress(PROGRESS_MAX, fraction?.let { (it * PROGRESS_MAX).toInt() } ?: 0, fraction == null)
            .apply {
                if (wait == MeteredWait.ASK) {
                    val go = PendingIntent.getService(
                        this@FlatpakTaskService, 2, Intent(this@FlatpakTaskService, FlatpakTaskService::class.java).setAction(ACTION_CONTINUE_METERED),
                        PendingIntent.FLAG_IMMUTABLE,
                    )
                    addAction(0, getString(R.string.metered_continue), go)
                }
            }
            .addAction(0, getString(R.string.cancel), cancel)
            .build()
    }

    /**
     * Keeps [task]'s notification up with what the bottom bar shows, at most every
     * [NOTIFICATION_INTERVAL_MS] (Android drops updates that come faster). On the service's own
     * coroutines; cancelled when the task ends.
     */
    private fun followInNotification(task: FlatpakTask): Job = scope.launch {
        val manager = getSystemService(NotificationManager::class.java)
        FlatpakTasks.ui
            .filter { it.running == task }
            .map { ui ->
                Shown(ui.phase ?: describe(this@FlatpakTaskService, task), ui.detail(this@FlatpakTaskService), ui.fraction?.let { (it * 100).toInt() }, ui.meteredWait, ui.cancelling)
            }
            .distinctUntilChanged()
            .conflate()
            .collect { (title, detail, percent, wait, cancelling) ->
                manager.notify(NOTIFICATION_ID, notification(task, title, detail, percent?.let { it / 100f }, wait, cancelling))
                delay(NOTIFICATION_INTERVAL_MS)
            }
    }

    private data class Shown(val title: String, val detail: String?, val percent: Int?, val wait: MeteredWait?, val cancelling: Boolean)

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.task_channel), NotificationManager.IMPORTANCE_LOW),
        )
    }

    companion object {
        private const val CHANNEL_ID = "flatpak"
        private const val NOTIFICATION_ID = 20
        private const val PROGRESS_MAX = 1000
        private const val NOTIFICATION_INTERVAL_MS = 500L
        private const val WAKE_LOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L
        private const val ACTION_CANCEL = "com.garathon.flatdroid.action.CANCEL_TASK"
        private const val ACTION_CONTINUE_METERED = "com.garathon.flatdroid.action.CONTINUE_ON_MOBILE_DATA"

        /** The running task's, when it downloads. */
        @Volatile private var gate: MeteredGate? = null

        /** The user lets the paused task download on mobile data (its question, or the notification's button). */
        fun continueOnMobileData() {
            val now = gate ?: return
            appScope.launch(Dispatchers.Default) { now.allowMobileData() }
        }

        /** The paused download waits for Wi-Fi without asking again ([MeteredGate.waitForWifi]). */
        fun waitForWifi() {
            val now = gate ?: return
            appScope.launch(Dispatchers.Default) { now.waitForWifi() }
        }

        /** The mobile data setting, or the user's answer for this network, changed: a running download follows it now. */
        fun mobileDataChanged() {
            val now = gate ?: return
            appScope.launch(Dispatchers.Default) { now.recheck() }
        }
        private const val TIMEOUT_SECONDS = 2 * 60 * 60L
        /**
         * Least free storage for a task that downloads: Android's own low-storage mark on most
         * phones, where it starts emptying apps' caches. A task that needs more than this still
         * fails as Flatpak reports it ("Not enough disk space").
         */
        private const val MIN_FREE_BYTES = 500L shl 20
        /** An OSTree commit's checksum, in hex. */
        private const val COMMIT_LENGTH = 64
        private const val ALPINE_TIMEOUT_SECONDS = 60 * 60L
        /** How flatpak reports repository data that is referenced but missing. */
        /** A command that failed on the connection, as Flatpak (libostree, libcurl) reports it: `While fetching <URL>: [6] Could not resolve hostname`. */
        private val CONNECTION_ERROR = Regex("While fetching \\S+: \\[\\d+]")
        private const val NETWORK_TRIES = 3
        private const val DOWNLOAD_TRIES = 10
        /** For the next network's callbacks to come. */
        private const val NETWORK_SETTLE_MS = 2_000L
        private const val NETWORK_WAIT_MS = 60_000L
        private val MISSING_REPO_DATA = Regex("No such metadata object|While trying to checkout|Opening content object|Failed to read commit")

        private const val EXTRA_TASK = "task"
        private const val EXTRA_APP_ID = "appId"
        private const val EXTRA_APP_IDS = "appIds"
        private const val EXTRA_DELETE_DATA = "deleteData"
        private const val EXTRA_PACKAGE = "package"
        private const val EXTRA_KEEP_RUNTIMES = "keepRuntimes"
        private const val EXTRA_ASKED = "asked"

        /**
         * Starts [task]; false when it can't start now. One task at a time, and none while an app
         * runs: its commands would be visible to the app ([AlpineCommands]), and an update or
         * uninstall changes files the app may be using.
         */
        fun start(context: Context, task: FlatpakTask): Boolean {
            if (SessionController.isBusy) return false
            // Claimed here, before the service runs it: a second start meanwhile (a double tap, the
            // queue and a repair on return) sees it running and waits or is refused.
            if (!FlatpakTasks.begin(task)) return false
            val intent = Intent(context, FlatpakTaskService::class.java)
            when (task) {
                is FlatpakTask.Install -> intent.putExtra(EXTRA_TASK, "install").putExtra(EXTRA_APP_IDS, task.appIds.toTypedArray())
                FlatpakTask.UpdateAll -> intent.putExtra(EXTRA_TASK, "update")
                FlatpakTask.Repair -> intent.putExtra(EXTRA_TASK, "repair")
                FlatpakTask.BaselineAll -> intent.putExtra(EXTRA_TASK, "baselineAll")
                is FlatpakTask.Restore -> intent.putExtra(EXTRA_TASK, "restore").putExtra(EXTRA_ASKED, task.asked)
                is FlatpakTask.Uninstall -> intent.putExtra(EXTRA_TASK, "uninstall").putExtra(EXTRA_APP_IDS, task.appIds.toTypedArray())
                    .putExtra(EXTRA_DELETE_DATA, task.apps.map { it.deleteData }.toBooleanArray())
                    .putExtra(EXTRA_KEEP_RUNTIMES, task.apps.map { it.keepRuntimes }.toBooleanArray())
                is FlatpakTask.Reinstall -> intent.putExtra(EXTRA_TASK, "reinstall").putExtra(EXTRA_APP_ID, task.appId)
                FlatpakTask.RefreshCatalog -> intent.putExtra(EXTRA_TASK, "refreshCatalog")
                is FlatpakTask.RemoveRuntime -> intent.putExtra(EXTRA_TASK, "removeRuntime").putExtra(EXTRA_APP_ID, task.runtimeId)
                FlatpakTask.ReinstallAll -> intent.putExtra(EXTRA_TASK, "reinstallAll")
                is FlatpakTask.AlpineInstall -> intent.putExtra(EXTRA_TASK, "alpineInstall").putExtra(EXTRA_APP_IDS, task.packages.toTypedArray())
                is FlatpakTask.AlpineRemove -> intent.putExtra(EXTRA_TASK, "alpineRemove").putExtra(EXTRA_APP_IDS, task.appIds.toTypedArray())
                    .putExtra(EXTRA_PACKAGE, task.programs.map { it.packageName }.toTypedArray())
                    .putExtra(EXTRA_DELETE_DATA, task.programs.map { it.deleteData }.toBooleanArray())
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: IllegalStateException) {
                // Android 12 and later refuse it while Flatdroid is in the background (an app ended
                // there, and installs were waiting): they wait until Flatdroid is in front again.
                DebugLog.w { "Task not started from the background: $e" }
                FlatpakTasks.abandon(task)
                return false
            }
            return true
        }

        /**
         * Runs [task] now, or queues it behind the running task or app ([FlatpakTasks.enqueue]); true
         * when it started now. It goes through the queue in either case, so it never jumps ahead of
         * what already waits, or of a repair Flatdroid owes ([startNext]). [byUser]: the user started
         * it, so earlier failures count as seen ([Failures.userActed]).
         */
        fun run(context: Context, task: FlatpakTask, byUser: Boolean = true): Boolean {
            if (byUser) Failures.userActed(tasksLeft = FlatpakTasks.ui.value.let { it.running != null || it.queue.isNotEmpty() })
            FlatpakTasks.enqueue(task)
            startNext(context)
            return FlatpakTasks.ui.value.running == task
        }

        /**
         * Starts what comes next, when no task or app runs: first what Flatdroid owes the
         * installation ([repairNeeded], [restoreNeeded], then [baselinesNeeded]), then the first waiting task. Called
         * when a task or app ends, and when Flatdroid comes to the front (Android may have refused a
         * start while it was in the background); the queue lives as long as Flatdroid's process.
         */
        fun startNext(context: Context) {
            if (FlatpakTasks.ui.value.running != null || SessionController.isBusy) return
            if (repairNeeded(context)) { start(context, FlatpakTask.Repair); return }
            if (restoreNeeded(context)) { start(context, FlatpakTask.Restore(asked = false)); return }
            if (baselinesNeeded(context)) { start(context, FlatpakTask.BaselineAll); return }
            val next = FlatpakTasks.takeNext() ?: return
            if (!start(context, next)) FlatpakTasks.putBack(next)
        }

        /**
         * An update or uninstall that never ended (Flatdroid was killed in the middle) can leave the
         * repository half-pruned; its marker is still there, so it is cleaned up before anything else
         * uses the repository. Not while setup or a reset is unfinished.
         */
        private fun repairNeeded(context: Context): Boolean {
            val setup = SetupController.state.value
            return AppData.taskMarker(context).exists() && setup.isComplete && !setup.running
        }

        /**
         * A file check's reinstall that was stopped (Flatdroid killed, Android's time limit) or
         * lost the network goes on: once in each run of Flatdroid, when there is a network.
         */
        private fun restoreNeeded(context: Context): Boolean {
            val setup = SetupController.state.value
            if (PendingReinstall.resumed || !setup.isComplete || setup.running) return false
            if (PendingReinstall.read(context).none { it.auto }) return false
            return context.getSystemService(ConnectivityManager::class.java)?.activeNetwork != null
        }

        /**
         * File baselines a task didn't get to record (it failed, hit Android's time limit or Flatdroid
         * was killed; a Cancel drops them): recorded before the queue goes on, unless a Repair runs first (it records them
         * itself). With the file check off, the marker just goes.
         */
        private fun baselinesNeeded(context: Context): Boolean {
            val setup = SetupController.state.value
            val marker = AppData.baselineMarker(context)
            if (!marker.exists() || !setup.isComplete || setup.running) return false
            if (!checkFilesOn(context)) {
                marker.delete()
                return false
            }
            return true
        }

        private fun checkFilesOn(context: Context) = SetupController.settings(context).load()?.security?.checkFilesBeforeLaunch == true

        private fun taskOf(intent: Intent): FlatpakTask? {
            val appId = intent.getStringExtra(EXTRA_APP_ID)?.takeIf(InstalledApps::isFlatpakId)
            return when (intent.getStringExtra(EXTRA_TASK)) {
                "install" -> intent.getStringArrayExtra(EXTRA_APP_IDS)?.toList()
                    ?.takeIf { ids -> ids.isNotEmpty() && ids.all(InstalledApps::isFlatpakId) }?.let { FlatpakTask.Install(it) }
                "update" -> FlatpakTask.UpdateAll
                "repair" -> FlatpakTask.Repair
                "baselineAll" -> FlatpakTask.BaselineAll
                "restore" -> FlatpakTask.Restore(intent.getBooleanExtra(EXTRA_ASKED, false))
                "reinstall" -> appId?.let { FlatpakTask.Reinstall(it) }
                "refreshCatalog" -> FlatpakTask.RefreshCatalog
                "removeRuntime" -> appId?.let { FlatpakTask.RemoveRuntime(it) }
                "reinstallAll" -> FlatpakTask.ReinstallAll
                "uninstall" -> {
                    val ids = intent.getStringArrayExtra(EXTRA_APP_IDS)?.toList()?.takeIf { ids -> ids.isNotEmpty() && ids.all(InstalledApps::isFlatpakId) }
                    val deleteData = intent.getBooleanArrayExtra(EXTRA_DELETE_DATA)
                    val keepRuntimes = intent.getBooleanArrayExtra(EXTRA_KEEP_RUNTIMES)
                    if (ids == null || deleteData?.size != ids.size || keepRuntimes?.size != ids.size) null
                    else FlatpakTask.Uninstall(ids.indices.map { UninstallApp(ids[it], deleteData[it], keepRuntimes[it]) })
                }
                "alpineInstall" -> intent.getStringArrayExtra(EXTRA_APP_IDS)?.toList()
                    ?.takeIf { names -> names.isNotEmpty() && names.all(AlpinePackages::isPackageName) }?.let { FlatpakTask.AlpineInstall(it) }
                "alpineRemove" -> {
                    val ids = intent.getStringArrayExtra(EXTRA_APP_IDS)?.toList()?.takeIf { ids -> ids.isNotEmpty() && ids.all(AlpineProgramIds::isId) }
                    val names = intent.getStringArrayExtra(EXTRA_PACKAGE)?.takeIf { names -> names.all(AlpinePackages::isPackageName) }
                    val deleteData = intent.getBooleanArrayExtra(EXTRA_DELETE_DATA)
                    if (ids == null || names?.size != ids.size || deleteData?.size != ids.size) null
                    else FlatpakTask.AlpineRemove(ids.indices.map { AlpineRemoval(ids[it], names[it], deleteData[it]) })
                }
                else -> null
            }
        }

        fun cancel(context: Context) {
            if (FlatpakTasks.ui.value.running == null) return
            context.startService(Intent(context, FlatpakTaskService::class.java).setAction(ACTION_CANCEL))
        }

        fun describe(context: Context, task: FlatpakTask): String = when (task) {
            is FlatpakTask.Install -> context.getString(R.string.task_installing, task.appIds.joinToString(", "))
            FlatpakTask.UpdateAll -> context.getString(R.string.task_updating)
            FlatpakTask.Repair -> context.getString(R.string.task_repairing)
            FlatpakTask.BaselineAll -> context.getString(R.string.task_baselining_all)
            is FlatpakTask.Restore -> context.getString(R.string.task_restoring)
            is FlatpakTask.Uninstall -> context.getString(R.string.task_uninstalling, task.appIds.joinToString(", "))
            is FlatpakTask.Reinstall -> context.getString(R.string.task_reinstalling, task.appId)
            is FlatpakTask.RemoveRuntime -> context.getString(R.string.task_removing_runtime, task.runtimeId)
            FlatpakTask.RefreshCatalog -> context.getString(R.string.task_refreshing_catalog)
            FlatpakTask.ReinstallAll -> context.getString(R.string.task_reinstalling_all)
            is FlatpakTask.AlpineInstall -> context.getString(R.string.task_alpine_installing, task.packages.joinToString(", "))
            is FlatpakTask.AlpineRemove -> context.getString(R.string.task_alpine_removing, task.packages.joinToString(", "))
        }
    }
}
