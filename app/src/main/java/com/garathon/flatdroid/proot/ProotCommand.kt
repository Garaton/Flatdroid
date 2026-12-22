package com.garathon.flatdroid.proot

import com.garathon.flatdroid.util.ENV_NAME
import com.garathon.flatdroid.util.io.Confined
import java.io.File
/** Host paths proot needs. All must be absolute. */
data class ProotPaths(
    /** nativeLibraryDir/libproot.so */
    val proot: String,
    /** nativeLibraryDir/libproot-loader.so */
    val loader: String,
    /** Private directory for proot's temporary files. */
    val tmpDir: String,
    /** The Alpine rootfs. */
    val rootfs: String,
    /** nativeLibraryDir/libfdsec.so ([Fdsec]). */
    val fdsec: String,
    /** nativeLibraryDir/libfdshm.so ([Fdshm]). */
    val fdshm: String,
    /** nativeLibraryDir/libfdv4l2.so ([Fdv4l2]). */
    val fdv4l2: String,
    /** nativeLibraryDir/libfduevent.so ([Fdv4l2.UEVENT_LIBRARY]). */
    val fduevent: String,
    /** nativeLibraryDir/libfdstatx.so ([Fdstatx]), preloaded into Alpine's commands; null where the kernel doesn't need it. */
    val fdstatx: String? = null,
    /** link2symlink's backing files, where Flatpak's hard links end up; null for the rootfs's `.l2s`. An Alpine program has its own. */
    private val ownL2sDir: String? = null,
) {
    /** link2symlink's backing files. */
    val l2sDir: String get() = ownL2sDir ?: "$rootfs/.l2s"

    /** The same with [dir] as link2symlink's store. */
    fun withL2sDir(dir: String) = copy(ownL2sDir = dir)

    init {
        for (path in listOfNotNull(proot, loader, tmpDir, rootfs, fdsec, fdshm, fdv4l2, fduevent, fdstatx, ownL2sDir)) {
            require(path.startsWith("/") && ':' !in path) { "Unusable path: $path" }
        }
    }
}

/**
 * Host files and directories bound into the Alpine root. All live outside the rootfs, so nothing
 * running in Alpine can swap one for a symlink that a later proot would then bind.
 */
data class AlpineBinds(
    /** Generated resolv.conf. */
    val resolvConf: String,
    /** Generated hosts. */
    val hosts: String,
    /** Private directory for the guest's /tmp. */
    val tmp: String,
    /** Private directory for the guest's /dev/shm (Android has none). */
    val shm: String,
    /** An empty directory, bound over /sys/fs/selinux so guest tools see SELinux as absent. */
    val emptyDir: String,
    /** Stand-ins for /proc entries the app can't read: guest path to host file. */
    val fakeProc: Map<String, String> = emptyMap(),
    /** Host /dev entries bound at the same path (see [DevNodes]); the rest of /dev isn't there. */
    val dev: List<String> = emptyList(),
    /** Further binds, host path to guest path. */
    val extra: List<Pair<String, String>> = emptyList(),
) {
    init {
        val hostPaths = listOf(resolvConf, hosts, tmp, shm, emptyDir) + fakeProc.values + extra.map { it.first }
        // proot splits --bind=host:guest at the colon.
        for (path in hostPaths) require(path.startsWith("/") && ':' !in path) { "Unusable host path: $path" }
        for (path in fakeProc.keys + extra.map { it.second }) {
            require(path.startsWith("/") && ':' !in path) { "Unusable guest path: $path" }
        }
        require(dev.all(DevNodes::isAllowed)) { "Unusable /dev path: $dev" }
    }

    companion object {
        /**
         * Guest /dev entries and the /proc/self/fd paths that stand in for them: bound in Alpine and
         * over a whole /dev, links in an app's own /dev otherwise ([com.garathon.flatdroid.launcher.RootLayout]).
         */
        val FD_LINKS = linkedMapOf(
            "/dev/fd" to "/proc/self/fd",
            "/dev/stdin" to "/proc/self/fd/0",
            "/dev/stdout" to "/proc/self/fd/1",
            "/dev/stderr" to "/proc/self/fd/2",
        )
    }
}

