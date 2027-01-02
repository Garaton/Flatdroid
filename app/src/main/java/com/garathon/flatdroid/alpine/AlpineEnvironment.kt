package com.garathon.flatdroid.alpine

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.system.ErrnoException
import android.system.Os
import com.garathon.flatdroid.alpine.dns.NetworkDns
import com.garathon.flatdroid.alpine.dns.ResolvConfRefresher
import com.garathon.flatdroid.alpine.programs.AlpineChanges
import com.garathon.flatdroid.alpine.programs.AlpinePrograms
import com.garathon.flatdroid.alpine.programs.AlpineRoot
import com.garathon.flatdroid.proot.AlpineBinds
import com.garathon.flatdroid.proot.DevNodes
import com.garathon.flatdroid.proot.Fdsec
import com.garathon.flatdroid.proot.Fdshm
import com.garathon.flatdroid.proot.Fdstatx
import com.garathon.flatdroid.proot.Fdv4l2
import com.garathon.flatdroid.proot.GuestPaths
import com.garathon.flatdroid.proot.ProcessResult
import com.garathon.flatdroid.proot.processes.ProcessStopper
import com.garathon.flatdroid.proot.ProotProcess
import com.garathon.flatdroid.proot.ProotCommand
import com.garathon.flatdroid.proot.ProotPaths
import com.garathon.flatdroid.proot.ProotRunner
import com.garathon.flatdroid.setup.rootfs.AndroidTarFs
import com.garathon.flatdroid.setup.rootfs.deleteTree
import com.garathon.flatdroid.storage.AppData
import com.garathon.flatdroid.setup.rootfs.RootfsInstaller
import com.garathon.flatdroid.util.io.writeTextAtomically
import com.garathon.flatdroid.util.io.readTextUpTo
import java.io.File
import java.io.FileInputStream

/**
 * The Alpine rootfs and everything around it: where its files live, the files generated for it,
 * and running commands in it.
 *
 * Persistent: `files/alpine/rootfs` and `files/alpine/generated` (config bound into the guest).
 * Temporary, in the work folder ([AppData.workDir]): the guest's /tmp and /dev/shm and proot's own
 * temporary files, which a running command or app can't do without. In cache: the rootfs and
 * package downloads and extra data, which a task or setup that loses them can run again.
 */
class AlpineEnvironment private constructor(private val context: Context) {
    // Fully resolved paths only. Android hands out /data/user/0/<package>, which on some devices
    // resolves elsewhere; link2symlink writes PROOT_L2S_DIR into every link it creates, and proot
    // maps a link target back into the guest only when it starts with the rootfs's resolved path.
    // With the unresolved prefix, every hard link in Alpine dangled (gpg couldn't lock its keyring).
    private val filesDir = context.filesDir.canonicalFile

    /** For files Android may delete at any time, even while in use. */
    val cacheDir: File = context.cacheDir.canonicalFile
    /** For temporary files a task or session uses ([AppData.workDir]). */
    val workDir: File = AppData.workDir(context)
    private val alpineDir = File(filesDir, "alpine")
    private val generatedDir = File(alpineDir, "generated")
    private val tmpAlpine = File(workDir, "alpine")
    /** proot's own temporary files. */
    private val prootTmp = File(workDir, "proot-tmp")
    /** apk's downloads during setup and Alpine's updates, deleted once installed (in cache: a lost download is made again). */
    val apkCacheDir = File(cacheDir, "apk-cache")
    /** Where extra data is unpacked (`flatpak.tasks.ExtraData`); in cache, since a task that loses it runs again. */
    val extraDataDir = File(cacheDir, "extra-data")
    private val libDir = File(context.applicationInfo.nativeLibraryDir).canonicalFile

    val installer = RootfsInstaller(alpineDir, cacheDir, AndroidTarFs)

    /** Alpine/Flathub architecture of the installed native libraries (lib/arm64 or lib/x86_64). */
    val arch: String = ARCH_BY_LIB_DIR[libDir.name] ?: error("Unsupported ABI directory: $libDir")

    fun isInstalled(): Boolean = installer.installedVersion() != null

