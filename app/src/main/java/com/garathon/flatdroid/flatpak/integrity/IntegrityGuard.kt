package com.garathon.flatdroid.flatpak.integrity

import android.content.Context
import android.system.Os
import com.garathon.flatdroid.alpine.AlpineEnvironment
import com.garathon.flatdroid.flatpak.Deployment
import com.garathon.flatdroid.flatpak.FlatpakInstallation
import com.garathon.flatdroid.flatpak.FlatpakRef
import com.garathon.flatdroid.launcher.LaunchPlanner
import com.garathon.flatdroid.launcher.electron.ElectronSwap
import com.garathon.flatdroid.setup.rootfs.AndroidTarFs
import com.garathon.flatdroid.storage.AppData
import java.io.File

/**
 * Orchestrates the file-integrity check over all the deployments one app uses (the app, its
 * runtime and their extensions). Checks every deployment and gathers every change, so a report
 * covers all affected packages, not just the first. Baselines and the check both run from the
 * host side (outside proot); the manifests live in Flatdroid's private storage.
 *
 * A baseline, once recorded for a commit, is never replaced: a reinstall or update that brings
 * the same commit back must match it, so damaged local data Flatpak reuses can't become the new
 * "known good" (link2symlink keeps a deployed file and its repository object in one file).
 *
 * An app's Electron swap ([ElectronSwap]) is checked with it: bound over the app's Electron, it is
 * as writable to the app as its deployment. Its baseline is recorded when it is built, and
 * replaced when it is built again.
 */
class IntegrityGuard(context: Context) {
    private val env = AlpineEnvironment.get(context)
    private val installation = FlatpakInstallation(env.flatpakDir, env.arch)
    private val check = FileIntegrityCheck(AppData.integrityDir(context), File(env.paths().l2sDir))
    private val electronDir = AppData.electronDir(context)

    /** A deployment whose files changed since its baseline. */
    data class Problem(val deployment: Deployment, val tampered: List<String>, val removed: List<String>) {
        val ref: FlatpakRef get() = deployment.ref
        /** The deployed files behind [tampered]. */
        val changedFiles: List<File> get() = tampered.map { if (it == METADATA) File(deployment.dir, "metadata") else File(deployment.files, it) }
    }

    companion object {
        /**
         * Deployment-relative paths Flatdroid overrides at every launch with its own file (the
         * `/etc` files the launcher binds). The app only ever reads Flatdroid's version, never the
         * deployment's, and proot leaves an empty stub where the runtime ships none (so a launch
         * changes the deployment). They are therefore left out of the check.
         */
        val OVERRIDDEN_PATHS: Set<String> = LaunchPlanner.ETC_OVERRIDES.map { "etc/$it" }.toSet()

        /** [OVERRIDDEN_PATHS], and `/etc/ld.so.cache` where the launcher binds its own over it ([LaunchPlanner.buildsLdCache]). */
        fun overriddenPaths(files: File): Set<String> =
            if (LaunchPlanner.buildsLdCache(files)) OVERRIDDEN_PATHS + "etc/${LaunchPlanner.LD_CACHE}" else OVERRIDDEN_PATHS

        /** Where extra-data scripts unpack, relative to a deployment's `files/` (`/app/extra`). */
        const val EXTRA_DIR = "extra"

        /** An Electron swap's manifest name, kept apart from the deployments' commits. */
        fun swapKey(appId: String) = "electron-$appId"

        /** How a changed `metadata` (beside `files/`) is reported among the changed paths. */
        const val METADATA = "../metadata"

        /** The paths [adoptRedownloaded] records again: every [tampered] one, and the [removed] ones that didn't come back. */
        fun adoptedPaths(tampered: List<String>, removed: List<String>, exists: (String) -> Boolean): List<String> =
            tampered + removed.filterNot(exists)
    }

    /**
     * Records the baseline of each deployment [appId] uses that doesn't have one yet (manifests are
     * keyed by the deployment's commit, so after an update an app whose commit didn't change keeps
     * its baseline and only new or updated commits are hashed). [baselinedCommits], shared across
     * the apps of one task, keeps a runtime used by several apps from being hashed once per app.
     * [onStart] is called for each deployment that is actually baselined, before it is hashed.
     * Commits in [skip] are left for later (deployments whose extra-data script hasn't run yet).
     */
    fun recordBaseline(
        appId: String,
        baselinedCommits: MutableSet<String> = mutableSetOf(),
        skip: Set<String> = emptySet(),
        onStart: (ref: FlatpakRef) -> Unit = {},
        onProgress: (ref: FlatpakRef, done: Int, total: Int) -> Unit = { _, _, _ -> },
    ) {
        for (d in installation.deploymentsFor(appId)) {
            if (d.dir.name in skip || !baselinedCommits.add(d.dir.name)) continue
            record(d.dir.name, d.dir) { onStart(d.ref); { done, total -> onProgress(d.ref, done, total) } }
        }
        val swap = swapOf(appId) ?: return
        if (check.hasBaseline(swapKey(appId))) return
        val ref = installation.app(appId)?.ref ?: return
        onStart(ref)
        check.baseline(swapKey(appId), swap, onProgress = { done, total -> onProgress(ref, done, total) })
    }