/** Host paths bound into a Flatpak's own root. All absolute, without colons. */
data class FlatpakBinds(
    /** The app's root directory (its layout and /.flatpak-info). */
    val root: String,
    /** Runtime `files`, bound to /usr; its `etc` is bound to /etc unless [etcFiles] says otherwise. */
    val runtimeFiles: String,
    /** App `files`, bound to /app. */
    val appFiles: String,
    /** The folder bound to /etc instead of the runtime's `etc` (an Alpine program's: Alpine's own); null for the runtime's. */
    val etcFiles: String? = null,
    /** Generated files over the runtime's: path in /etc (`fltk/fltk.org/fltk.prefs`) to host file. */
    val etc: Map<String, String>,
    /** Installed extensions: host directory to guest path (under /usr or /app). */
    val extensions: List<Pair<String, String>> = emptyList(),
    /** Private /tmp and /dev/shm. */
    val tmp: String,
    val shm: String,
    /** Xvnc's socket directory ([GuestPaths.X11_DIR]; null in a Wayland session) and PulseAudio's ([GuestPaths.PULSE_DIR]; null without sound). */
    val x11Sockets: String?,
    val pulseSockets: String?,
    /** The Wayland compositor's socket directory ([GuestPaths.WAYLAND_DIR]); null when the session is X11. */
    val waylandSockets: String? = null,
    /** [GuestPaths.HOME], then the app's own private directories over parts of it: host to guest path. */
    val home: String,
    val appDirs: List<Pair<String, String>> = emptyList(),
    /** Single files of the app's own, bound like [appDirs] (host to guest path). */
    val privateFiles: List<Pair<String, String>> = emptyList(),
    /** Host /dev entries bound at the same path (see [DevNodes]), unless [wholeDev]. */
    val dev: List<String> = emptyList(),
    /** The host's whole /dev instead, Binder included: only by the app's own setting. */
    val wholeDev: Boolean = false,
    /** Only these host /sys paths (bound at the same path) instead of the whole of /sys; null for all of it. */
    val sys: List<String>? = null,
    /** /proc entries (`/proc/<pid>`) hidden behind [emptyDir]: the helpers' processes. */
    val hiddenProc: List<String> = emptyList(),
    /** An empty directory, bound over each of [hiddenProc]. */
    val emptyDir: String? = null,
    /** Stand-ins for /proc entries Android doesn't let apps read: guest path to host file (see [AlpineBinds.fakeProc]). */
    val fakeProc: Map<String, String> = emptyMap(),
    /** Further binds, last: host to guest path (e.g. a swapped-in Electron over its app directory). */
    val extra: List<Pair<String, String>> = emptyList(),
    /**
     * Cameras in device mode ([Fdv4l2]): each camera's video and media device and control pipe,
     * the cameras list, and their `/sys` and udev entries, host to guest path; with any, the
     * library is bound beside fdsec. Empty for none.
     */
    val cameraBinds: List<Pair<String, String>> = emptyList(),
    /** Without cameras, the device event socket's stand-in bound beside fdsec ([Fdv4l2.UEVENT_LIBRARY]). */
    val eventSocket: Boolean = false,
) {
    init {
        val hosts = listOfNotNull(root, runtimeFiles, appFiles, etcFiles, tmp, shm, x11Sockets, pulseSockets, waylandSockets, home, emptyDir) +
            etc.values + extensions.map { it.first } + appDirs.map { it.first } + privateFiles.map { it.first } + extra.map { it.first } + fakeProc.values +
            cameraBinds.map { it.first }
        for (path in hosts) require(path.startsWith("/") && ':' !in path) { "Unusable host path: $path" }
        val guests = extensions.map { it.second } + appDirs.map { it.second } + privateFiles.map { it.second } + extra.map { it.second }
        for (path in guests) require(path.startsWith("/") && ':' !in path) { "Unusable guest path: $path" }
        for (name in etc.keys) require(':' !in name && name.split('/').all { it.isNotEmpty() && it != "." && it != ".." }) { "Unusable /etc name: $name" }
        require(dev.all(DevNodes::isAllowed)) { "Unusable /dev path: $dev" }
        require(sys.orEmpty().all { it.startsWith("/sys/") && ':' !in it && ".." !in it.split('/') }) { "Unusable /sys path: $sys" }
        require(hiddenProc.all { HIDDEN_PROC.matches(it) }) { "Unusable /proc path: $hiddenProc" }
        require(hiddenProc.isEmpty() || emptyDir != null) { "Hidden /proc entries need an empty directory" }
        require(fakeProc.keys.all { it.startsWith("/proc/") && ':' !in it && ".." !in it.split('/') }) { "Unusable /proc path: ${fakeProc.keys}" }
        require(cameraBinds.all { CAMERA_GUEST.matches(it.second) }) { "Unusable camera path: $cameraBinds" }
        require(cameraBinds.isEmpty() || cameraBinds.any { it.second == Fdv4l2.CAMERAS_PATH }) { "Camera devices need their list" }
    }

    /** The host folder bound to /etc. */
    fun etc(): String = etcFiles ?: "$runtimeFiles/etc"
}