    /** Everything temporary that belongs to Alpine: guest /tmp and /dev/shm, proot's files, downloads. */
    fun temporaryFiles(): List<File> =
        listOf(tmpAlpine, prootTmp, apkCacheDir, extraDataDir) +
            (cacheDir.listFiles { f -> f.name.startsWith("alpine-minirootfs-") }?.toList() ?: emptyList())

    /**
     * What no command or app of a new run of Flatdroid's process can be using yet, and Android can't
     * reclaim: the guest's /tmp and /dev/shm, proot's files, and the last session's roots, private /tmp and sockets.
     */
    fun leftoverFiles(): List<File> =
        listOf(tmpAlpine, prootTmp, AppData.rootsDir(context), AppData.appTmpDir(context), AppData.sessionDir(context))

    /**
     * Nothing runs in Alpine while it has changes the user hasn't answered ([AlpineChanges]),
     * including those of a program whose session an ended run left, compared first.
     */
    fun requireAlpineUnchanged() {
        checkLeftoverAlpine()
        AlpineChanges.requireUnchanged(context)
    }

    /** [AlpineChanges.checkLeftover] on this Alpine. */
    fun checkLeftoverAlpine() {
        if (!isInstalled()) return
        val rootfs = installer.rootfs
        AlpineChanges.checkLeftover(context, rootfs, File(paths().l2sDir)) { AlpinePrograms.of(rootfs).installedChecksums() }
    }

    /**
     * Runs [command] in Alpine as fake root. Generated files are refreshed first, since the
     * network (and so its DNS servers) may have changed since the last run. Cancelled or timed
     * out, it gets [interruptGraceMillis] to end on SIGINT; the default is long, since most
     * commands change Alpine or Flatpak's files (see ProcessStopper). [pausedMillis] and
     * [onStarted] are [ProotRunner.run]'s.
     */
    fun run(
        command: List<String>,
        timeoutSeconds: Long = 60,
        stdin: ByteArray? = null,
        extraBinds: List<Pair<String, String>> = emptyList(),
        interruptGraceMillis: Long = ProcessStopper.LENIENT_GRACE_MS,
        pausedMillis: () -> Long = { 0L },
        onStarted: (ProotProcess) -> Unit = {},
        onLine: (String) -> Unit = {},
    ): ProcessResult {
        check(isInstalled()) { "The Alpine rootfs is not installed" }
        requireAlpineUnchanged()
        val invocation = ProotCommand.alpine(paths(), prepareBinds(extraBinds), command)
        return ProotRunner.run(
            invocation, alpineDir, timeoutSeconds, stdin, interruptGraceMillis = interruptGraceMillis,
            pausedMillis = pausedMillis, onStarted = onStarted, onLine = onLine,
        )
    }

    /**
     * Starts [command] in Alpine as fake root and returns at once; the caller stops it. Used for
     * the Alpine shell, setup's command field and the long-running display and audio helpers.
     * [filter] is [Fdsec]'s; only the shell and the command field may pass null (the shell's
     * developer setting), every other start keeps a filter.
     */
    fun start(
        command: List<String>,
        extraBinds: List<Pair<String, String>> = emptyList(),
        /** As the app's own user IDs instead of root ([ProotCommand.alpine]'s ids). */
        asAppUser: Boolean = false,
        filter: Fdsec.Filter? = Fdsec.Filter(),
        /** A terminal for the command ([ProotCommand.alpine]). */
        tty: String? = null,
        environment: Map<String, String> = emptyMap(),
        onLine: (String) -> Unit = {},
    ): ProotProcess {
        check(isInstalled()) { "The Alpine rootfs is not installed" }
        requireAlpineUnchanged()
        val uid = Os.getuid()
        val gid = Os.getgid()
        val ids = if (asAppUser) "$uid:$gid" else "0:0"
        val binds = if (!asAppUser) extraBinds else extraBinds + listOf(
            write("passwd", GuestFiles.passwdWith(rootfsFile("etc/passwd"), uid, gid)).path to "/etc/passwd",
            write("group", GuestFiles.groupWith(rootfsFile("etc/group"), gid)).path to "/etc/group",
        )
        val invocation = ProotCommand.alpine(paths(), prepareBinds(binds), command, ids = ids, filter = filter, tty = tty, environment = environment)
        return ProotRunner.start(invocation, alpineDir, onLine = onLine)
    }

