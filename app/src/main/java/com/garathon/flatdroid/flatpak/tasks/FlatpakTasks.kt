package com.garathon.flatdroid.flatpak.tasks

import android.content.Context
import com.garathon.flatdroid.R
import com.garathon.flatdroid.flatpak.integrity.IntegrityGuard
import com.garathon.flatdroid.session.SessionController
import com.garathon.flatdroid.settings.MeteredWait
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.util.io.LineBuffer
import com.garathon.flatdroid.util.appScope
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

/** One Flatpak operation run in Alpine. */
sealed interface FlatpakTask {
    /** Installs [appIds] (one or more) from Flathub in one transaction, so shared runtimes download once. */
    data class Install(val appIds: List<String>) : FlatpakTask
    data object UpdateAll : FlatpakTask
    /** Uninstalls [apps], each with its own choices; the queue keeps every waiting uninstall in one. */
    data class Uninstall(val apps: List<UninstallApp>) : FlatpakTask {
        constructor(appId: String, deleteData: Boolean, keepRuntimes: Boolean = false) : this(listOf(UninstallApp(appId, deleteData, keepRuntimes)))

        val appIds: List<String> get() = apps.map { it.appId }
    }
    /** Uninstalls the runtime [runtimeId] (every branch of it), which no installed app uses. */
    data class RemoveRuntime(val runtimeId: String) : FlatpakTask
    /** Downloads Flathub's catalog again (`flatpak update --appstream`) for the browser, and Popular. */
    data object RefreshCatalog : FlatpakTask
    /** The repository clean-up on its own, after an update or uninstall Flatdroid didn't see end. */
    data object Repair : FlatpakTask
    /** Reinstalls [appId] and its runtime, to restore files the integrity check found changed. */
    data class Reinstall(val appId: String) : FlatpakTask
    /**
     * Reinstalls every installed app and its runtimes from Flathub, to record a baseline from
     * known-good files when the file check is turned on and no deployment has one yet.
     */
    data object ReinstallAll : FlatpakTask
    /** Records the file baseline of every installed app that has none yet (with the file check on). */
    data object BaselineAll : FlatpakTask
    /**
     * Finishes the reinstalls [com.garathon.flatdroid.flatpak.integrity.PendingReinstall] holds:
     * those waiting to go on by themselves, and with [asked] (the user's Reinstall) the others too.
     */
    data class Restore(val asked: Boolean) : FlatpakTask
    /** Adds Alpine's [packages] (`apk add`, one call); their desktop files then show as apps ([com.garathon.flatdroid.alpine.programs.AlpinePrograms]). The queue keeps every waiting add in one. */
    data class AlpineInstall(val packages: List<String>) : FlatpakTask
    /** Removes each program's Alpine package (`apk del`, one call) and the program's own files; its data too with [AlpineRemoval.deleteData]. The queue keeps every waiting removal in one. */
    data class AlpineRemove(val programs: List<AlpineRemoval>) : FlatpakTask {
        constructor(appId: String, packageName: String, deleteData: Boolean) : this(listOf(AlpineRemoval(appId, packageName, deleteData)))
        val appIds: List<String> get() = programs.map { it.appId }
        val packages: List<String> get() = programs.map { it.packageName }.distinct()
    }

    /** Changes only Alpine's packages: Flatpak's repository is never touched, so nothing of it needs repairing after. */
    val alpineOnly: Boolean get() = this is AlpineInstall || this is AlpineRemove

    /** Installs new apps or packages (Flatpak's or Alpine's), which [TaskQueue] keeps last. */
    val installs: Boolean get() = this is Install || this is AlpineInstall

    /** Downloads (from Flathub, or Alpine's packages), so the mobile data setting holds while it runs ([MeteredGate]). */
    val downloads: Boolean get() = this is Install || this == UpdateAll || this is Reinstall || this == ReinstallAll || this is Restore ||
        this == RefreshCatalog || this is AlpineInstall
}