private val HIDDEN_PROC = Regex("/proc/[0-9]+")
/** Where device mode may bind: its devices, its list and control pipes, its `/sys` and udev entries. */
private val CAMERA_GUEST = Regex(
    "/dev/(video|media)[0-9]+|/\\.flatdroid/(cameras|video[0-9]+\\.format)|/sys/devices/flatdroid|/sys/class|/sys/class-android|" +
        "/sys/bus/media|/sys/dev/char/[0-9]+:[0-9]+|/run/udev",
)

/**
 * The host path behind [guest] in the app's root, among the home and the binds over and beside it
 * ([FlatpakBinds.home], [FlatpakBinds.appDirs], [FlatpakBinds.privateFiles], [FlatpakBinds.extra]):
 * the last bind at the longest matching path wins, as in proot. Resolved, and null unless it stays
 * inside that bind: the app's links are host links here, and could lead to any file Flatdroid can
 * read. Null elsewhere too (the runtime, the app, /tmp) and for paths that aren't absolute or have
 * `.` or `..` in them. Open the result with [Confined.openRegular] to keep a link swapped in later out.
 */
fun FlatpakBinds.hostOf(guest: String): String? {
    if (!guest.startsWith("/") || guest.split('/').any { it == "." || it == ".." }) return null
    val path = guest.trimEnd('/').ifEmpty { "/" }
    val mounts = listOf(home to GuestPaths.HOME) + appDirs + privateFiles + extra
    var best: Pair<String, String>? = null
    for ((host, at) in mounts) {
        val mount = at.trimEnd('/')
        if (path != mount && !path.startsWith("$mount/")) continue
        if (best == null || mount.length >= best.second.trimEnd('/').length) best = host to mount
    }
    val (host, mount) = best ?: return null
    return Confined.resolve(File(host.trimEnd('/') + path.removePrefix(mount)), File(host))?.path
}

/** A complete process description: argv and the whole environment (nothing is inherited). */
data class ProotInvocation(val argv: List<String>, val env: Map<String, String>)

/**
 * The one place proot invocations are built: always an argument list, never a shell string.
 * The environment is complete, since the process starts from a cleared one.
 */
object ProotCommand {
    val GUEST_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    /** `apply_extra` runs as Flatpak runs it: no network. */
    val APPLY_EXTRA_FILTER = Fdsec.Filter(extraSyscalls = true, noInternet = true)
    const val FLATPAK_HOST_RESOLV_CONF = "/run/host/monitor/resolv.conf"