    /** The Flatpak user installation inside the rootfs. */
    val flatpakDir: File get() = File(installer.rootfs, "root/.local/share/flatpak")

    /** The resolv.conf every Alpine proot binds; kept in step with the network during a Flatpak task ([ResolvConfRefresher]). */
    val resolvConfFile: File get() = File(generatedDir, "resolv.conf")

    /** resolv.conf for the current network (its Private DNS provider's servers when it names one that answers). */
    fun resolvConf(): String = GuestFiles.resolvConf(NetworkDns.servers(context), NetworkDns.privateDnsServers(context))

    /** Whether this kernel's statx lacks the mount ID ([Fdstatx]); the kernel doesn't change while Flatdroid runs. */
    private val statxLibraryNeeded by lazy { Fdstatx.needed(Os.uname().release) }

    /** A library Flatdroid ships, in nativeLibraryDir (read-only). */
    fun nativeLibrary(name: String): File = File(libDir, name)

    fun paths(): ProotPaths = ProotPaths(
        proot = File(libDir, "libproot.so").path,
        loader = File(libDir, "libproot-loader.so").path,
        tmpDir = dir(prootTmp).path,
        rootfs = installer.rootfs.path,
        fdsec = File(libDir, Fdsec.LIBRARY).path,
        fdshm = File(libDir, Fdshm.LIBRARY).path,
        fdv4l2 = File(libDir, Fdv4l2.LIBRARY).path,
        fduevent = File(libDir, Fdv4l2.UEVENT_LIBRARY).path,
        fdstatx = File(libDir, Fdstatx.LIBRARY).path.takeIf { statxLibraryNeeded },
    )

    /**
     * Empty files in Alpine's own `/etc` where its proot binds Flatdroid's: without one, proot keeps
     * a stand-in there for the run and removes it after, which changes Alpine's `/etc` (Alpine safe
     * launch would report it), and an Alpine program's root then binds none (no DNS). A minirootfs
     * has no resolv.conf. Called before Alpine safe launch records the files, too.
     */
    fun ensureBindTargets() {
        val etc = File(installer.rootfs, "etc")
        if (!etc.isDirectory) return
        for (name in BIND_TARGETS) {
            val file = File(etc, name)
            if (!file.exists() && !AndroidTarFs.isSymlink(file)) runCatching {
                file.parentFile!!.mkdirs()
                file.createNewFile()
            }
        }
    }

    private fun prepareBinds(extra: List<Pair<String, String>>): AlpineBinds {
        dir(generatedDir)
        ensureBindTargets()
        val resolv = write("resolv.conf", resolvConf())
        val hosts = write("hosts", GuestFiles.hosts())
        val fakeProc = writeFakeProc()

        val bwrap = write("bwrap", GuestFiles.BWRAP_STAND_IN).also { Os.chmod(it.path, 0x1ed) } // 0755

        val dev = DevNodes.forAlpine(DevNodes::hostHas)
        DevNodes.createMountPoints(installer.rootfs, dev + AlpineBinds.FD_LINKS.keys)

        return AlpineBinds(
            resolvConf = resolv.path,
            hosts = hosts.path,
            tmp = dir(File(tmpAlpine, "tmp")).path,
            shm = dir(File(tmpAlpine, "shm")).path,
            emptyDir = dir(File(generatedDir, "empty")).path,
            fakeProc = fakeProc,
            dev = dev,
            extra = extra + (bwrap.path to GuestPaths.BWRAP_STAND_IN),
        )
    }

    /**
     * The /proc stand-ins ([GuestFiles.fakeProc]) for the entries Android doesn't let Flatdroid read,
     * written (or rewritten, for the current uptime) now: guest path to host file.
     */
    private fun writeFakeProc(): Map<String, String> {
        val uname = Os.uname()
        val uptime = SystemClock.elapsedRealtime() / 1000
        val bootEpoch = System.currentTimeMillis() / 1000 - uptime
        val proc = GuestFiles.fakeProc(
            cpuCount = Runtime.getRuntime().availableProcessors(),
            kernelRelease = uname.release,
            kernelVersion = uname.version,
            uptimeSeconds = uptime,
            bootEpochSeconds = bootEpoch,
            capLastCap = capLastCap,
        )
        val fakeProc = linkedMapOf<String, String>()
        dir(File(generatedDir, "proc"))
        for ((guest, content) in proc) {
            if (hostCanRead(guest)) continue
            fakeProc[guest] = write(procFileName(guest), content).path
        }
        if (!hostCanRead(GuestFiles.BOOT_ID)) {
            fakeProc[GuestFiles.BOOT_ID] = write(procFileName(GuestFiles.BOOT_ID), bootId(bootEpoch) + "\n").path
        }
        return fakeProc
    }