data class FlatpakTaskUi(
    val running: FlatpakTask? = null,
    /** The operation in progress (which runtime or app, its percent), when flatpak reports one. */
    val step: FlatpakProgress.Step? = null,
    /** Flatpak finished its steps and is cleaning up ([FlatpakProgress.finishing]). */
    val finishing: Boolean = false,
    /** The last status line: Flatdroid's own, or a command's that [FlatpakProgress.isStatus] lets through. */
    val status: String? = null,
    /** How far the running task is when it isn't a Flatpak operation with a percent (recording or checking file baselines); null when it can't say. */
    val progress: Float? = null,
    /** What the running task is doing when that differs from the task itself (removing unused runtimes). */
    val phase: String? = null,
    /** Cancel was pressed; the task is stopping. */
    val cancelling: Boolean = false,
    /** The running task is paused on a metered network ([MeteredGate]); null while it runs. */
    val meteredWait: MeteredWait? = null,
    /** The last task, a success: shown for a few seconds of Flatdroid on the screen. A failure goes to [Failures]. */
    val finished: FlatpakTask? = null,
    /** Bumped after every task, so lists of installed apps reload. */
    val generation: Int = 0,
    /** Tasks waiting for the running task or app, first in first out ([TaskQueue]). */
    val queue: List<FlatpakTask> = emptyList(),
    /** A catalog refresh joined the running or waiting update ([TaskQueue.joinsUpdate]): the update refreshes the catalog at its end. */
    val catalogWithUpdate: Boolean = false,
    /** What Update all's file check found changed, so it didn't update: asked about until answered ([FlatpakTasks.answerChanged]). */
    val changedBeforeUpdate: List<IntegrityGuard.Problem>? = null,
    /** Extra-data scripts changed other packages' files, which were reinstalled: told until closed ([FlatpakTasks.answerExtraData]). */
    val extraDataRestored: ExtraDataRestored? = null,
) {
    /**
     * How far the running task is, for a progress bar: Flatpak's percent of the current step, or
     * the task's own fraction; null when it can't say (deploying reports nothing, so a full bar
     * would look stuck).
     */
    val fraction: Float? get() = step?.percent?.takeIf { !step.deploying }?.let { it / 100f } ?: progress.takeIf { step == null }

    /** What the running task does now, for under its name: the step ("Installing 2/3: …"), finishing, or its last status line. */
    fun detail(context: Context): String? {
        val step = step
        return when {
            meteredWait == MeteredWait.ASK -> context.getString(R.string.task_paused_metered)
            meteredWait == MeteredWait.WIFI -> context.getString(R.string.task_waiting_wifi)
            step != null && step.ref == null ->
                context.getString(if (step.deploying) R.string.task_step_deploying_unnamed else R.string.task_step_unnamed, step.verb, step.index, step.total)
            step != null -> context.getString(if (step.deploying) R.string.task_step_deploying else R.string.task_step, step.verb, step.index, step.total, step.ref)
            finishing -> context.getString(R.string.task_finishing)
            else -> status
        }
    }

    /** The apps a waiting install has. */
    val queuedInstalls: Set<String> get() = queue.flatMapTo(LinkedHashSet()) { (it as? FlatpakTask.Install)?.appIds.orEmpty() }
}

/** The packages whose [scripts] ran when files of [changed] differed afterwards. */
data class ExtraDataRestored(val scripts: List<String>, val changed: List<String>)

/**
 * One app of an [FlatpakTask.Uninstall], with the user's choices for it. [deleteData] also removes
 * the app's private settings, data and home; [keepRuntimes] leaves runtimes nothing uses any more
 * for the next update to remove.
 */
data class UninstallApp(val appId: String, val deleteData: Boolean, val keepRuntimes: Boolean = false)

/** One Alpine program of an [FlatpakTask.AlpineRemove]: [packageName] is the package [appId]'s program came from. */
data class AlpineRemoval(val appId: String, val packageName: String, val deleteData: Boolean)

/**
 * The rules of the task queue, apart from Android for tests. First in, first out, except that the
 * queue holds at most one install and one uninstall: a later one joins the waiting one, in its
 * place (install A, uninstall B, install C, uninstall D runs as install A and C, then uninstall B
 * and D). A duplicate is queued once, and opposites cancel out: an uninstall of an app whose
 * install waits drops that install (and isn't queued), and an install of an app whose uninstall
 * waits drops that uninstall (the app stays as it is). Alpine package adds and removals wait as
 * one each the same way, and adding a package drops its waiting removal. Waiting installs (Flatpak
 * and Alpine) always run last ([installsLast]): what runs before them may free the space they need.
 */