    /**
     * Runs [command] (absolute guest path first) in the Alpine rootfs as fake root. Only the
     * rootfs and [binds] are visible; nothing from shared storage. The display helpers need fake
     * root too: Xvnc runs xkbcomp only after setgid()/setuid(), which Android refuses to an app
     * unless proot fakes them. [ids] ("uid:gid") are the IDs proot reports; the helpers get the
     * app's own, so a client in another proot and the helpers that answer it agree on who it is
     * (D-Bus's EXTERNAL authentication compares them), and proot still answers setgid()/setuid().
     *
     * [command] runs behind [filter] ([Fdsec], bound at [Fdsec.ALPINE_PATH] either way, so a
     * helper script can put a stricter one in front of its own commands). Null runs it without:
     * only for the Alpine shell and setup's command field, when the shell's developer setting
     * says so. With [tty], fdsec gives the command that terminal ([Fdsec.wrap], or
     * [Fdsec.terminalOnly] without a filter). [environment] is added to the guest's own.
     */
    fun alpine(
        paths: ProotPaths,
        binds: AlpineBinds,
        command: List<String>,
        cwd: String = "/root",
        ids: String = "0:0",
        filter: Fdsec.Filter? = Fdsec.Filter(),
        tty: String? = null,
        environment: Map<String, String> = emptyMap(),
    ): ProotInvocation {
        require(environment.keys.all { ENV_NAME.matches(it) }) { "Bad variable name in $environment" }
        require(command.isNotEmpty() && command[0].startsWith("/")) {
            "Guest command must start with an absolute path: $command"
        }
        val argv = mutableListOf(
            paths.proot,
            "--kill-on-exit",
            "--link2symlink",
            "--sysvipc",
            "-L",
            "--change-id=$ids",
            "--rootfs=${paths.rootfs}",
            "--cwd=$cwd",
        )
        for (path in binds.dev) argv += "--bind=$path"
        argv += listOf("--bind=/proc", "--bind=/sys", "--bind=/dev/urandom:/dev/random")
        for ((guest, host) in AlpineBinds.FD_LINKS) argv += "--bind=$host:$guest"
        argv += "--bind=${binds.shm}:/dev/shm"
        argv += "--bind=${binds.tmp}:/tmp"
        argv += "--bind=${binds.resolvConf}:/etc/resolv.conf"
        // Where a Flatpak host has it. Runtimes ship etc/resolv.conf as a link to this path, and
        // Flatpak replaces that link while deploying only if it sees it: proot answers a
        // faccessat2(AT_SYMLINK_NOFOLLOW) about a link through its target, so a dangling link
        // looks missing, and the deploy fails with "File exists" (KDE runtimes).
        argv += "--bind=${binds.resolvConf}:$FLATPAK_HOST_RESOLV_CONF"
        argv += "--bind=${binds.hosts}:/etc/hosts"
        argv += "--bind=${binds.emptyDir}:/sys/fs/selinux"
        for ((guest, host) in binds.fakeProc) argv += "--bind=$host:$guest"
        for ((host, guest) in binds.extra) argv += "--bind=$host:$guest"
        argv += "--bind=${paths.fdshm}:${Fdshm.ALPINE_PATH}"
        paths.fdstatx?.let { argv += "--bind=$it:${Fdstatx.ALPINE_PATH}" }
        argv += "--bind=${paths.fdsec}:${Fdsec.ALPINE_PATH}"
        // Set inside the root: in proot's own environment Android's loader would look for it too.
        val guestCommand = if (paths.fdstatx != null) Fdstatx.preloaded(command) else command
        argv += when {
            filter != null -> Fdsec.wrap(Fdsec.ALPINE_PATH, filter, guestCommand, tty)
            tty != null -> Fdsec.terminalOnly(Fdsec.ALPINE_PATH, guestCommand, tty)
            else -> guestCommand
        }

        val env = linkedMapOf(
            "PROOT_LOADER" to paths.loader,
            "PROOT_TMP_DIR" to paths.tmpDir,
            "PROOT_L2S_DIR" to paths.l2sDir,
            "PATH" to GUEST_PATH,
            "HOME" to "/root",
            "LANG" to "C.UTF-8",
            "FLATPAK_BWRAP" to GuestPaths.BWRAP_STAND_IN,
        )
        env.putAll(environment)
        return ProotInvocation(argv, env)
    }

    /**
     * Runs a deployment's `/app/bin/apply_extra` as Flatpak would through bwrap: [runtimeFiles]
     * (null for none) on /usr, [appFiles] on /app, its `extra` directory (where Flatpak put the
     * downloaded files) the working directory and the only place meant to change. [root] holds the
     * mount points and the /usr links; no Alpine, no home, no network configuration, and no
     * Internet sockets ([Fdsec]): Flatpak gives the script no network either.
     */
    fun applyExtra(paths: ProotPaths, root: String, runtimeFiles: String?, appFiles: String, tmp: String): ProotInvocation {
        val argv = mutableListOf(
            paths.proot,
            "--kill-on-exit",
            "--link2symlink",
            "-L",
            "--rootfs=$root",
            "--cwd=/app/extra",
            "--bind=${paths.l2sDir}",
        )
        if (runtimeFiles != null) argv += "--bind=$runtimeFiles:/usr"
        argv += listOf("--bind=$appFiles:/app", "--bind=$tmp:/tmp")
        for (dev in listOf("/dev/null", "/dev/zero", "/dev/urandom")) argv += "--bind=$dev"
        argv += "--bind=${paths.fdsec}:${Fdsec.APP_PATH}"
        // Started directly, with its environment from proot's: without a runtime there's no /usr/bin/env.
        argv += Fdsec.wrap(Fdsec.APP_PATH, APPLY_EXTRA_FILTER, listOf("/app/bin/apply_extra"))
        val env = linkedMapOf(
            "PROOT_LOADER" to paths.loader,
            "PROOT_TMP_DIR" to paths.tmpDir,
            "PROOT_L2S_DIR" to paths.l2sDir,
            "PATH" to "/app/bin:/usr/bin",
            "HOME" to "/tmp",
            "LANG" to "C.UTF-8",
            // The runtime on /usr is writable here: a script's Python would write byte code into it.
            "PYTHONDONTWRITEBYTECODE" to "1",
        )
        return ProotInvocation(argv, env)
    }

