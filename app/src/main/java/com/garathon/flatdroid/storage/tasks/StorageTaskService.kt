package com.garathon.flatdroid.storage.tasks

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.garathon.flatdroid.MainActivity
import com.garathon.flatdroid.R
import com.garathon.flatdroid.storage.AppData
import com.garathon.flatdroid.flatpak.InstalledApps
import com.garathon.flatdroid.setup.rootfs.AndroidTarFs
import com.garathon.flatdroid.setup.rootfs.deleteTree
import com.garathon.flatdroid.setup.SetupController
import com.garathon.flatdroid.setup.rootfs.useOwnGroupTree
import com.garathon.flatdroid.storage.AppFiles
import com.garathon.flatdroid.storage.HomeFolders
import com.garathon.flatdroid.storage.Names
import com.garathon.flatdroid.storage.PickedFiles
import com.garathon.flatdroid.storage.SharedHome
import com.garathon.flatdroid.storage.TempHomePrompt
import com.garathon.flatdroid.storage.TempHomes
import com.garathon.flatdroid.storage.backup.HomeZip
import com.garathon.flatdroid.storage.backup.SettingsBackup
import com.garathon.flatdroid.storage.sizes.SavedSizes
import com.garathon.flatdroid.util.io.CountingInputStream
import com.garathon.flatdroid.util.startDataSyncForeground
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.util.io.copyWithProgress
import com.garathon.flatdroid.util.io.removeAtomicLeftovers
import com.garathon.flatdroid.util.io.replaceWith
import com.garathon.flatdroid.util.io.writeAtomically
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Copies files into and out of Flatdroid's storage in the foreground (dataSync), one task at a
 * time in the order asked, with the progress in a notification and the result in another. Every
 * task is recorded in [PendingTasks] until it ends, with how far it got, so one that stops
 * part-way (Flatdroid stopped or killed) can continue; access to the files the user picked is
 * kept only that long.
 */