object TaskQueue {
    /**
     * Whether [failed], a task that ended with an error or was cancelled, takes the waiting update
     * with it: after a reinstall that didn't finish, the update would only find the same changes.
     */
    fun dropsUpdate(failed: FlatpakTask): Boolean =
        failed is FlatpakTask.Reinstall || failed == FlatpakTask.ReinstallAll || failed is FlatpakTask.Restore

    /**
     * A catalog refresh asked while an update runs or waits isn't queued: the update refreshes the
     * catalog at its end instead, so it doesn't wait for the whole update and then a task of its own.
     */
    fun joinsUpdate(queue: List<FlatpakTask>, task: FlatpakTask, running: FlatpakTask?): Boolean =
        task == FlatpakTask.RefreshCatalog && (running == FlatpakTask.UpdateAll || FlatpakTask.UpdateAll in queue)

    fun add(queue: List<FlatpakTask>, task: FlatpakTask, running: FlatpakTask?): List<FlatpakTask> = installsLast(added(queue, task, running))

    /** [queue] with its installs moved behind every other task, each kind in its order. */
    fun installsLast(queue: List<FlatpakTask>): List<FlatpakTask> = queue.partition { !it.installs }.let { (others, installs) -> others + installs }

    private fun added(queue: List<FlatpakTask>, task: FlatpakTask, running: FlatpakTask?): List<FlatpakTask> = when (task) {
        is FlatpakTask.Install -> addInstall(queue, task.appIds, running)
        is FlatpakTask.Uninstall -> addUninstall(queue, task.apps, running)
        is FlatpakTask.AlpineInstall -> addAlpineInstall(queue, task.packages, running)
        is FlatpakTask.AlpineRemove -> addAlpineRemove(queue, task.programs, running)
        // The same again, or what runs now (an update or refresh right after one changes nothing).
        else -> if (task in queue || task == running) queue else queue + task
    }

    private fun addInstall(queue: List<FlatpakTask>, appIds: List<String>, running: FlatpakTask?): List<FlatpakTask> {
        val installing = (running as? FlatpakTask.Install)?.appIds.orEmpty()
        val queuedInstalls = queue.flatMap { (it as? FlatpakTask.Install)?.appIds.orEmpty() }
        val waitingUninstalls = queue.flatMap { (it as? FlatpakTask.Uninstall)?.appIds.orEmpty() }.toSet()
        // Cancelled out: the app's waiting uninstall goes, and the app stays installed.
        val cancelled = appIds.filter { it in waitingUninstalls }.toSet()
        var result = cancelled.fold(queue, ::withoutUninstall)
        val ids = appIds.distinct().filter { it !in installing && it !in queuedInstalls && it !in cancelled }
        if (ids.isEmpty()) return result
        val waiting = result.indexOfFirst { it is FlatpakTask.Install }
        result = if (waiting >= 0) {
            result.toMutableList().also { it[waiting] = FlatpakTask.Install((it[waiting] as FlatpakTask.Install).appIds + ids) }
        } else {
            result + FlatpakTask.Install(ids)
        }
        return result
    }

    private fun addUninstall(queue: List<FlatpakTask>, apps: List<UninstallApp>, running: FlatpakTask?): List<FlatpakTask> {
        val uninstalling = (running as? FlatpakTask.Uninstall)?.appIds.orEmpty()
        val waitingInstalls = queue.flatMap { (it as? FlatpakTask.Install)?.appIds.orEmpty() }.toSet()
        // Cancelled out: the app's waiting install goes, and nothing is uninstalled.
        val cancelled = apps.map { it.appId }.filter { it in waitingInstalls }.toSet()
        val added = apps.distinctBy { it.appId }.filter { it.appId !in cancelled && it.appId !in uninstalling }
        // Their reinstalls would be undone.
        var result = cancelled.fold(queue, ::withoutInstall).filterNot { it is FlatpakTask.Reinstall && it.appId in added.map(UninstallApp::appId) }
        if (added.isEmpty()) return result
        val waiting = result.indexOfFirst { it is FlatpakTask.Uninstall }
        result = if (waiting >= 0) {
            // An app already waiting keeps its place, with the newer choices.
            val earlier = (result[waiting] as FlatpakTask.Uninstall).apps
            val merged = earlier.map { old -> added.firstOrNull { it.appId == old.appId } ?: old } +
                added.filter { new -> earlier.none { it.appId == new.appId } }
            result.toMutableList().also { it[waiting] = FlatpakTask.Uninstall(merged) }
        } else {
            result + FlatpakTask.Uninstall(added)
        }
        return result
    }