    /**
     * Runs a Flatpak in its own root: runtime on /usr, app on /app, as the Android user (no
     * --change-id). The guest starts `fdsec … -- /usr/bin/env <environment> <command>`: the
     * filter ([Fdsec], [filter]) comes first, since the runtime binds are writable and anything
     * later in the root could have been changed by an app. The environment goes through `env`
     * rather than proot's own, which carries only proot's settings.
     *
     * Without --kill-on-exit: like Flatpak, the app runs until its last process exits, so apps
     * that restart themselves (Electron's app.relaunch(), editors that go into the background) keep
     * running. proot then exits with the last process's status.
     */
    fun flatpak(
        paths: ProotPaths,
        binds: FlatpakBinds,
        environment: Map<String, String>,
        command: List<String>,
        filter: Fdsec.Filter,
        /** A terminal app's terminal ([Fdsec.wrap]). */
        tty: String? = null,
        /** Where the command starts: the home, as Flatpak starts apps (file dialogs then open there). */
        cwd: String = GuestPaths.HOME,
    ): ProotInvocation {
        require(command.isNotEmpty() && command[0].startsWith("/")) {
            "Guest command must start with an absolute path: $command"
        }
        require(command[0].none { it == '=' }) { "The command would be read as a variable: ${command[0]}" }
        require(environment.keys.all { ENV_NAME.matches(it) }) { "Bad variable name in $environment" }
        val argv = mutableListOf(
            paths.proot,
            "--sysvipc",
            "--link2symlink",
            "-L",
            "--rootfs=${binds.root}",
            "--cwd=$cwd",
            // Flatpak's hard links are symlinks into .l2s, at its host path.
            "--bind=${paths.l2sDir}",
            "--bind=${binds.runtimeFiles}:/usr",
            "--bind=${binds.appFiles}:/app",
            "--bind=${binds.etc()}:/etc",
        )
        for ((name, host) in binds.etc) argv += "--bind=$host:/etc/$name"
        for ((host, guest) in binds.extensions) argv += "--bind=$host:$guest"
        if (binds.wholeDev) argv += "--bind=/dev" else for (path in binds.dev) argv += "--bind=$path"
        argv += "--bind=/proc"
        for (path in binds.hiddenProc) argv += "--bind=${binds.emptyDir}:$path"
        for ((guest, host) in binds.fakeProc) argv += "--bind=$host:$guest"
        if (binds.sys == null) argv += "--bind=/sys" else for (path in binds.sys) argv += "--bind=$path"
        // Links in the root's own /dev otherwise.
        if (binds.wholeDev) for ((guest, host) in AlpineBinds.FD_LINKS) argv += "--bind=$host:$guest"
        argv += "--bind=${binds.shm}:/dev/shm"
        argv += "--bind=${binds.tmp}:/tmp"
        binds.x11Sockets?.let { argv += "--bind=$it:${GuestPaths.X11_DIR}" }
        binds.pulseSockets?.let { argv += "--bind=$it:${GuestPaths.PULSE_DIR}" }
        binds.waylandSockets?.let { argv += "--bind=$it:${GuestPaths.WAYLAND_DIR}" }
        argv += "--bind=${binds.home}:${GuestPaths.HOME}"
        for ((host, guest) in binds.appDirs) argv += "--bind=$host:$guest"
        for ((host, guest) in binds.privateFiles) argv += "--bind=$host:$guest"
        for ((host, guest) in binds.extra) argv += "--bind=$host:$guest"
        for ((host, guest) in binds.cameraBinds) argv += "--bind=$host:$guest"
        if (binds.cameraBinds.isNotEmpty()) {
            argv += "--bind=${paths.fdv4l2}:${Fdv4l2.APP_PATH}"
        } else if (binds.eventSocket) {
            argv += "--bind=${paths.fduevent}:${Fdv4l2.UEVENT_APP_PATH}"
        }
        argv += "--bind=${paths.fdsec}:${Fdsec.APP_PATH}"
        argv += Fdsec.wrap(Fdsec.APP_PATH, filter, listOf("/usr/bin/env") + environment.map { (key, value) -> "$key=$value" } + command, tty)

        val env = linkedMapOf(
            "PROOT_LOADER" to paths.loader,
            "PROOT_TMP_DIR" to paths.tmpDir,
            "PROOT_L2S_DIR" to paths.l2sDir,
        )
        return ProotInvocation(argv, env)
    }
}
