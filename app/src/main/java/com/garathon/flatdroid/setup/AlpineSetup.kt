package com.garathon.flatdroid.setup

import android.content.Context
import android.os.StatFs
import com.garathon.flatdroid.BuildConfig
import com.garathon.flatdroid.R
import com.garathon.flatdroid.alpine.AlpineEnvironment
import com.garathon.flatdroid.alpine.programs.AlpinePackages
import com.garathon.flatdroid.alpine.programs.AlpinePrograms
import com.garathon.flatdroid.flatpak.tasks.FlatpakCommands
import com.garathon.flatdroid.launcher.LauncherFiles
import com.garathon.flatdroid.proot.ProcessResult
import com.garathon.flatdroid.settings.UserSettings
import com.garathon.flatdroid.setup.rootfs.AndroidTarFs
import com.garathon.flatdroid.setup.rootfs.DownloadRootfsSource
import com.garathon.flatdroid.setup.rootfs.deleteTree
import java.io.File
import java.io.IOException
import android.system.Os
import java.util.concurrent.atomic.AtomicReference

/** What each [SetupStep] does in Alpine. */
class AlpineSetup(
    /** For the user-facing texts. */
    private val context: Context,
    private val env: AlpineEnvironment,
    private val launcherFiles: LauncherFiles,
) {
    fun perform(step: SetupStep, reporter: SetupReporter) = when (step) {
        SetupStep.ROOTFS -> rootfs(reporter)
        SetupStep.PACKAGES -> packages(reporter)
        SetupStep.FLATHUB -> flathub(reporter)
        SetupStep.CONFIG_FILES -> configFiles()
        SetupStep.SETTINGS -> applySettings(reporter)
    }

    private fun rootfs(reporter: SetupReporter) {
        if (env.isInstalled()) return checkProot(reporter)
        requireSpace(ROOTFS_BYTES + PACKAGES_BYTES)
        val arch = env.arch
        val sha256 = when (arch) {
            "aarch64" -> BuildConfig.ALPINE_SHA256_AARCH64
            else -> BuildConfig.ALPINE_SHA256_X86_64
        }
        val version = BuildConfig.ALPINE_VERSION
        val url = DownloadRootfsSource.alpineUrl(BuildConfig.ALPINE_BRANCH, version, arch)
        reporter.log("Downloading $url")
        val source = DownloadRootfsSource(
            version, sha256, url,
            cacheFile = File(env.cacheDir, "alpine-minirootfs-$version-$arch.tar.gz"),
        ) { done, total ->
            val fraction = if (total > 0) done.toFloat() / total else null
            reporter.progress(fraction, context.getString(R.string.setup_progress_mib, mib(done), if (total > 0) mib(total) else "?"))
            if (done == total) reporter.progress(null, context.getString(R.string.setup_progress_extracting))
        }
        env.installer.install(source)
        reporter.log("Extracted Alpine $version ($arch)")
        checkProot(reporter)
    }

    /** Fails early, with proot's own output, on a device where proot can't run Alpine at all. */
    private fun checkProot(reporter: SetupReporter) {
        reporter.progress(null, context.getString(R.string.setup_progress_proot))
        val result = run(listOf("/bin/true"), reporter)
        if (result.exitCode != 0) throw IOException(context.getString(R.string.setup_error_proot, lastLine(result)))
        // What the next steps need from the rootfs.
        requireFiles(listOf("sbin/apk", "bin/busybox"))
    }

    /** Setup's downloads and installs all go to this app's internal storage (files and cache). */
    private fun requireSpace(bytes: Long) {
        val free = StatFs(env.cacheDir.path).availableBytes
        if (free < bytes) {
            throw IOException(context.getString(R.string.setup_error_space, free shr 20, bytes shr 20))
        }
    }

    private fun packages(reporter: SetupReporter) {
        // A retry after a partial install needs less; only check while packages are missing.
        if (run(listOf("/sbin/apk", "info", "-e") + PACKAGES, reporter).exitCode != 0) requireSpace(PACKAGES_BYTES)
        val cache = env.apkCacheDir.apply { mkdirs() }
        // Upgrade the minirootfs's own packages first: `apk add` alone only upgrades what the new
        // packages require, so base packages would miss fixes released after the minirootfs.
        reporter.progress(null, context.getString(R.string.setup_progress_upgrade))
        requireApkWorked(apk(listOf("upgrade"), cache, reporter))
        reporter.progress(null, context.getString(R.string.setup_progress_packages))
        var run = apk(addArgs(SETUP_VIRTUAL, PACKAGES), cache, reporter)
        requireApkWorked(run)
        var summary = run.summary
        // apk ends with "OK: …" or "N errors; …". The count is kept in apk's database, so a later
        // run still reports packages whose install scripts failed; `apk fix` reinstalls those, which
        // runs their scripts and triggers again.
        if (!summary.ok) {
            reporter.progress(null, context.getString(R.string.setup_progress_fix))
            run = apk(listOf("fix"), cache, reporter)
            requireApkWorked(run)
            summary = run.summary
        }
        if (!summary.ok) {
            val failed = summary.errors.ifEmpty { listOf(summary.line ?: "no summary line") }
            throw IOException(context.getString(R.string.setup_error_scripts, failed.joinToString("\n")))
        }
        val check = run(listOf("/sbin/apk", "info", "-e") + PACKAGES, reporter)
        if (check.exitCode != 0) {
            val installed = check.output.lines().filter { it.isNotBlank() }.toSet()
            throw IOException(context.getString(R.string.setup_error_packages, PACKAGES.filter { it !in installed }.joinToString(" ")))
        }
        // The packages are listed as installed: check that they are there and that Flatpak runs.
        requireFiles(PACKAGE_FILES)
        val flatpak = run(listOf(FlatpakCommands.FLATPAK, "--version"), reporter)
        if (flatpak.exitCode != 0) throw IOException(context.getString(R.string.setup_error_flatpak_check, lastLine(flatpak).ifEmpty { "exit ${flatpak.exitCode}" }))
        addBackUserPackages(cache, reporter)
        AndroidTarFs.deleteTree(cache)
    }

    /**
     * The packages the user had added before a reset that kept Flatpaks ([AlpineReset]), added
     * again. apk refuses a whole list for one package Alpine no longer has, so those are left out
     * and named in the log, as is any other error of theirs: setup doesn't fail over them. Only without
     * the network does the step fail and the note stay, so Retry goes on from it.
     */
    private fun addBackUserPackages(cache: File, reporter: SetupReporter) {
        val file = SetupController.userPackagesFile(context)
        // Not what the fresh Alpine has already (its own base packages, setup's).
        val present = AlpinePrograms.worldOf(env.installer.rootfs)
        val names = runCatching { file.readText() }.getOrNull()?.lines()?.filter { AlpinePackages.isPackageName(it) && it !in present }.orEmpty()
        if (names.isNotEmpty()) try {
            reporter.progress(null, context.getString(R.string.setup_progress_user_packages))
            var run = apk(listOf("add") + names, cache, reporter)
            if (run.summary.unselectable) {
                val missing = run.summary.missingPackages.toSet()
                val left = names.filter { it !in missing }
                reporter.log("Not in Alpine any more, so not added back: ${missing.joinToString(" ")}")
                if (missing.isNotEmpty() && left.isNotEmpty()) run = apk(listOf("add") + left, cache, reporter)
            }
            if (run.exitCode != 0 || !run.summary.ok) reporter.log("Your packages weren't all added back: ${run.summary.errors.firstOrNull() ?: run.summary.line ?: "exit ${run.exitCode}"}")
            // With them, the cursor theme they had ([CURSORS]).
            if (!File(env.installer.rootfs, CURSORS_THEME_DIR).isDirectory) apk(addArgs(CURSORS_VIRTUAL, listOf(CURSORS)), cache, reporter)
        } catch (e: Unreachable) {
            throw e
        } catch (e: IOException) {
            reporter.log("Your packages weren't all added back: ${e.message}")
        }
        file.delete()
    }

    /** The package servers can't be reached. */
    private class Unreachable(message: String) : IOException(message)

    /** An apk command's end: its exit code and what it printed last. */
    private class ApkRun(val exitCode: Int?, val summary: ApkSummary)

    /**
     * Fails a run that couldn't reach the package servers (apk goes on with what it has, and says
     * OK when the packages are installed already), or that failed for another reason than a
     * package's own scripts, which `apk fix` runs again.
     */
    private fun requireApkWorked(run: ApkRun) {
        if (run.summary.networkErrors.isNotEmpty()) {
            throw IOException(context.getString(R.string.setup_error_network, run.summary.networkErrors.first()))
        }
        if (run.summary.unselectable) {
            // Online, so Alpine's packages don't have one setup asks for (renamed or dropped).
            val names = run.summary.missingPackages.ifEmpty { null }?.joinToString(" ")
            throw IOException(
                if (names != null) context.getString(R.string.setup_error_no_such_package, names)
                else context.getString(R.string.setup_error_unselectable),
            )
        }
        if (run.exitCode != 0 && run.summary.errors.isEmpty() && !run.summary.ok) {
            throw IOException(context.getString(R.string.setup_error_apk, run.exitCode ?: -1))
        }
    }

    /** Fails when one of [paths] (relative to the rootfs) is missing: a step that said it finished has to have left them. */
    private fun requireFiles(paths: List<String>) {
        val root = env.installer.rootfs
        val missing = paths.filter { val f = File(root, it); !f.exists() && runCatching { Os.readlink(f.path) }.isFailure }
        if (missing.isNotEmpty()) throw IOException(context.getString(R.string.setup_error_missing, missing.joinToString(" ")))
    }

    /**
     * Runs one apk command with the package cache and progress; returns how it ended. The first
     * line that is an error (apk's own, but not a package's script error, which `apk fix` runs
     * again) or says the package servers can't be reached stops it (it would go on for as long as
     * every repository takes to time out) and fails the step at once. The message says the servers
     * can't be reached when a line said so, that storage is full when it is, and otherwise gives the
     * error line. Packages apk can't select end the run by themselves ([requireApkWorked]).
     */
    private fun apk(args: List<String>, cache: File, reporter: SetupReporter): ApkRun {
        val output = mutableListOf<String>()
        val setupThread = Thread.currentThread()
        val unreachable = AtomicReference<String?>(null)
        val failure = AtomicReference<String?>(null)
        fun failed(line: String) = unreachable.get()?.let { Unreachable(context.getString(R.string.setup_error_network, it)) }
            ?: IOException(if (ApkSummary.isNoSpace(line)) context.getString(R.string.setup_error_disk_full) else context.getString(R.string.setup_error_apk_line, line))
        val result = try {
            run(
                apkCommand(args),
                reporter,
                timeoutSeconds = 60 * 60,
                extraBinds = listOf(cache.path to APK_CACHE),
            ) { line ->
                output += line
                if (ApkSummary.isNetworkError(line)) unreachable.compareAndSet(null, line.trim())
                // Interrupting the setup thread, which waits for the command, stops it (as cancelling does).
                if ((ApkSummary.isNetworkError(line) || ApkSummary.isFatalError(line)) && failure.compareAndSet(null, line.trim())) setupThread.interrupt()
                ApkProgress.parse(line)?.let { (done, total) ->
                    reporter.progress(done.toFloat() / total, line.substringAfter(") ").trim())
                }
            }
        } catch (e: InterruptedException) {
            // Ours, from the output; anything else is a cancellation and goes on.
            throw failed(failure.get() ?: throw e)
        }
        // It ended before the interrupt was seen: take the interrupt back, so it isn't taken for a cancellation later.
        failure.get()?.let { line ->
            Thread.interrupted()
            throw failed(line)
        }
        return ApkRun(result.exitCode, ApkSummary.parse(output))
    }

    private fun flathub(reporter: SetupReporter) {
        // Importing Flathub's signing key runs gpg, which has failed under proot before (fork on
        // x86_64, hard links through unresolved paths on arm64; both fixed), so remote-add is
        // retried. A failed attempt still writes the remote's config without its key, and
        // --if-not-exists would then accept that remote although nothing can be verified or
        // installed from it. So success means the key file exists, and a remote without one is
        // deleted, before a retry and when giving up.
        val key = File(env.installer.rootfs, FlatpakCommands.FLATHUB_KEY)
        for (attempt in 1..REMOTE_ADD_ATTEMPTS) {
            reporter.progress(
                null,
                if (attempt == 1) context.getString(R.string.setup_progress_flathub)
                else context.getString(R.string.setup_progress_flathub_retry, attempt, REMOTE_ADD_ATTEMPTS),
            )
            // A remote-add that hangs (an IPv6 route that connects and then sends nothing) is tried
            // again like one that failed, not the end of setup.
            val result = try {
                run(FlatpakCommands.addFlathub, reporter, REMOTE_ADD_TIMEOUT_SECONDS)
            } catch (e: IOException) {
                if (attempt == REMOTE_ADD_ATTEMPTS) throw e
                reporter.log(e.message ?: "remote-add failed")
                run(FlatpakCommands.deleteFlathub, reporter)
                Thread.sleep(RETRY_DELAY_MS * attempt)
                continue
            }
            if (result.exitCode == 0 && key.isFile) {
                // The remote is listed, not only written: the repository can be read.
                val remotes = run(FlatpakCommands.listRemotes, reporter)
                if (remotes.exitCode == 0 && remotes.output.lines().any { it.trim() == "flathub" }) break
                reporter.log("Flathub was added but is not listed")
            }
            if (result.exitCode != 0 || !key.isFile) reporter.log("Flathub was not added with its signing key (exit ${result.exitCode})")
            run(FlatpakCommands.deleteFlathub, reporter)
            if (attempt == REMOTE_ADD_ATTEMPTS) {
                throw IOException(context.getString(R.string.setup_error_flathub, lastLine(result)))
            }
            Thread.sleep(RETRY_DELAY_MS * attempt)
        }
    }

    /** Files Flatdroid generates outside the rootfs: the /etc files for Flatpak roots. */
    private fun configFiles() {
        launcherFiles.write()
        val missing = launcherFiles.missing()
        if (missing.isNotEmpty()) throw IOException(context.getString(R.string.setup_error_missing, missing.joinToString(" ")))
    }

    /** The settings the user chose before setup (Settings applies later changes itself). */
    private fun applySettings(reporter: SetupReporter) {
        val settings = SetupController.settings(context).load() ?: throw IOException(context.getString(R.string.setup_error_no_settings))
        for (command in settings.commands()) {
            val result = run(command, reporter, UserSettings.APPLY_TIMEOUT_SECONDS)
            if (result.exitCode != 0) throw IOException(lastLine(result).ifEmpty { "exit ${result.exitCode}" })
        }
    }

    private fun run(
        command: List<String>,
        reporter: SetupReporter,
        timeoutSeconds: Long = 60,
        extraBinds: List<Pair<String, String>> = emptyList(),
        onLine: (String) -> Unit = {},
    ): ProcessResult {
        reporter.log("$ ${command.joinToString(" ")}")
        val result = env.run(command, timeoutSeconds, extraBinds = extraBinds) { line ->
            reporter.log(line)
            onLine(line)
        }
        if (result.timedOut) throw IOException(context.getString(R.string.setup_error_timeout, command.joinToString(" ")))
        return result
    }

    private fun lastLine(result: ProcessResult) = result.output.lines().lastOrNull { it.isNotBlank() } ?: ""

    private fun mib(bytes: Long) = "%.1f".format(bytes / 1048576.0)

    companion object {
        /**
         * labwc and wlr-randr are the Wayland session: the compositor and what sets the output's
         * size (Flatdroid's viewer takes labwc's frames itself); X11 apps run on its Xwayland, whose
         * GLX needs Mesa's DRI driver links (mesa-dri-gallium, 136 KiB; an Alpine set up earlier
         * gets them at its next update, as the X11 group had them). Xvnc and Openbox (Standalone X
         * server), a terminal app's foot and wayvnc (for an external viewer) are added at first use
         * ([PackageGroup]). labwc and Openbox need a font: without one their title bars
         * collapse to a few pixels. ostree repairs the Flatpak repository after
         * an interrupted removal (FlatpakTaskService). dbus and xdg-dbus-proxy give apps their session bus
         * (SessionBus); PipeWire, WirePlumber, the portal and GStreamer's PipeWire elements carry
         * the camera (gst-plugins-good to split its JPEG frames), and pipewire-tools tells when an app uses it.
         * The cursor theme ([CURSORS]) comes with the terminal and the first Alpine program.
         *
         * Installed under [SETUP_VIRTUAL]. A package can leave this list freely: an Alpine set up
         * earlier drops it at its next update, unless a group or a package of the user's needs it.
         */
        val PACKAGES = listOf(
            "flatpak", "ostree", "labwc", "wlr-randr", "font-cantarell", "pulseaudio", "ca-certificates",
            "dbus", "xdg-dbus-proxy", "pipewire", "wireplumber", "xdg-desktop-portal", "gst-plugin-pipewire", "gstreamer-tools", "gst-plugins-good",
            "pipewire-tools", "mesa-dri-gallium",
        )

        /**
         * apk's virtual package that holds [PACKAGES] in Alpine's world, as each group has its own
         * ([PackageGroup.virtualName]): what the world names itself is then the user's.
         */
        const val SETUP_VIRTUAL = ".flatdroid-setup"

        /**
         * A cursor theme for Alpine programs, the Alpine shell and terminal apps' foot (Flatpaks have
         * their runtime's): without one, programs that draw their own pointer show none. Alpine's
         * smallest (0.3 MB to download, no dependencies). Added with the terminal ([PackageGroup.TERMINAL])
         * and with the first Alpine program, under [CURSORS_VIRTUAL], so it stays Flatdroid's.
         */
        const val CURSORS = "capitaine-cursors"
        const val CURSORS_VIRTUAL = ".flatdroid-cursors"
        /** What [CURSORS] leaves in the rootfs (relative to it): its theme. */
        const val CURSORS_THEME_DIR = "usr/share/icons/capitaine-cursors-dark"

        /**
         * What setup added by name before it had [SETUP_VIRTUAL] (Flatdroid 1.0.0 and earlier, and
         * builds of 1.1.0). Closed: nothing is added by name any more. Flatdroid's in an Alpine still
         * like that ([isNamed]), until its next update moves it over ([updateCommands]).
         */
        private val NAMED_PACKAGES = setOf(
            "flatpak", "ostree", "tigervnc", "openbox", "labwc", "wayvnc", "wlr-randr", "font-cantarell", "pulseaudio", "ca-certificates",
            "dbus", "xdg-dbus-proxy", "pipewire", "wireplumber", "xdg-desktop-portal", "gst-plugin-pipewire", "gstreamer-tools",
            "gst-plugins-good", "pipewire-tools", "mesa-dri-gallium", CURSORS,
        )

        /** Whether [world] is an Alpine's whose setup packages are there by name: every version's had flatpak, which one apk command then takes out with the rest. */
        private fun isNamed(world: Set<String>) = "flatpak" in world

        /**
         * Flatdroid's own packages in an Alpine with [world]: setup's, the virtual packages, and what
         * earlier versions added by name. A group's package the user also added by name is the user's.
         */
        fun ownPackages(world: Set<String>): Set<String> =
            PACKAGES.toSet() + SETUP_VIRTUAL + CURSORS_VIRTUAL + PackageGroup.entries.map { it.virtualName } + (if (isNamed(world)) NAMED_PACKAGES else emptySet())

        /** apk's arguments that put [packages] under [virtual], in place of what it held. */
        fun addArgs(virtual: String, packages: List<String>): List<String> = listOf("add", "--virtual", virtual) + packages

        /** What the packages must have left in the rootfs (relative to it): the programs setup's later steps and every launch run. */
        val PACKAGE_FILES = listOf(
            "usr/bin/flatpak", "usr/bin/ostree", "usr/bin/labwc", "usr/bin/wlr-randr",
            "usr/bin/pulseaudio", "usr/bin/dbus-daemon", "usr/bin/xdg-dbus-proxy", "usr/bin/pipewire", "usr/bin/wireplumber",
            "usr/bin/gst-launch-1.0", "usr/bin/pw-cli",
        )

        /**
         * The apk commands' arguments that bring the Alpine at [rootfs] to what this version of
         * Flatdroid wants: each virtual package that doesn't hold its packages yet (setup's, and those
         * of the groups there), then, in an Alpine that has them by name ([isNamed]), those names taken
         * out of its world. Nothing is uninstalled by that, as a virtual package holds each of them.
         * Setup's comes after the groups', so a package that moved from setup to a group stays installed.
         */
        fun updateCommands(rootfs: File, androidMonospace: Boolean): List<List<String>> {
            val world = AlpinePrograms.worldOf(rootfs)
            val wanted = LinkedHashMap<String, List<String>>()
            for (group in PackageGroup.entries) if (group.addedIn(rootfs)) wanted[group.virtualName] = group.packages(androidMonospace)
            if (isNamed(world) && CURSORS in world) wanted[CURSORS_VIRTUAL] = listOf(CURSORS)
            wanted[SETUP_VIRTUAL] = PACKAGES
            val held = AlpinePrograms.dependsOf(rootfs, wanted.keys)
            val adds = wanted.filter { (virtual, packages) -> virtual !in world || held[virtual] != packages.toSet() }.map { (virtual, packages) -> addArgs(virtual, packages) }
            val all = wanted.values.flatten().toSet()
            val names = if (isNamed(world)) NAMED_PACKAGES.filter { it in world && it in all } else emptyList()
            return if (names.isEmpty()) adds else adds.plusElement(listOf("del") + names)
        }

        /** Where apk's package cache is bound: a directory in Flatdroid's cache, deleted afterwards. */
        const val APK_CACHE = "/var/cache/apk"

        /** An apk command with [args], its cache at [APK_CACHE], without progress bars. */
        fun apkCommand(args: List<String>) = listOf("/sbin/apk") + args + listOf("--no-progress", "--cache-dir", APK_CACHE)
        /**
         * Free space setup needs: the minirootfs, and the package cache plus installed packages, both
         * there at once until the cache is deleted (Alpine 3.24: about 130 MiB downloaded, 370 MiB
         * installed, on either architecture). A whole setup peaked at 531 MiB more in use (about
         * 404 MiB once done), so the check leaves a little over that.
         */
        private const val ROOTFS_BYTES = 20L shl 20
        private const val PACKAGES_BYTES = 520L shl 20
        private const val REMOTE_ADD_ATTEMPTS = 3
        /** Per attempt: remote-add takes under a second when the network answers. */
        private const val REMOTE_ADD_TIMEOUT_SECONDS = 2 * 60L
        private const val RETRY_DELAY_MS = 2_000L
    }
}