    /** As [addInstall], for Alpine's packages: one waiting add, and a package added again keeps its program (its waiting removal goes). */
    private fun addAlpineInstall(queue: List<FlatpakTask>, packages: List<String>, running: FlatpakTask?): List<FlatpakTask> {
        val adding = (running as? FlatpakTask.AlpineInstall)?.packages.orEmpty()
        val queued = queue.flatMap { (it as? FlatpakTask.AlpineInstall)?.packages.orEmpty() }
        val removals = queue.flatMap { (it as? FlatpakTask.AlpineRemove)?.packages.orEmpty() }.toSet()
        val cancelled = packages.filter { it in removals }.toSet()
        var result = queue.mapNotNull { task ->
            if (task !is FlatpakTask.AlpineRemove) task
            else task.programs.filter { it.packageName !in cancelled }.takeIf { it.isNotEmpty() }?.let(FlatpakTask::AlpineRemove)
        }
        val names = packages.distinct().filter { it !in adding && it !in queued && it !in cancelled }
        if (names.isEmpty()) return result
        val waiting = result.indexOfFirst { it is FlatpakTask.AlpineInstall }
        result = if (waiting >= 0) {
            result.toMutableList().also { it[waiting] = FlatpakTask.AlpineInstall((it[waiting] as FlatpakTask.AlpineInstall).packages + names) }
        } else {
            result + FlatpakTask.AlpineInstall(names)
        }
        return result
    }

    /** As [addUninstall], for Alpine programs: one waiting removal, a program already in it keeps its place with the newer choice. */
    private fun addAlpineRemove(queue: List<FlatpakTask>, programs: List<AlpineRemoval>, running: FlatpakTask?): List<FlatpakTask> {
        val removing = (running as? FlatpakTask.AlpineRemove)?.appIds.orEmpty()
        val added = programs.distinctBy { it.appId }.filter { it.appId !in removing }
        if (added.isEmpty()) return queue
        val waiting = queue.indexOfFirst { it is FlatpakTask.AlpineRemove }
        if (waiting < 0) return queue + FlatpakTask.AlpineRemove(added)
        val earlier = (queue[waiting] as FlatpakTask.AlpineRemove).programs
        val merged = earlier.map { old -> added.firstOrNull { it.appId == old.appId } ?: old } +
            added.filter { new -> earlier.none { it.appId == new.appId } }
        return queue.toMutableList().also { it[waiting] = FlatpakTask.AlpineRemove(merged) }
    }

    /** [appId] taken out of the waiting installs (an install left with no app goes). */
    fun withoutInstall(queue: List<FlatpakTask>, appId: String): List<FlatpakTask> = queue.mapNotNull { task ->
        if (task is FlatpakTask.Install && appId in task.appIds) (task.appIds - appId).takeIf { it.isNotEmpty() }?.let(FlatpakTask::Install) else task
    }

    /** [name] taken out of the waiting Alpine add (an add left with no package goes). */
    fun withoutAlpinePackage(queue: List<FlatpakTask>, name: String): List<FlatpakTask> = queue.mapNotNull { task ->
        if (task is FlatpakTask.AlpineInstall && name in task.packages) (task.packages - name).takeIf { it.isNotEmpty() }?.let(FlatpakTask::AlpineInstall) else task
    }

    /** [appId], an Alpine program, taken out of the waiting removal (a removal left with no program goes). */
    fun withoutAlpineRemoval(queue: List<FlatpakTask>, appId: String): List<FlatpakTask> = queue.mapNotNull { task ->
        if (task is FlatpakTask.AlpineRemove && appId in task.appIds) task.programs.filter { it.appId != appId }.takeIf { it.isNotEmpty() }?.let(FlatpakTask::AlpineRemove) else task
    }

    /** [appId] taken out of the waiting uninstall (an uninstall left with no app goes). */
    fun withoutUninstall(queue: List<FlatpakTask>, appId: String): List<FlatpakTask> = queue.mapNotNull { task ->
        if (task is FlatpakTask.Uninstall && appId in task.appIds) task.apps.filter { it.appId != appId }.takeIf { it.isNotEmpty() }?.let(FlatpakTask::Uninstall) else task
    }
}