class StorageTaskService : Service() {
    // Queueing and the worker's start and end run on the main thread, as onStartCommand does, so a
    // task can't arrive unseen while the worker finishes.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val tasks = Channel<PendingTasks.Record>(Channel.UNLIMITED)
    private val pending by lazy { pendingTasks(this) }
    private var worker: Job? = null
    private var lastPercent = -1
    private var lastUpdate = 0L
    /** The running task's title, made once when it starts: each progress update would read the app's metadata and desktop file again. */
    @Volatile private var title: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            return startCommand(intent)
        } finally {
            // Queued (or refused) by now: the picked files' access is the record's to keep.
            if (intent?.getBooleanExtra(EXTRA_SENT, false) == true) StorageTasks.received()
        }
    }

    private fun startCommand(intent: Intent?): Int {
        val record = intent?.let(::recordOf)
        if (!startInForeground(progressNotification(record?.task ?: StorageTasks.ui.value.running, null))) {
            // Android 15's daily limit for this kind of service is used up. The task stays recorded
            // ([PendingTasks]), so Flatdroid offers to continue it when it is opened.
            stopSelf()
            return START_NOT_STICKY
        }
        if (record == null) {
            if (StorageTasks.ui.value.running == null && StorageTasks.ui.value.queued.isEmpty()) stopSelf()
            return START_NOT_STICKY
        }
        StorageTasks.queue(record.task)
        tasks.trySend(record)
        if (worker == null) worker = scope.launch { work() }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        // Queued tasks die with the service; left in the state, their apps would never launch.
        StorageTasks.reset()
        super.onDestroy()
    }

    /** Android 15 limits dataSync services to 6 hours a day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    /** What the task's result opens when tapped ([perform] of one exported file sets it). */
    private var opens: Intent? = null

    private suspend fun work() {
        while (true) {
            val record = tasks.tryReceive().getOrNull() ?: break
            val task = record.task
            StorageTasks.start(task)
            lastPercent = -1
            lastUpdate = 0L
            title = describe(this, task)
            opens = null
            updateProgress(task, null)
            // Stopped (the time limit, the service's end), not failed or done: the staging and the record stay for Continue.
            var stopped = false
            val result = try {
                withContext(Dispatchers.IO) {
                    // An interrupt, so a stop by Android's time limit ends the copy instead of leaving it running unseen (verify: not run).
                    runInterruptible {
                        forgetSizes(task, done = false)
                        perform(record)
                    }
                }
            } catch (e: CancellationException) {
                stopped = true
                throw e
            } catch (e: Exception) {
                // An interrupted copy may surface as an I/O error instead of the cancellation (verify): that is a stop too.
                if (!currentCoroutineContext().isActive) {
                    stopped = true
                    throw CancellationException("Stopped during ${describe(this, task)}").apply { initCause(e) }
                }
                failed(task, e)
            } finally {
                // Whatever the end, what the task changed is measured again; the picked files are let go and the record
                // dropped only when it ended (done or failed), since nothing is left to continue. Not cancellable, or a stop would skip it.
                withContext(NonCancellable + Dispatchers.IO) {
                    forgetSizes(task, done = true)
                    if (!stopped) {
                        pending.remove(record.id)
                        releaseAccess(this@StorageTaskService, record.uris, pending.all())
                    }
                }
                StorageTasks.end()
            }
            notify(result.first, result.second, opens)
        }
        worker = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * The result's title and text. A task continued after a stop goes on from [PendingTasks.Record.done]
     * where it can (picked files, a zip into the shared home); exports and imports that replace
     * files start over, since they changed nothing before they stopped.
     */
    private fun perform(record: PendingTasks.Record): Pair<String, String> {
        val task = record.task
        val uris = record.uris.map(Uri::parse)
        return when (task) {
        is StorageTask.ImportFiles -> {
            val home = when (val target = task.target) {
                ImportTarget.Shared -> sharedHome()
                is ImportTarget.Private -> privateHome(target.appId)
            }
            val dir = HomeFolders.importDir(home, AndroidTarFs::isSymlink)
            val result = copyIn(record, uris, dir, home.takeIf { task.target == ImportTarget.Shared })
            getString(R.string.storage_imported_title) to listOfNotNull(
                result.copied.takeIf { it > 0 || result.adopted + result.present == 0 }
                    ?.let { resources.getQuantityString(R.plurals.storage_imported, it, it, where(task.target, dir, home)) + "." },
                result.adopted.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.storage_adopted, it, it) },
                result.present.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.storage_present, it, it) },
            ).joinToString(" ")
        }
        StorageTask.ExportFiles -> {
            val sources = uris.dropLast(1)
            val target = uris.lastOrNull()?.takeIf { sources.isNotEmpty() } ?: throw IOException(getString(R.string.storage_unwritable))
            // One file as it is, several in one zip, to the file picked in the save picker; written whole again after a stop.
            val saved = saveExport(queryName(target).orEmpty(), target) { out ->
                if (sources.size == 1) open(sources[0]).use { it.copyWithProgress(out) } else zipFiles(task, sources, out)
            }
            // The result's tap opens it.
            keepForOpening(this, target)
            opens = Intent(Intent.ACTION_VIEW).setDataAndType(target, contentResolver.getType(target) ?: contentResolver.getType(sources[0]))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            getString(R.string.storage_saved_one_title) to getString(R.string.storage_saved_open, saved)
        }
        is StorageTask.ExportTempHome -> {
            val home = TempHomes.home(this)
            // A link in the home's place is refused by zipOut, which also removes the file the user picked.
            if (TempHomes.owner(this) != task.appId || !(home.isDirectory || AndroidTarFs.isSymlink(home))) throw IOException(getString(R.string.storage_temp_home_gone))
            val saved = zipOut(task, uris, listOf(HomeZip.Part(home, exclude = HomeZip.SETTINGS_DIRS)), task.appId)
            TempHomes.delete(this)
            getString(R.string.storage_exported_title) to getString(R.string.storage_exported, saved)
        }
        is StorageTask.ExportHome -> {
            val home = AppData.privateHome(this, task.appId)
            if (!(home.isDirectory || AndroidTarFs.isSymlink(home))) throw IOException(getString(R.string.storage_no_private_home, label(task.appId)))
            val saved = zipOut(task, uris, listOf(HomeZip.Part(home, exclude = HomeZip.SETTINGS_DIRS)), task.appId)
            getString(R.string.storage_exported_title) to getString(R.string.storage_exported, saved)
        }
        is StorageTask.ExportAppFiles -> {
            val saved = zipOut(task, uris, AppFiles.parts(appData(task.appId), task.appId), task.appId)
            getString(R.string.storage_exported_title) to getString(R.string.storage_exported, saved)
        }
        StorageTask.ExportAllHomes -> {
            val parts = appsWithData().mapNotNull { appId ->
                AppData.privateHome(this, appId).takeIf { it.isDirectory }?.let { HomeZip.Part(it, "$appId/", HomeZip.SETTINGS_DIRS) }
            }
            if (parts.isEmpty()) throw IOException(getString(R.string.storage_no_private_homes))
            val saved = zipOut(task, uris, parts)
            getString(R.string.storage_exported_title) to getString(R.string.storage_exported, saved)
        }
        StorageTask.ExportAllAppFiles -> {
            val parts = appsWithData().flatMap { appId -> AppFiles.parts(appData(appId), appId).map { it.copy(prefix = "$appId/${it.prefix}") } }
            if (parts.none { it.dir.isDirectory }) throw IOException(getString(R.string.storage_no_app_settings))
            val saved = zipOut(task, uris, parts)
            getString(R.string.storage_exported_title) to getString(R.string.storage_exported, saved)
        }
        StorageTask.ImportAllHomes -> {
            val staging = staging(task)
            requireWhole(extractFrom(task, uris.single(), staging) { path -> appPath(path)?.let { (appId, rest) -> File(staging, "$appId/$rest") } })
            val apps = stagedApps(staging)
            // A zip of every app's data has the same app folders, with none of a home's files in them.
            if (apps.all { !holdsHome(File(staging, it)) }) throw IOException(getString(R.string.storage_zip_no_files))
            for (appId in apps) putInPlace(File(staging, appId), AppData.privateHome(this, appId).also { it.parentFile?.mkdirs() })
            AndroidTarFs.deleteTree(staging)
            getString(R.string.storage_imported_title) to resources.getQuantityString(R.plurals.storage_imported_all_homes, apps.size, apps.size)
        }
        StorageTask.ImportAllAppFiles -> {
            val staging = staging(task)
            requireWhole(extractFrom(task, uris.single(), staging) { path ->
                appPath(path)?.let { (appId, rest) -> if (rest.isEmpty()) File(staging, appId) else AppFiles.destination(File(staging, appId), appId, rest) }
            })
            val apps = stagedApps(staging)
            for (appId in apps) {
                val appData = appData(appId).apply { mkdirs() }
                // As for one app: only the directories the zip has.
                for ((dir, _) in AppFiles.layout(appId)) File(staging, "$appId/$dir").takeIf { it.isDirectory }?.let { putInPlace(it, File(appData, dir)) }
            }
            AndroidTarFs.deleteTree(staging)
            getString(R.string.storage_imported_title) to resources.getQuantityString(R.plurals.storage_imported_all_settings, apps.size, apps.size)
        }
        StorageTask.ExportSharedDotfiles -> {
            val dir = AppData.sharedDotfilesDir(this)
            if (dir.list().isNullOrEmpty()) throw IOException(getString(R.string.storage_no_shared_dotfiles))
            val saved = zipOut(task, uris, listOf(HomeZip.Part(dir)))
            getString(R.string.storage_exported_title) to getString(R.string.storage_exported, saved)
        }
        StorageTask.ImportSharedDotfiles -> {
            val staging = staging(task)
            requireWhole(extractFrom(task, uris.single(), staging) { File(staging, it) })
            if (staging.list().isNullOrEmpty()) throw IOException(getString(R.string.storage_zip_no_files))
            putInPlace(staging, AppData.sharedDotfilesDir(this))
            getString(R.string.storage_imported_title) to getString(R.string.storage_imported_shared_dotfiles)
        }
        StorageTask.ExportFlatdroidSettings -> {
            val saved = saveExport(exportName(this, task), uris.firstOrNull()) { out ->
                SettingsBackup.write(out, File(filesDir, SetupController.SETTINGS_FILE), AppData.settingsDir(this))
            }
            getString(R.string.storage_exported_title) to getString(R.string.storage_exported, saved)
        }
        is StorageTask.ImportHome -> {
            val staging = staging(task)
            requireWhole(extractFrom(task, uris.single(), staging) { File(staging, it) })
            if (!holdsHome(staging)) throw IOException(getString(R.string.storage_zip_no_files))
            putInPlace(staging, AppData.privateHome(this, task.appId))
            getString(R.string.storage_imported_title) to getString(R.string.storage_imported_home, label(task.appId))
        }
        is StorageTask.ImportAppFiles -> {
            val staging = staging(task)
            requireWhole(extractFrom(task, uris.single(), staging) { AppFiles.destination(staging, task.appId, it) })
            if (AppFiles.layout(task.appId).none { File(staging, it.first).isDirectory }) {
                throw IOException(getString(R.string.storage_no_settings_in_zip, task.appId))
            }
            val appData = appData(task.appId)
            // Each directory the zip has replaces the app's whole; one it doesn't have stays as it
            // is. Flatdroid's own exports have all of them; a desktop's (from ~/.var/app/<ID>) has
            // only .var, which then leaves the app's own .config, .local and .pki here alone.
            for ((dir, _) in AppFiles.layout(task.appId)) File(staging, dir).takeIf { it.isDirectory }?.let { putInPlace(it, File(appData, dir)) }
            AndroidTarFs.deleteTree(staging)
            getString(R.string.storage_imported_title) to getString(R.string.storage_imported_settings, label(task.appId))
        }
        is StorageTask.ImportSharedZip -> {
            val home = sharedHome()
            val result = extractFrom(
                task, uris.single(), home, task.clash, record.done,
                onEntry = { pending.progress(record, it) },
                onResume = { dest -> dest.parentFile?.let { removeAtomicLeftovers(it, record.created) } },
            ) { File(home, it) }
            if (!result.complete && result.files + result.kept + result.skipped == 0) throw IOException(getString(R.string.storage_zip_incomplete))
            getString(R.string.storage_imported_title) to
                resources.getQuantityString(R.plurals.storage_imported, result.files, result.files, SharedHome.display(home)) + "." +
                (if (result.kept > 0) " " + resources.getQuantityString(R.plurals.storage_kept, result.kept, result.kept) else "") +
                (if (result.skipped > 0) " " + resources.getQuantityString(R.plurals.storage_skipped, result.skipped, result.skipped) else "") +
                (if (!result.complete) " " + getString(R.string.storage_zip_cut_off) else "")
        }
        }
    }

    /** Saved sizes that [task] changes: forgotten before it, and once it is [done] measured again ([SavedSizes]). */
    private fun forgetSizes(task: StorageTask, done: Boolean) {
        when (task) {
            is StorageTask.ImportFiles, is StorageTask.ImportHome, is StorageTask.ImportAppFiles -> task.appId?.let {
                if (done) SavedSizes.changed(this, it) else SavedSizes.forget(this, it)
            }
            StorageTask.ImportAllHomes, StorageTask.ImportAllAppFiles -> if (done) SavedSizes.changedApps(this) else SavedSizes.forgetApps(this)
            else -> Unit
        }
    }

    /** Apps with files in `files/appdata/`, installed or not. */
    private fun appsWithData(): List<String> = AppData.root(this).list().orEmpty().filter(InstalledApps::isValidId).sorted()

    /** A zip of every app's files: an entry's app ID (its first folder) and its path under it. */
    private fun appPath(path: String): Pair<String, String>? {
        val appId = path.substringBefore('/')
        return if (InstalledApps.isValidId(appId)) appId to path.substringAfter('/', "") else null
    }

    /** The apps a zip of every app's files held, as extracted into [staging]; a zip without any isn't one. */
    private fun stagedApps(staging: File): List<String> =
        staging.list().orEmpty().filter { InstalledApps.isValidId(it) && File(staging, it).isDirectory }.sorted()
            .ifEmpty { throw IOException(getString(R.string.storage_no_apps_in_zip)) }

    /**
     * An import that replaces files needs the whole zip: a file that isn't one, or one that was cut
     * off, would replace them with nothing or with a part.
     */
    private fun requireWhole(result: HomeZip.Extracted) {
        if (!result.complete) throw IOException(getString(R.string.storage_zip_incomplete))
    }

    /** [dir], extracted, has something of a home's own: not nothing, nor only what an app's data or a settings export holds. */
    private fun holdsHome(dir: File): Boolean = dir.list().orEmpty().any {
        it !in HomeZip.SETTINGS_DIRS && it != SettingsBackup.SETTINGS && "$it/" != SettingsBackup.APP_SETTINGS
    }

    private fun failed(task: StorageTask, e: Exception): Pair<String, String> {
        // Asked again in Flatdroid instead of being deleted unseen.
        if (task is StorageTask.ExportTempHome) TempHomePrompt.askAgain(task.appId)
        stagingDir(task)?.let { AndroidTarFs.deleteTree(it) }
        return getString(R.string.storage_failed_title) to (e.message ?: e.toString())
    }

    /**
     * Puts an import staged in the work folder where [target] is (see replaceWith: the old one goes only
     * once the new one is in place), then gives it the app's own group, since files made in the
     * cache keep the cache's, which Android counts as cache wherever they are.
     */
    private fun putInPlace(staged: File, target: File) {
        target.replaceWith(staged, AndroidTarFs::deleteTree)
        AndroidTarFs.useOwnGroupTree(target)
    }

    private fun sharedHome(): File = SharedHome.ensure(this)
        ?: throw IOException(getString(R.string.storage_shared_home_missing, SharedHome.display(SharedHome.dir(this))))

    /** The app's home, made when it has none. A link where the home should be (an app can leave one) is removed, as the launcher does: files must not land where it leads. */
    private fun privateHome(appId: String): File = AppData.privateHome(this, appId).also {
        if (AndroidTarFs.isSymlink(it)) AndroidTarFs.deleteTree(it)
        HomeFolders.create(it)
    }

    /** An export of a folder that is a link now would be empty ([HomeZip] leaves it out, whatever it leads to). */
    private fun refuseLinks(appId: String, vararg dirs: File) {
        if (dirs.any { AndroidTarFs.isSymlink(it) }) throw IOException(getString(R.string.storage_folder_is_link, label(appId)))
    }

    private fun appData(appId: String) = File(AppData.root(this), appId)

    /** Where an import that replaces files lands first, in the work folder ([AppData.workDir]); null for other tasks. */
    private fun stagingDir(task: StorageTask): File? = when (task) {
        is StorageTask.ImportHome -> "${task.appId}-home"
        is StorageTask.ImportAppFiles -> "${task.appId}-settings"
        StorageTask.ImportAllHomes -> "all-homes"
        StorageTask.ImportAllAppFiles -> "all-settings"
        StorageTask.ImportSharedDotfiles -> "shared-dotfiles"
        else -> null
    }?.let { File(AppData.workDir(this), "import/$it") }

    /** [task]'s staging folder, new and empty. */
    private fun staging(task: StorageTask): File = stagingDir(task)!!.also { AndroidTarFs.deleteTree(it); it.mkdirs() }

    private fun open(uri: Uri): InputStream = contentResolver.openInputStream(uri) ?: throw IOException(getString(R.string.storage_unreadable))

    /** [sources] in one zip, each by its name (a taken one numbered), at its top. */
    private fun zipFiles(task: StorageTask, sources: List<Uri>, out: OutputStream) {
        val taken = HashSet<String>()
        java.util.zip.ZipOutputStream(out).use { zip ->
            for ((i, uri) in sources.withIndex()) {
                val entry = Names.unique(Names.safe(queryName(uri), getString(R.string.storage_imported_file_name, i + 1)), taken::contains)
                taken += entry
                zip.putNextEntry(java.util.zip.ZipEntry(entry))
                open(uri).use { it.copyTo(zip) }
                zip.closeEntry()
                updateProgress(task, (i + 1).toFloat() / sources.size)
            }
        }
    }

    /**
     * [parts] zipped, to the file the user chose in the "save as" picker ([uris]).
     * With [ofApp] (one app's export), a part that is a link is refused: it would be left out and
     * the zip would be empty. Inside the write, so the picked file goes with the failure.
     */
    private fun zipOut(task: StorageTask, uris: List<Uri>, parts: List<HomeZip.Part>, ofApp: String? = null): String =
        saveExport(exportName(this, task), uris.firstOrNull()) { out ->
            if (ofApp != null) refuseLinks(ofApp, *parts.map { it.dir }.toTypedArray())
            HomeZip.write(parts, out, AndroidTarFs::isSymlink) { done, total -> updateProgress(task, if (total > 0) done.toFloat() / total else null) }
        }

    /**
     * Writes an export to [target], a file the user chose in Android's "save as" picker or made in
     * the folder they chose. Returns its name, as the user knows it. A failed write leaves no file.
     */
    private fun saveExport(name: String, target: Uri?, write: (OutputStream) -> Unit): String {
        if (target == null) throw IOException(getString(R.string.storage_unwritable))
        try {
            (contentResolver.openOutputStream(target, "wt") ?: throw IOException(getString(R.string.storage_unwritable))).use(write)
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(contentResolver, target) }
            throw e
        }
        return queryName(target) ?: name
    }

    private fun extractFrom(
        task: StorageTask,
        uri: Uri,
        base: File,
        clash: HomeZip.Clash = HomeZip.Clash.REPLACE,
        skipEntries: Int = 0,
        onEntry: (Int) -> Unit = {},
        onResume: (File) -> Unit = {},
        destination: (String) -> File?,
    ): HomeZip.Extracted {
        val size = querySize(uri)
        // Progress by the zip's bytes read, since its uncompressed size isn't known in advance.
        val counting = CountingInputStream(open(uri)) { read -> updateProgress(task, if (size != null && size > 0) read.toFloat() / size else null) }
        return counting.use { HomeZip.extract(it, base, destination, clash, skipEntries = skipEntries, onEntry = onEntry, onResume = onResume) }
    }

    /** What [copyIn] did: files copied in, files already in the shared home made Flatdroid's in place, files it could already see. */
    private class Copied(val copied: Int, val adopted: Int, val present: Int)

    /**
     * Copies the picked files into [dir], from [PendingTasks.Record.done] on. With [sharedHome], a
     * picked file that is already in it isn't copied: one Flatdroid can see is left as it is, and
     * one it can't (another app put it there) is adopted ([adopt]).
     */
    private fun copyIn(record: PendingTasks.Record, uris: List<Uri>, dir: File, sharedHome: File?): Copied {
        val task = record.task
        val sizes = uris.map { uri -> querySize(uri) }
        val total = sizes.takeIf { list -> list.all { it != null } }?.sumOf { it!! }
        var done = sizes.take(record.done).sumOf { it ?: 0L }
        var copied = 0
        var adopted = 0
        var present = 0
        if (record.done > 0) {
            // Where the file the stop cut off was being written: the import folder, or beside the file being adopted.
            removeAtomicLeftovers(dir, record.created)
            uris.getOrNull(record.done)?.let { PickedFiles.pathOf(this, it) }?.let { path ->
                path.parentFile?.let { removeAtomicLeftovers(it, record.created) }
                // Stopped between deleting the original and naming the copy: the copy is the file.
                if (!path.exists()) adoptedCopy(path).takeIf { it.isFile }?.renameTo(path)
            }
        }
        for (i in record.done until uris.size) {
            val uri = uris[i]
            val before = done
            val onCopied = { bytes: Long ->
                done = before + bytes
                updateProgress(task, if (total != null && total > 0) done.toFloat() / total else (i.toFloat() / uris.size))
            }
            val inPlace = sharedHome?.let { home -> PickedFiles.pathOf(this, uri)?.takeIf { PickedFiles.inside(it, home) } }
            when {
                inPlace != null && PickedFiles.visible(inPlace) -> present++
                inPlace != null -> if (adopt(uri, inPlace, onCopied)) adopted++ else copied++
                else -> {
                    val name = Names.safe(queryName(uri), getString(R.string.storage_imported_file_name, i + 1))
                    Names.unique(dir, name).writeAtomically(durable = false) { output -> open(uri).use { it.copyWithProgress(output, onCopied) } }
                    copied++
                }
            }
            pending.progress(record, i + 1)
        }
        return Copied(copied, adopted, present)
    }

    /**
     * A file in the shared home that Flatdroid can't see, since another app made it: copied beside
     * itself, which makes the copy Flatdroid's, and put in its place once the original is deleted
     * through the access the picker gave. Returns false when the original couldn't be deleted
     * (the provider or Android refused); the copy then stays beside it, numbered.
     */
    private fun adopt(uri: Uri, path: File, onCopied: (Long) -> Unit): Boolean {
        val dir = path.parentFile ?: throw IOException(path.path)
        val copy = File.createTempFile(".${path.name}.", ".part", dir)
        try {
            open(uri).use { input ->
                copy.outputStream().use { out ->
                    input.copyWithProgress(out, onCopied)
                    out.fd.sync()
                }
            }
        } catch (e: Exception) {
            copy.delete()
            throw e
        }
        // A name of its own before the original goes: a temporary one would be deleted as a leftover on Continue.
        val kept = adoptedCopy(path)
        if (!copy.renameTo(kept)) {
            copy.delete()
            throw IOException("Could not name the copy of ${path.name}")
        }
        val deleted = runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }.getOrDefault(false)
        if (deleted && kept.renameTo(path)) return true
        // A hidden file can still hold a name, so each free-looking name is tried in turn.
        val base = path.nameWithoutExtension.ifEmpty { path.name }
        val ext = if (base == path.name) "" else ".${path.extension}"
        for (n in 1..MAX_COPIES) {
            val candidate = File(dir, "$base ($n)$ext")
            if (!candidate.exists() && kept.renameTo(candidate)) return false
        }
        throw IOException("No free name for ${path.name}")
    }

    /** Where [adopt]'s finished copy of [path] waits while the original is deleted. */
    private fun adoptedCopy(path: File) = File(path.parentFile, ".${path.name}.adopted")

    private fun queryName(uri: Uri): String? = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst() && !it.isNull(0)) it.getString(0) else null
    }

    private fun querySize(uri: Uri): Long? = contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
    }

    private fun where(target: ImportTarget, dir: File, home: File): String {
        val inside = dir.path.removePrefix(home.path).trimStart('/')
        val base = when (target) {
            ImportTarget.Shared -> SharedHome.display(home)
            is ImportTarget.Private -> getString(R.string.storage_private_home_of, label(target.appId))
        }
        return if (inside.isEmpty()) base else "$base/$inside"
    }

    private fun label(appId: String) = InstalledApps(applicationContext).name(appId) ?: appId

    private fun updateProgress(task: StorageTask, fraction: Float?) {
        val percent = fraction?.let { (it.coerceIn(0f, 1f) * 100).toInt() } ?: -1
        // Android drops a package's notifications, the result's too, once it posts too many too fast.
        val now = SystemClock.elapsedRealtime()
        if (percent == lastPercent || now - lastUpdate < PROGRESS_INTERVAL_MS) return
        lastPercent = percent
        lastUpdate = now
        getSystemService(NotificationManager::class.java).notify(PROGRESS_ID, progressNotification(task, fraction, title))
    }

    private fun startInForeground(notification: Notification): Boolean = startDataSyncForeground(PROGRESS_ID, notification)

    private fun progressNotification(task: StorageTask?, fraction: Float?, known: String? = null): Notification {
        createChannel(this)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val title = known ?: task?.let { describe(this, it) } ?: getString(R.string.storage_working)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, ((fraction ?: 0f) * 100).toInt(), fraction == null)
            .build()
    }

    /** The result; tapped, it starts [open] (an exported file, in the app Android picks for it). */
    private fun notify(title: String, text: String, open: Intent? = null) {
        createChannel(this)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .apply { open?.let { setContentIntent(PendingIntent.getActivity(this@StorageTaskService, RESULT_ID, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)) } }
            .build()
        getSystemService(NotificationManager::class.java).notify(RESULT_ID, notification)
    }

    companion object {
        internal const val CHANNEL_ID = "storage"
        private const val PROGRESS_ID = 30
        private const val RESULT_ID = 31
        private const val EXTRA_PREFIX = "task."
        private const val EXTRA_RESUMABLE = "resumable"
        private const val EXTRA_RECORD = "record"
        /** Sent by [start], counted in [StorageTasks.anyArriving] until queued. */
        private const val EXTRA_SENT = "sent"
        private const val MAX_COPIES = 9999
        private const val PROGRESS_INTERVAL_MS = 500L

        internal fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.storage_channel), NotificationManager.IMPORTANCE_LOW),
            )
        }

        /**
         * Runs [task]; [uris] are the files the user picked for it, readable through this
         * intent's grant and, when [resumable], through access Flatdroid took to keep until the
         * task ends ([releaseAccess]), so it can continue after a stop.
         */
        fun start(context: Context, task: StorageTask, uris: List<Uri> = emptyList(), resumable: Boolean = true) {
            val intent = Intent(context, StorageTaskService::class.java)
            for ((key, value) in StorageTaskCodec.encode(task)) intent.putExtra(EXTRA_PREFIX + key, value)
            intent.putExtra(EXTRA_RESUMABLE, resumable).putExtra(EXTRA_SENT, true)
            if (uris.isNotEmpty()) {
                val clip = ClipData.newRawUri(null, uris.first())
                for (uri in uris.drop(1)) clip.addItem(ClipData.Item(uri))
                intent.clipData = clip
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            StorageTasks.sent()
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: RuntimeException) {
                StorageTasks.received()
                throw e
            }
        }

        /** Continues an unfinished task ([PendingTasks]) from where it stopped. */
        fun resume(context: Context, record: PendingTasks.Record) {
            ContextCompat.startForegroundService(context, Intent(context, StorageTaskService::class.java).putExtra(EXTRA_RECORD, record.id))
        }

        fun pendingTasks(context: Context) = PendingTasks(File(context.filesDir, "storage-tasks"))

        /**
         * Gives back access Flatdroid kept to picked files: [uris], or with none, every one no
         * unfinished task in [unfinished] still needs.
         */
        fun releaseAccess(context: Context, uris: List<String>?, unfinished: List<PendingTasks.Record>) {
            val needed = unfinished.flatMap { it.uris }.toSet() + listOfNotNull(keptForOpening(context))
            var released = 0
            for (permission in context.contentResolver.persistedUriPermissions) {
                val uri = permission.uri.toString()
                if (uri in needed || (uris != null && uri !in uris)) continue
                val flags = (if (permission.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                    (if (permission.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                if (runCatching { context.contentResolver.releasePersistableUriPermission(permission.uri, flags) }.isSuccess) released++
            }
            if (released > 0) DebugLog.i { "released access to $released picked files; ${context.contentResolver.persistedUriPermissions.size} still kept" }
        }

        /** Where the last exported file's URI is kept ([keepForOpening]). */
        private fun openingFile(context: Context) = File(context.filesDir, "storage-tasks/opens")

        private fun keptForOpening(context: Context): String? = runCatching { openingFile(context).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

        /**
         * Keeps access to [uri], the last file exported alone, so its result still opens it after
         * Flatdroid restarts; the one kept before is let go.
         */
        fun keepForOpening(context: Context, uri: Uri) {
            val before = keptForOpening(context)
            runCatching { openingFile(context).apply { parentFile?.mkdirs() }.writeText(uri.toString()) }
            if (before != null && before != uri.toString()) {
                runCatching { context.contentResolver.releasePersistableUriPermission(before.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            }
        }

        /** The file name an export suggests; empty for other tasks. */
        fun exportName(context: Context, task: StorageTask): String {
            fun label(appId: String) = InstalledApps(context).name(appId) ?: appId
            val time = Names.timestamp()
            return when (task) {
                is StorageTask.ExportTempHome -> context.getString(R.string.storage_temp_home_zip, label(task.appId), time)
                is StorageTask.ExportHome -> context.getString(R.string.storage_home_zip, label(task.appId), time)
                is StorageTask.ExportAppFiles -> context.getString(R.string.storage_settings_zip, label(task.appId), time)
                StorageTask.ExportAllHomes -> context.getString(R.string.storage_all_homes_zip, time)
                StorageTask.ExportAllAppFiles -> context.getString(R.string.storage_all_settings_zip, time)
                StorageTask.ExportFlatdroidSettings -> context.getString(R.string.storage_flatdroid_settings_zip, time)
                StorageTask.ExportSharedDotfiles -> context.getString(R.string.storage_shared_dotfiles_zip, time)
                else -> ""
            }
        }

        /** What [task] does, as the user reads it. */
        fun describe(context: Context, task: StorageTask): String {
            fun label(appId: String) = InstalledApps(context).name(appId) ?: appId
            return when (task) {
                is StorageTask.ImportFiles -> when (val target = task.target) {
                    ImportTarget.Shared -> context.getString(R.string.storage_importing)
                    is ImportTarget.Private -> context.getString(R.string.storage_importing_into, context.getString(R.string.storage_private_home_of, label(target.appId)))
                }
                StorageTask.ExportFiles -> context.getString(R.string.storage_saving)
                is StorageTask.ExportTempHome -> context.getString(R.string.storage_exporting_temp_home, label(task.appId))
                is StorageTask.ExportHome -> context.getString(R.string.storage_exporting_home, label(task.appId))
                is StorageTask.ExportAppFiles -> context.getString(R.string.storage_exporting_settings, label(task.appId))
                is StorageTask.ImportHome -> context.getString(R.string.storage_importing_home, label(task.appId))
                is StorageTask.ImportAppFiles -> context.getString(R.string.storage_importing_settings, label(task.appId))
                is StorageTask.ImportSharedZip -> context.getString(R.string.storage_importing_shared_zip)
                StorageTask.ExportFlatdroidSettings -> context.getString(R.string.storage_exporting_flatdroid_settings)
                StorageTask.ExportAllHomes -> context.getString(R.string.storage_exporting_all_homes)
                StorageTask.ExportAllAppFiles -> context.getString(R.string.storage_exporting_all_settings)
                StorageTask.ImportAllHomes -> context.getString(R.string.storage_importing_all_homes)
                StorageTask.ImportAllAppFiles -> context.getString(R.string.storage_importing_all_settings)
                StorageTask.ExportSharedDotfiles -> context.getString(R.string.storage_exporting_shared_dotfiles)
                StorageTask.ImportSharedDotfiles -> context.getString(R.string.storage_importing_shared_dotfiles)
            }
        }
    }

    /** A new task from [intent] (recorded now), or the unfinished one it names. */
    private fun recordOf(intent: Intent): PendingTasks.Record? {
        intent.getStringExtra(EXTRA_RECORD)?.let { id -> return pending.get(id)?.takeIf { record -> StorageTasks.ui.value.queued.none { it == record.task } && StorageTasks.ui.value.running != record.task } }
        val values = intent.extras?.keySet().orEmpty().filter { it.startsWith(EXTRA_PREFIX) }
            .associate { it.removePrefix(EXTRA_PREFIX) to intent.getStringExtra(it).orEmpty() }
        val task = StorageTaskCodec.decode(values) ?: return null
        val uris = intent.clipData?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri?.toString() } }.orEmpty()
        return pending.add(task, uris, intent.getBooleanExtra(EXTRA_RESUMABLE, true))
    }
}