    /** [appId]'s Electron swap when it is prepared for the app's current deployment; null otherwise. */
    fun swapOf(appId: String): File? {
        val app = installation.app(appId) ?: return null
        return File(electronDir, appId).takeIf { ElectronSwap.isPreparedFor(it, app, AndroidTarFs) }
    }

    /**
     * After [appId]'s swap was built: drops the baseline of an earlier build, and records this one's
     * when [record] (the file check is on; otherwise the first check records it).
     */
    fun swapBuilt(appId: String, record: Boolean) {
        check.manifestFile(swapKey(appId)).delete()
        if (record) swapOf(appId)?.let { check.baseline(swapKey(appId), it) }
    }

    /**
     * Checks [appId]'s swap against its baseline. Without one it is recorded now and trusted, as a
     * deployment is. Null when the app has no swap prepared.
     */
    fun verifySwap(
        appId: String,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false },
    ): FileIntegrity.Diff? {
        val swap = swapOf(appId) ?: return null
        val key = swapKey(appId)
        check.verify(key, swap, emptySet(), onProgress, cancelled)?.let { return it }
        check.baseline(key, swap, emptySet(), onProgress, cancelled)
        return FileIntegrity.Diff(emptyList(), emptyList())
    }

    /** Forgets [appId]'s swap's baseline, after the swap was removed. */
    fun forgetSwap(appId: String) {
        check.manifestFile(swapKey(appId)).delete()
    }

    /**
     * Records the baseline of the deployment in [dir] (`<kind>/<ID>/<arch>/<branch>/<commit>`) if
     * its commit has none: one whose extra-data script just ran.
     */
    fun recordDeployment(dir: File, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }) = record(dir.name, dir) { onProgress }

    /**
     * After [dir]'s extra-data script ran: its `extra` folder, the only place the script may write,
     * is recorded again as the script left it; the rest of a baseline taken before (at a first
     * launch of an app installed from the terminal) stays, and must still match. Without a
     * baseline, the whole deployment is recorded.
     */
    fun recordAfterExtraData(dir: File) {
        if (!check.refreshUnder(dir.name, File(dir, "files"), EXTRA_DIR)) recordDeployment(dir)
    }

    /** [commit]'s metadata hash and file baseline from [dir], each unless recorded; [starting] is called before hashing the files. */
    private fun record(commit: String, dir: File, starting: () -> (Int, Int) -> Unit) {
        val metadata = File(dir, "metadata")
        if (check.metadataMatches(commit, metadata) == null) check.baselineMetadata(commit, metadata)
        if (check.hasBaseline(commit)) return
        val progress = starting()
        val files = File(dir, "files")
        check.baseline(commit, files, overriddenPaths(files), progress)
    }

    /**
     * Checks every deployment [appId] uses. A deployment with no baseline yet is baselined now and
     * trusted (the state before the check was first on can't be verified). Returns every deployment
     * that changed; empty means all files match. [cancelled] lets the user skip.
     */
    fun verify(
        appId: String,
        onProgress: (ref: FlatpakRef, done: Int, total: Int) -> Unit = { _, _, _ -> },
        cancelled: () -> Boolean = { false },
    ): List<Problem> = verify(installation.deploymentsFor(appId), onProgress, cancelled, recordMissing = true)

    /**
     * [verify] over the deployments of [refs] (as Flatpak installs them) and every deployment
     * [appIds] use, each commit once (before an update reuses their data, or to find what a
     * reinstall must restore). A deployment without a baseline is skipped: there is nothing to
     * compare it with, and hashing it all here would hold up the task (it is recorded at its app's
     * next launch, or by Record baselines).
     */
    fun verifyAll(
        appIds: List<String>,
        refs: Collection<String> = emptyList(),
        onProgress: (ref: FlatpakRef, done: Int, total: Int) -> Unit = { _, _, _ -> },
    ): List<Problem> {
        val deployments = refs.mapNotNull(installation::byInstallRef) + appIds.flatMap(installation::deploymentsFor)
        return verify(deployments.distinctBy { it.dir.name }, onProgress, { false }, recordMissing = false)
    }

    /** [packages] that are still deployed, as the problems they were noted with (for [keep]). */
    fun problems(packages: List<PendingPackage>): List<Problem> =
        packages.mapNotNull { p -> installation.byInstallRef(p.ref)?.let { Problem(it, p.changed, p.removed) } }

    /**
     * Checks [deployments] in order; [onProgress] gets `0` of `0` while a deployment's files are
     * still being listed.
     */
    private fun verify(
        deployments: List<Deployment>,
        onProgress: (ref: FlatpakRef, done: Int, total: Int) -> Unit,
        cancelled: () -> Boolean,
        recordMissing: Boolean,
    ): List<Problem> {
        val problems = mutableListOf<Problem>()
        for (d in deployments.filter { recordMissing || check.hasBaseline(it.dir.name) }) {
            if (cancelled()) break
            val metadata = File(d.dir, "metadata")
            val metadataChanged = when (check.metadataMatches(d.dir.name, metadata)) {
                null -> { if (recordMissing) check.baselineMetadata(d.dir.name, metadata); false }
                true -> false
                false -> true
            }
            val progress = { done: Int, total: Int -> onProgress(d.ref, done, total) }
            val ignore = overriddenPaths(d.files)
            val diff = check.verify(d.dir.name, d.files, ignore, progress, cancelled)
            if (diff == null) {
                // First time (or install predating the check): trust the current files as the baseline.
                check.baseline(d.dir.name, d.files, ignore, progress, cancelled)
            }
            val tampered = (if (metadataChanged) listOf(METADATA) else emptyList()) + diff?.tampered.orEmpty()
            val removed = diff?.removed.orEmpty()
            if (tampered.isNotEmpty() || removed.isNotEmpty()) problems += Problem(d, tampered, removed)
        }
        return problems
    }

    /** Whether every deployed commit has a baseline (false after installs or updates while the check was off). */
    fun allBaselined(): Boolean =
        deployedCommits().all(check::hasBaseline) && preparedSwaps().all { check.hasBaseline(swapKey(it)) }

    /**
     * After a reinstall that removed [problems]' changed files from the repository ([ChangedContent]):
     * those files had to be downloaded again, and OSTree checks every object it fetches against its
     * commit (a repository file no Flatpak can reach), so their new content replaces their baseline
     * entries, which may have been recorded from the changed files ("trust" after a change). A
     * removed file was not downloaded again for sure (its repository object may have been reused),
     * so one that is back must match its entry. A changed or removed path the fresh deployment
     * doesn't have isn't part of the commit (written into it after the baseline was taken, by a
     * tool or an older Flatdroid) and leaves the baseline. Only those paths, and only where the
     * same commit is still deployed; every other file must match.
     */
    fun adoptRedownloaded(problems: List<Problem>) =
        rerecord(problems) { p -> adoptedPaths(p.tampered, p.removed) { path -> exists(File(p.deployment.files, path)) } }

    /**
     * The user keeps [problems]' changes: their paths (and metadata) are recorded again as they
     * are now, so the check takes them as the originals. Every other file must still match.
     */
    fun keep(problems: List<Problem>) = rerecord(problems) { it.tampered + it.removed }

    /**
     * Installed apps whose reinstalls ([com.garathon.flatdroid.flatpak.tasks.FlatpakTask.Reinstall])
     * together restore every deployment of [problems], as few as this finds: each changed app
     * itself, then an app for each runtime or extension no chosen app uses yet.
     */
    fun appsToReinstall(problems: List<Problem>): List<String> {
        val left = problems.map { it.deployment.dir.name }.toMutableSet()
        val chosen = mutableListOf<String>()
        val uses = installation.appIds().associateWith { id -> installation.deploymentsFor(id).map { it.dir.name }.toSet() }
        fun choose(id: String) {
            chosen += id
            left -= uses[id].orEmpty()
        }
        problems.filter { it.deployment.kind == "app" && it.ref.name in uses }.forEach { choose(it.ref.name) }
        for (p in problems) {
            if (p.deployment.dir.name !in left) continue
            uses.entries.firstOrNull { p.deployment.dir.name in it.value }?.let { choose(it.key) }
        }
        return chosen.distinct()
    }

    /** Records [paths] of each problem's baseline again from what is deployed now. */
    private fun rerecord(problems: List<Problem>, paths: (Problem) -> List<String>) {
        for (p in problems) {
            val d = p.deployment
            if (!d.dir.isDirectory) continue
            if (METADATA in p.tampered) check.baselineMetadata(d.dir.name, File(d.dir, "metadata"))
            check.refresh(d.dir.name, d.files, paths(p) - METADATA)
        }
    }

    /** Whether [file] is there, a dangling link too. */
    private fun exists(file: File): Boolean = runCatching { Os.lstat(file.path) }.isSuccess

    /** Removes manifests for commits no longer deployed (after an update, uninstall or reset), and for swaps no longer there. */
    fun cleanOrphans() = check.cleanExcept(deployedCommits() + preparedSwaps().map(::swapKey))

    /** The apps whose Electron swap is prepared for their current deployment. */
    private fun preparedSwaps(): List<String> = electronDir.list().orEmpty().filter { swapOf(it) != null }

    private fun deployedCommits(): Set<String> {
        val deployed = mutableSetOf<String>()
        for (kind in listOf("app", "runtime")) {
            File(env.flatpakDir, kind).listFiles().orEmpty().forEach { id ->
                id.listFiles().orEmpty().forEach { arch ->
                    arch.listFiles().orEmpty().forEach { branch ->
                        val active = File(branch, "active")
                        runCatching { active.canonicalFile.name }.getOrNull()?.takeIf { active.exists() }?.let(deployed::add)
                    }
                }
            }
        }
        return deployed
    }
}