/** Process-wide task state: written by [FlatpakTaskService], read by the UI. */
object FlatpakTasks {
    /** How long a finished task's "Done" stays in the bar, counted while Flatdroid's screen shows it ([barShown]). */
    private const val DONE_SHOWN_MS = 4_000L
    private val shown = MutableStateFlow(false)

    private val _ui = MutableStateFlow(FlatpakTaskUi())
    val ui: StateFlow<FlatpakTaskUi> = _ui.asStateFlow()
    private val logBuffer = LineBuffer(maxLines = 1_000, scope = appScope)
    /** The running or last task's output; repeated progress of one step is kept as one line. */
    val log: StateFlow<List<String>> = logBuffer.lines
    private var progress = FlatpakProgress()

    /** Also clears how the last app session ended: one banner at a time. */
    internal fun begin(task: FlatpakTask): Boolean {
        SessionController.dismissMessage()
        var started = false
        _ui.update {
            // Run again when another thread changed the state meanwhile: only the last try counts.
            started = false
            if (it.running != null) it else {
                started = true
                it.copy(running = task, step = null, finishing = false, phase = null, status = null, progress = null, finished = null, cancelling = false, meteredWait = null)
            }
        }
        if (started) {
            logBuffer.clear()
            // The last task's steps stay in the parser otherwise, and show in the bar at the first line.
            progress = FlatpakProgress()
        }
        return started
    }

    /** A line of Flatdroid's own; [status] also shows it as the task's status line. */
    internal fun log(line: String, status: Boolean = true) {
        DebugLog.i(line)
        val isProgress = progress.feed(line)
        // Each step reports its progress many times: keep only its latest line.
        logBuffer.add(line) { last -> isProgress && FlatpakProgress.sameStep(last, line) }
        _ui.update { it.copy(step = progress.current, finishing = progress.finishing, status = if (status && line.isNotBlank()) line else it.status) }
    }

    /** A line of a command's output: logged, and the status line only if it is one ([FlatpakProgress.isStatus]). */
    internal fun output(line: String) = log(line, status = FlatpakProgress.isStatus(line))

    /** The running task's progress, 0 to 1; null when it can't say. */
    internal fun progress(fraction: Float?) = _ui.update { it.copy(progress = fraction?.coerceIn(0f, 1f)) }

    /** How far the step still showing is, from Flatdroid's own part of its download ([RepoFile]); to the user it is the same install. */
    internal fun stepProgress(fraction: Float) {
        progress.at((fraction * 100).toInt())
        _ui.update { it.copy(step = progress.current) }
    }

    internal fun cancelling(phase: String) = _ui.update { it.copy(phase = phase, cancelling = true, meteredWait = null) }

    /** Update all found [problems] and stopped: the user is asked what to do. */
    internal fun changedBeforeUpdate(problems: List<IntegrityGuard.Problem>) = _ui.update { it.copy(changedBeforeUpdate = problems) }

    /** The question about [FlatpakTaskUi.changedBeforeUpdate] was answered or dismissed. */
    fun answerChanged() = _ui.update { it.copy(changedBeforeUpdate = null) }

    internal fun extraDataRestored(restored: ExtraDataRestored) = _ui.update { it.copy(extraDataRestored = restored) }

    /** The notice of [FlatpakTaskUi.extraDataRestored] was closed. */
    fun answerExtraData() = _ui.update { it.copy(extraDataRestored = null) }

    internal fun meteredWait(wait: MeteredWait?) = _ui.update { if (it.running == null || it.cancelling) it else it.copy(meteredWait = wait) }

    /** Starts following a new flatpak command's output; [phase] describes it, if not the task itself. */
    internal fun newCommand(phase: String?) {
        progress = FlatpakProgress()
        _ui.update { it.copy(step = null, finishing = false, phase = phase, status = null, progress = null) }
    }

    /** [task] was claimed ([begin]) but its service couldn't start: nothing ran, so nothing is reported. */
    internal fun abandon(task: FlatpakTask) = _ui.update { if (it.running == task) it.copy(running = null, step = null, cancelling = false, meteredWait = null) else it }