    private fun procFileName(guest: String) = "proc/" + guest.removePrefix("/proc/").replace('/', '_')

    /**
     * A stand-in boot ID that stays the same until Android restarts. OSTree names its staging
     * directories after it and deletes other boots' ones, so it mustn't change within a boot.
     */
    private fun bootId(bootEpochSeconds: Long): String {
        val record = File(generatedDir, "boot-id")
        // Android's count of boots, where it keeps one: a clock change doesn't move it.
        val bootCount = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrNull()
        GuestFiles.storedBootId(record.takeIf { it.isFile }?.readText(), bootEpochSeconds, bootCount)?.let { return it }
        val id = java.util.UUID.randomUUID().toString()
        record.writeTextAtomically(GuestFiles.bootIdRecord(bootEpochSeconds, id, bootCount), durable = false)
        return id
    }

    /** The stand-ins that hold real values ([GuestFiles.REAL_PROC]), for a Flatpak's root: guest path to host file. */
    fun realProcStandIns(): Map<String, String> = writeFakeProc().filterKeys { it in GuestFiles.REAL_PROC }

    /**
     * The kernel's last capability, as /proc/sys/kernel/cap_last_cap would say (Android doesn't let
     * apps read it): the highest one the bounding set knows; a later one is EINVAL.
     */
    private val capLastCap: Int by lazy {
        var last = -1
        for (cap in 0..63) {
            try {
                Os.prctl(PR_CAPBSET_READ, cap.toLong(), 0L, 0L, 0L)
                last = cap
            } catch (_: ErrnoException) {
                break
            }
        }
        if (last > 0) last else GuestFiles.DEFAULT_CAP_LAST_CAP
    }

    /** A small file of the rootfs, or empty when it can't be read. */
    private fun rootfsFile(path: String): String =
        runCatching { File(installer.rootfs, path).readTextUpTo() }.getOrNull().orEmpty()

    /**
     * A generated file with [content]. An app that had it bound may have left anything in its place:
     * a file nobody may read or far larger than it was, or a folder.
     */
    private fun write(name: String, content: String): File {
        val file = File(generatedDir, name)
        if (AndroidTarFs.isSymlink(file) || file.isDirectory) AndroidTarFs.deleteTree(file)
        val same = file.isFile && runCatching { file.readTextUpTo() }.getOrNull() == content
        if (!same) file.writeTextAtomically(content, durable = false)
        return file
    }

    private fun dir(file: File): File = file.apply { mkdirs() }

    private fun hostCanRead(path: String): Boolean = try {
        FileInputStream(path).use { it.read() }
        true
    } catch (_: Exception) {
        false
    }

    companion object {
        /**
         * The `/etc` files every Alpine proot binds Flatdroid's over ([ensureBindTargets]), and an
         * Alpine program's defaults for GSettings; passwd and group come with Alpine.
         */
        private val BIND_TARGETS = listOf("resolv.conf", "hosts", AlpineRoot.GSETTINGS_DEFAULTS.removePrefix("/etc/"))

        /** prctl's option to read the capability bounding set (linux/prctl.h). */
        private const val PR_CAPBSET_READ = 23
        private val ARCH_BY_LIB_DIR = mapOf("arm64" to "aarch64", "x86_64" to "x86_64")

        // Holds the application context, which lives as long as the process.
        @SuppressLint("StaticFieldLeak")
        @Volatile private var instance: AlpineEnvironment? = null

        /** One per process: it holds only paths, all derived from the application context. */
        fun get(context: Context): AlpineEnvironment = instance ?: synchronized(this) {
            instance ?: AlpineEnvironment(context.applicationContext).also { instance = it }
        }
    }
}