    /**
     * [task] ended. A success leaves the bar by itself after [DONE_SHOWN_MS] of Flatdroid on the
     * screen (unless something replaced it meanwhile): one that ended in the background is still
     * there when the user comes back. A failure or a cancel goes to [Failures], with its log.
     */
    internal fun end(task: FlatpakTask, error: String?) {
        if (error != null) Failures.taskFailed(task, error, logBuffer.snapshot())
        val ended = _ui.updateAndGet {
            it.copy(
                running = null, step = null, phase = null, progress = null, cancelling = false, meteredWait = null,
                finished = task.takeIf { error == null }, generation = it.generation + 1,
            )
        }
        if (error != null) return
        appScope.launch {
            var left = DONE_SHOWN_MS
            while (left > 0) {
                shown.first { it }
                val from = SystemClock.uptimeMillis()
                // Left before the time was up: the rest counts once the screen is back.
                withTimeoutOrNull(left) { shown.first { !it } } ?: break
                left -= SystemClock.uptimeMillis() - from
            }
            _ui.update { if (it.finished == task && it.generation == ended.generation) it.copy(finished = null) else it }
        }
    }

    /** Whether Flatdroid's screen with the bottom bar is in front ([MainActivity]'s start and stop). */
    fun barShown(on: Boolean) {
        shown.value = on
    }

    /** Queues [task] behind what runs ([TaskQueue.add]), or lets the update do it ([TaskQueue.joinsUpdate]). */
    internal fun enqueue(task: FlatpakTask) = _ui.update {
        if (TaskQueue.joinsUpdate(it.queue, task, it.running)) it.copy(catalogWithUpdate = true)
        else it.copy(queue = TaskQueue.add(it.queue, task, it.running))
    }

    /** Whether a catalog refresh joined the update; it is taken by whoever asks first ([enqueue]). */
    internal fun takeCatalogWithUpdate(): Boolean {
        var taken = false
        _ui.update { taken = it.catalogWithUpdate; it.copy(catalogWithUpdate = false) }
        return taken
    }

    /** Takes [task] out of the queue; a waiting update hands a refresh that joined it back to the queue. */
    fun unqueue(task: FlatpakTask) = _ui.update {
        val handBack = task == FlatpakTask.UpdateAll && it.catalogWithUpdate && it.running != FlatpakTask.UpdateAll
        if (handBack) it.copy(queue = it.queue.map { t -> if (t == task) FlatpakTask.RefreshCatalog else t }, catalogWithUpdate = false)
        else it.copy(queue = it.queue - task)
    }

    /** [task] failed or was cancelled: the waiting update goes with it where [TaskQueue.dropsUpdate] says. */
    internal fun failed(task: FlatpakTask) {
        if (TaskQueue.dropsUpdate(task) && FlatpakTask.UpdateAll in _ui.value.queue) unqueue(FlatpakTask.UpdateAll)
    }

    /** Takes [appId] out of the waiting installs. */
    fun unqueueInstall(appId: String) = _ui.update { it.copy(queue = TaskQueue.withoutInstall(it.queue, appId)) }

    /** Takes [appId] out of [task], a waiting install, uninstall, Alpine add (its package name) or Alpine removal; the task goes when nothing is left. */
    fun unqueueApp(task: FlatpakTask, appId: String) = _ui.update {
        it.copy(
            queue = when (task) {
                is FlatpakTask.Install -> TaskQueue.withoutInstall(it.queue, appId)
                is FlatpakTask.Uninstall -> TaskQueue.withoutUninstall(it.queue, appId)
                is FlatpakTask.AlpineInstall -> TaskQueue.withoutAlpinePackage(it.queue, appId)
                is FlatpakTask.AlpineRemove -> TaskQueue.withoutAlpineRemoval(it.queue, appId)
                else -> it.queue - task
            },
        )
    }

    fun clearQueue() = _ui.update { it.copy(queue = emptyList(), catalogWithUpdate = false) }

    /** The next waiting task, taken out of the queue; null when none waits. */
    internal fun takeNext(): FlatpakTask? {
        var taken: FlatpakTask? = null
        _ui.update { taken = it.queue.firstOrNull(); it.copy(queue = it.queue.drop(1)) }
        return taken
    }

    /** [task] back at the front of the queue (it couldn't start after all), an install still behind the rest. */
    internal fun putBack(task: FlatpakTask) = _ui.update { it.copy(queue = TaskQueue.installsLast(listOf(task) + it.queue)) }

    fun dismiss() {
        _ui.update { it.copy(finished = null) }
        if (_ui.value.running == null) logBuffer.clear()
    }
}
