package com.garathon.flatdroid.launcher

import com.garathon.flatdroid.alpine.programs.AlpinePackages
import com.garathon.flatdroid.alpine.programs.AlpineProgram
import com.garathon.flatdroid.alpine.programs.AlpineRoot
import com.garathon.flatdroid.flatpak.FlatpakInstallation
import com.garathon.flatdroid.flatpak.TestInstallation
import com.garathon.flatdroid.launcher.electron.Electron
import com.garathon.flatdroid.proot.DevNodes
import com.garathon.flatdroid.proot.Fdsec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LaunchPlannerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val inst by lazy { TestInstallation(File(tmp.root, "flatpak")) }
    private val l2s by lazy { File(tmp.root, "l2s").apply { mkdirs() } }
    private val planner by lazy { LaunchPlanner(FlatpakInstallation(inst.root, "aarch64"), "aarch64", l2s, TestInstallation::readlink) }
    private val dirs by lazy {
        val d = File(tmp.root, "host")
        HostDirs(
            root = File(d, "root"), tmp = File(d, "tmp"), shm = File(d, "shm"), home = File(d, "home"),
            appDirs = listOf(File(d, "config") to "/home/user/.config"),
            etc = mapOf("passwd" to File(d, "passwd")),
            x11Sockets = File(d, "x11"), pulseSockets = File(d, "pulse"), fontDirs = File(d, "font-dirs.xml"),
            desktopConfig = File(d, "xdg"), userDirs = File(d, "user-dirs.dirs"), runtimeCache = File(d, "runtime-cache"),
        )
    }

    /** The further binds every app gets. */
    private fun baseExtra(id: String) = listOf(
        dirs.fontDirs.path to "/run/host/font-dirs.xml",
        dirs.desktopConfig.path to "/run/flatdroid/xdg",
        dirs.userDirs.path to "/home/user/.var/app/$id/config/user-dirs.dirs",
        dirs.userDirs.path to "/home/user/.config/user-dirs.dirs",
        LaunchPlanner.runtimeCacheScratch(dirs.runtimeCache, "/usr/lib/fontconfig/cache").path to "/usr/lib/fontconfig/cache",
    )

    private fun appMetadata(id: String, command: String, runtime: String = "org.freedesktop.Platform/aarch64/26.08", extra: String = "") =
        "[Application]\nname=$id\nruntime=$runtime\ncommand=$command\n$extra"

    private fun runtimeWithGl() = inst.runtime(
        "org.freedesktop.Platform", "26.08",
        "[Runtime]\nname=org.freedesktop.Platform\n\n[Extension org.freedesktop.Platform.GL]\n" +
            "versions=26.08;1.4\ndirectory=lib/aarch64-linux-gnu/GL\nsubdirectories=true\nadd-ld-path=lib\n",
    ).also { File(it, "bin").mkdirs(); File(it, "lib").mkdirs() }

    private fun Ready(result: PlanResult) = (result as PlanResult.Ready).plan

    @Test
    fun theAppsEmptyStateFoldersGetAScratchAndWhatItShipsThereStays() {
        runtimeWithGl()
        val id = "org.kde.dolphin"
        val files = inst.app(id, metadata = appMetadata(id, "dolphin"))
        File(files, "bin").mkdirs()
        File(files, "bin/dolphin").writeBytes(ExecutableTest.elf(0xb7))
        val var_ = File(files, "var")
        for (dir in listOf("lock", "run", "cache/samba", "lib/samba/private", "lib/shipped")) File(var_, dir).mkdirs()
        File(var_, "lib/shipped/data").writeText("x")
        File(var_, "spool").mkdirs()
        java.nio.file.Files.createSymbolicLink(File(var_, "spool/link").toPath(), File("/tmp").toPath())
        val state = File(tmp.root, "app-var")

        val plan = Ready(planner.plan(id, dirs.copy(appState = state)))
        val binds = plan.binds.extra.filter { it.second.startsWith("/app/var") }
        // lib holds a file and spool a link: only their empty folders, and the empty top ones.
        assertEquals(
            listOf("cache", "lib/samba", "lock", "run").map { File(state, it).path to "/app/var/$it" },
            binds,
        )
        assertTrue(File(state, "lib/samba/private") in plan.appState)
        assertFalse(plan.appState.any { it.path.contains("shipped") || it.path.contains("spool") })
        // Only folders in the whole of /app/var: each top folder.
        File(var_, "lib/shipped/data").delete()
        File(var_, "spool/link").delete()
        val bare = Ready(planner.plan(id, dirs.copy(appState = state))).binds.extra.filter { it.second.startsWith("/app/var") }
        assertEquals(listOf("cache", "lib", "lock", "run", "spool").map { "/app/var/$it" }, bare.map { it.second })
        // None without the folder, or for an app without /app/var.
        assertTrue(Ready(planner.plan(id, dirs)).binds.extra.none { it.second.startsWith("/app/var") })
        var_.deleteRecursively()
        assertTrue(Ready(planner.plan(id, dirs.copy(appState = state))).appState.isEmpty())
    }

    @Test
    fun nativeAppWithGlAndMetadataEnvironment() {
        runtimeWithGl()
        inst.runtime("org.freedesktop.Platform.GL.default", "26.08")
        val files = inst.app(
            "org.supertuxproject.SuperTux", metadata = appMetadata("org.supertuxproject.SuperTux", "supertux2", extra = "[Environment]\nLD_LIBRARY_PATH=/app/lib/x\n"),
        )
        File(files, "bin").mkdirs()
        File(files, "bin/supertux2").writeBytes(ExecutableTest.elf(0xb7))

        val plan = Ready(planner.plan("org.supertuxproject.SuperTux", dirs))
        assertEquals(listOf("/app/bin/supertux2"), plan.command)
        assertEquals(baseExtra("org.supertuxproject.SuperTux"), plan.binds.extra)
        assertFalse(plan.isElectron)
        assertEquals(listOf("bin", "lib"), plan.usrLinks)
        assertEquals(
            "[Application]\nname=org.supertuxproject.SuperTux.Devel\nruntime=runtime/org.freedesktop.Platform/aarch64/26.08\n\n" +
                "[Instance]\napp-path=/root/.local/share/flatpak/app/org.supertuxproject.SuperTux/aarch64/stable/0123abcd/files\n" +
                "app-commit=0123abcd\nruntime-path=/root/.local/share/flatpak/runtime/org.freedesktop.Platform/aarch64/26.08/0123abcd/files\n" +
                "runtime-commit=0123abcd\nruntime-extensions=org.freedesktop.Platform.GL.default=0123abcd\nbranch=stable\narch=aarch64\nbuild=true\n\n" +
                "[Context]\nshared=network;\n\n[Environment]\nLD_LIBRARY_PATH=/app/lib/x\n",
            plan.flatpakInfo,
        )
        assertEquals(listOf("/usr/lib/aarch64-linux-gnu/GL/default"), plan.binds.extensions.map { it.second })
        assertEquals(
            "/app/lib/x:/app/lib:/usr/lib/aarch64-linux-gnu:/usr/lib/aarch64-linux-gnu/GL/default/lib",
            plan.environment["LD_LIBRARY_PATH"],
        )
        assertEquals("1", plan.environment["LIBGL_ALWAYS_SOFTWARE"])
        assertEquals(dirs.home.path, plan.binds.home)
    }

    @Test
    fun geckoBrowserRunsWithoutItsSandboxUnlessTurnedOff() {
        runtimeWithGl()
        val id = "org.example.Browser"
        val files = inst.app(id, metadata = appMetadata(id, "browser"))
        File(files, "bin").mkdirs()
        // Not Gecko: none of its variables.
        assertEquals(null, Ready(planner.plan(id, dirs, LaunchOptions(withoutBrowserSandbox = true))).environment["MOZ_DISABLE_CONTENT_SANDBOX"])

        File(files, "lib/browser").mkdirs()
        File(files, "lib/browser/${Gecko.LIBRARY}").writeText("")
        val plan = Ready(planner.plan(id, dirs, LaunchOptions(withoutBrowserSandbox = true, environment = mapOf("MOZ_DISABLE_RDD_SANDBOX" to "0"))))
        assertEquals("1", plan.environment["MOZ_DISABLE_CONTENT_SANDBOX"])
        assertEquals("1", plan.environment["MOZ_DISABLE_UTILITY_SANDBOX"])
        assertEquals("1", plan.environment["MOZ_DISABLE_GMP_SANDBOX"])
        // The user's own variables win.
        assertEquals("0", plan.environment["MOZ_DISABLE_RDD_SANDBOX"])

        val off = Ready(planner.plan(id, dirs, LaunchOptions(withoutBrowserSandbox = false)))
        assertEquals(null, off.environment["MOZ_DISABLE_CONTENT_SANDBOX"])
    }

    @Test
    fun geckoGoesWithoutSealsOnlyWhereAMemfdCantBeReopened() {
        runtimeWithGl()
        val id = "org.example.Browser"
        val files = inst.app(id, metadata = appMetadata(id, "browser"))
        File(files, "bin").mkdirs()
        // Not Gecko: never.
        assertEquals(null, Ready(planner.plan(id, dirs, LaunchOptions(memfdReopenRefused = true))).environment["MOZ_SHM_NO_SEALS"])

        File(files, "lib").mkdirs()
        File(files, "lib/${Gecko.LIBRARY}").writeText("")
        assertEquals(null, Ready(planner.plan(id, dirs, LaunchOptions(memfdReopenRefused = false))).environment["MOZ_SHM_NO_SEALS"])
        // Also with the browser's sandbox kept.
        val refused = Ready(planner.plan(id, dirs, LaunchOptions(memfdReopenRefused = true, withoutBrowserSandbox = false)))
        assertEquals("1", refused.environment["MOZ_SHM_NO_SEALS"])
    }

    @Test
    fun geckoIsFoundWhereBrowsersKeepIt() {
        fun with(path: String) = File(tmp.root, "g-${path.replace('/', '-')}").apply { File(this, path).apply { parentFile.mkdirs() }.writeText("") }
        assertTrue(Gecko.isGecko(with("lib/firefox/libxul.so")))
        assertTrue(Gecko.isGecko(with("browser/libxul.so")))
        assertTrue(Gecko.isGecko(with("lib/libxul.so")))
        assertTrue(Gecko.isGecko(with("opt/waterfox/libxul.so")))
        assertFalse(Gecko.isGecko(with("lib/firefox/browser/libxul.so")))
        assertFalse(Gecko.isGecko(with("lib/firefox/libmozgtk.so")))
    }

    @Test
    fun ldCacheIsBuiltOnceThenOnlyBound() {
        val runtime = runtimeWithGl()
        inst.runtime("org.freedesktop.Platform.GL.default", "26.08")
        val id = "org.example.Scanner"
        File(inst.app(id, metadata = appMetadata(id, "scanner")), "bin").mkdirs()
        val withCache = dirs.copy(ldCache = File(tmp.root, "ld"))

        // No ldconfig in the runtime: nothing to build it with.
        assertEquals(null, Ready(planner.plan(id, withCache)).ldCache)

        File(runtime, "bin/ldconfig").writeText("")
        File(runtime, "bin/sh").writeText("")
        val first = Ready(planner.plan(id, withCache))
        val ld = first.ldCache!!
        assertTrue(ld.generate)
        assertEquals(withCache.ldCache, ld.dir.parentFile)
        assertEquals("include /app/etc/ld.so.conf\n/app/lib\n/usr/lib/aarch64-linux-gnu/GL/default/lib\n", ld.conf)
        assertEquals(LaunchPlanner.LD_CACHE_COMMAND + "/app/bin/scanner", first.command)
        assertEquals(
            baseExtra(id) + listOf(ld.cache.path to "/etc/ld.so.cache", ld.dir.path to "/run/flatdroid/ld"),
            first.binds.extra,
        )

        // Built: the next launch only binds it.
        ld.dir.mkdirs()
        ld.cache.writeText("glibc-ld.so.cache")
        val next = Ready(planner.plan(id, withCache))
        assertEquals(ld.dir, next.ldCache!!.dir)
        assertFalse(next.ldCache.generate)
        assertEquals(listOf("/app/bin/scanner"), next.command)
        assertEquals(baseExtra(id) + (ld.cache.path to "/etc/ld.so.cache"), next.binds.extra)
    }

    @Test
    fun networkOffDropsResolvConfAndInternetSocketsAndDevicesCanBeLimited() {
        runtimeWithGl()
        val files = inst.app("org.example.Tool", metadata = appMetadata("org.example.Tool", "tool", extra = "[Context]\ndevices=all;\n"))
        File(files, "bin").mkdirs()
        File(files, "bin/tool").writeBytes(ExecutableTest.elf(0xb7))
        val withEtc = dirs.copy(etc = mapOf("resolv.conf" to File(tmp.root, "resolv.conf"), "passwd" to File(tmp.root, "passwd"), "shells" to File(tmp.root, "shells")))
        val everything: (String) -> Boolean = { true }
        val limitedPlanner = LaunchPlanner(FlatpakInstallation(inst.root, "aarch64"), "aarch64", l2s, TestInstallation::readlink, everything)

        val open = Ready(limitedPlanner.plan("org.example.Tool", withEtc))
        // A runtime gets Flatdroid's shells: an IDE's wrapper would otherwise write one into it.
        assertEquals(setOf("resolv.conf", "passwd", "shells"), open.binds.etc.keys)
        assertEquals(Fdsec.Filter(extraSyscalls = true, noInternet = false), open.filter)
        assertEquals(null, open.binds.sys)
        assertTrue("/dev/input" in open.binds.dev)

        val closed = Ready(limitedPlanner.plan("org.example.Tool", withEtc, LaunchOptions(network = false, extraSyscalls = false, limitDevices = true)))
        assertEquals(setOf("passwd", "shells"), closed.binds.etc.keys)
        assertEquals(Fdsec.Filter(extraSyscalls = false, noInternet = true), closed.filter)
        assertEquals(DevNodes.LIMITED_SYS, closed.binds.sys)
        // `devices=all` with devices limited: only the basic nodes, not even the GPU.
        assertEquals(DevNodes.BASE, closed.binds.dev)
    }

    @Test
    fun runtimeEnvironmentComesFirstAndTheAppsOverridesIt() {
        inst.runtime("org.kde.Platform", "6.10", "[Runtime]\nname=org.kde.Platform\n\n[Environment]\nQT_PLUGIN_PATH=/app/lib/plugins\nA=runtime\n")
        val files = inst.app("org.kde.okular", metadata = appMetadata("org.kde.okular", "okular", "org.kde.Platform/aarch64/6.10", "[Environment]\nA=app\n"))
        File(files, "bin").mkdirs()
        File(files, "bin/okular").writeBytes(ExecutableTest.elf(0xb7))

        val plan = Ready(planner.plan("org.kde.okular", dirs))
        assertEquals("/app/lib/plugins", plan.environment["QT_PLUGIN_PATH"])
        assertEquals("app", plan.environment["A"])
    }

    @Test
    fun sdcardDarkModeAndKdesThemeWhenAsked() {
        val runtime = inst.runtime("org.kde.Platform", "6.10", "[Runtime]\nname=org.kde.Platform\n")
        File(runtime, "lib/plugins/platformthemes").mkdirs()
        File(runtime, "lib/plugins/platformthemes/KDEPlasmaPlatformTheme6.so").writeText("")
        val files = inst.app("org.kde.kate", metadata = appMetadata("org.kde.kate", "kate", "org.kde.Platform/aarch64/6.10"))
        File(files, "bin").mkdirs()
        File(files, "bin/kate").writeBytes(ExecutableTest.elf(0xb7))
        val sdcard = tmp.newFolder("sdcard")

        val plain = Ready(planner.plan("org.kde.kate", dirs))
        assertEquals("kde", plain.environment["QT_QPA_PLATFORMTHEME"])
        val plan = Ready(planner.plan("org.kde.kate", dirs.copy(sdcard = sdcard)))
        assertEquals(baseExtra("org.kde.kate") + (sdcard.path to "/sdcard"), plan.binds.extra)
    }

    @Test
    fun runOnTheHostStandInsOverWhatExists() {
        val runtime = inst.runtime("org.kde.Platform", "6.10", "[Runtime]\nname=org.kde.Platform\n")
        val files = inst.app("org.kde.kate", metadata = appMetadata("org.kde.kate", "kate", "org.kde.Platform/aarch64/6.10"))
        File(files, "bin").mkdirs()
        File(files, "bin/kate").writeBytes(ExecutableTest.elf(0xb7))
        val stand = tmp.newFolder("host-commands")

        assertEquals(baseExtra("org.kde.kate"), Ready(planner.plan("org.kde.kate", dirs.copy(hostCommands = stand))).binds.extra)
        File(runtime, "bin").mkdirs()
        File(runtime, "bin/flatpak-spawn").writeText("")
        File(files, "bin/host-spawn").writeText("")
        val plan = Ready(planner.plan("org.kde.kate", dirs.copy(hostCommands = stand)))
        assertEquals(
            listOf(File(stand, "flatpak-spawn").path to "/usr/bin/flatpak-spawn", File(stand, "host-spawn").path to "/app/bin/host-spawn"),
            plan.binds.extra - baseExtra("org.kde.kate").toSet(),
        )
        assertEquals(baseExtra("org.kde.kate"), Ready(planner.plan("org.kde.kate", dirs)).binds.extra)
    }

    @Test
    fun androidsFontsAreBoundWhereFlatpakPutsTheHosts() {
        runtimeWithGl()
        File(inst.app("a.App", metadata = appMetadata("a.App", "a")), "bin").mkdirs()
        val fonts = tmp.newFolder("fonts")
        assertEquals(baseExtra("a.App") + (fonts.path to "/run/host/fonts"), Ready(planner.plan("a.App", dirs.copy(hostFonts = fonts))).binds.extra)
    }

    @Test
    fun waylandAppsGetWaylandAndForceX11GoesToX11() {
        runtimeWithGl()
        val wayland = tmp.newFolder("wayland")
        fun plan(id: String, sockets: String, force: Boolean = false, standaloneX: Boolean = false): LaunchPlan {
            val files = inst.app(id, metadata = appMetadata(id, "app", extra = "[Context]\nsockets=$sockets\n"))
            File(files, "bin").mkdirs()
            File(files, "bin/app").writeBytes(ExecutableTest.elf(0xb7))
            return Ready(planner.plan(id, dirs.copy(waylandSockets = wayland), LaunchOptions(forceX11 = force, standaloneX = standaloneX)))
        }
        for (sockets in listOf("wayland;", "wayland;fallback-x11;", "x11;wayland;")) {
            val app = plan("org.example.App" + sockets.length, sockets)
            assertTrue(sockets, app.wayland)
            assertEquals(wayland.path, app.binds.waylandSockets)
            // No X server runs in a Wayland session.
            assertEquals(null, app.binds.x11Sockets)
            assertEquals("/run/flatdroid/wayland/wayland-0", app.environment["WAYLAND_DISPLAY"])
            assertEquals(null, app.environment["DISPLAY"])
        }
        // Force X11, for an app that takes both: Xwayland, without the Wayland socket, at 100%.
        val forced = plan("org.example.Forced", "x11;wayland;", force = true)
        assertTrue(forced.wayland)
        assertTrue(forced.xwayland)
        assertEquals(null, forced.binds.waylandSockets)
        assertTrue(forced.binds.x11Sockets!!.endsWith("/x11"))
        assertEquals(LaunchEnvironment.XWAYLAND_DISPLAY, forced.environment["DISPLAY"])
        assertFalse(forced.scales)
        assertTrue(forced.xwaylandApp)
        // With a standalone X server: Xvnc.
        val standalone = plan("org.example.ForcedXvnc", "x11;wayland;", force = true, standaloneX = true)
        assertFalse(standalone.wayland)
        assertEquals(null, standalone.binds.waylandSockets)
        assertEquals(":1", standalone.environment["DISPLAY"])
        // An app that takes only Wayland keeps it: both settings are ignored.
        assertTrue(plan("org.example.WaylandOnly", "wayland;", force = true, standaloneX = true).let { it.wayland && !it.xwayland })
        // A Wayland app's own setting is ignored without Force X11.
        assertEquals(wayland.path, plan("org.example.Unforced", "x11;wayland;", standaloneX = true).binds.waylandSockets)
    }

    @Test
    fun anX11AppRunsOnXwaylandInAWaylandSession() {
        runtimeWithGl()
        val wayland = tmp.newFolder("wayland")
        fun plan(id: String, sockets: String, xwayland: Boolean = false, terminal: Boolean = false, standaloneX: Boolean = false): LaunchPlan {
            val files = inst.app(id, metadata = appMetadata(id, "app", extra = "[Context]\nsockets=$sockets\n"))
            File(files, "bin").mkdirs()
            File(files, "bin/app").writeBytes(ExecutableTest.elf(0xb7))
            return Ready(planner.plan(id, dirs.copy(waylandSockets = wayland), LaunchOptions(xwayland = xwayland, terminal = terminal, standaloneX = standaloneX)))
        }
        // By default: an app that asks for no display at all is treated as an X11 one.
        for (sockets in listOf("x11;", "fallback-x11;", "pulseaudio;")) {
            val app = plan("org.example.X" + sockets.length, sockets)
            assertTrue(sockets, app.wayland)
            assertTrue(app.xwayland)
            // The app itself speaks X11: no Wayland socket, and drawn at 100%.
            assertEquals(null, app.binds.waylandSockets)
            assertTrue(app.binds.x11Sockets!!.endsWith("/x11"))
            assertEquals(LaunchEnvironment.XWAYLAND_DISPLAY, app.environment["DISPLAY"])
            assertEquals("x11", app.environment["GDK_BACKEND"])
            assertEquals(null, app.environment["WAYLAND_DISPLAY"])
            assertFalse(app.scales)
            assertFalse(app.glx)
            // Only its first window is maximised by the compositor, later main ones by the viewer.
            assertTrue(app.xwaylandApp)
        }
        // A standalone X server: Xvnc.
        val standalone = plan("org.example.Standalone", "x11;", standaloneX = true)
        assertFalse(standalone.wayland)
        assertFalse(standalone.xwayland)
        assertFalse(standalone.xwaylandApp)
        assertEquals(":1", standalone.environment["DISPLAY"])
        // An app that takes Wayland too stays on it, and offers Xwayland only with its setting, keeping
        // the Interface size (its X11 windows are stretched).
        assertFalse(plan("org.example.Plain", "x11;wayland;").xwayland)
        val both = plan("org.example.Both", "x11;wayland;", xwayland = true)
        assertTrue(both.xwayland)
        assertEquals(wayland.path, both.binds.waylandSockets)
        assertEquals(LaunchEnvironment.XWAYLAND_DISPLAY, both.environment["DISPLAY"])
        assertTrue(both.scales)
        // Every normal window of a Wayland app is maximised, also when it offers X11.
        assertFalse(both.xwaylandApp)
        // A terminal app that takes X11 gets Xwayland's display with the setting; its terminal still scales.
        assertEquals(null, plan("org.example.TerminalOff", "x11;", terminal = true).environment["DISPLAY"])
        val terminal = plan("org.example.Terminal", "x11;", xwayland = true, terminal = true)
        assertEquals(LaunchEnvironment.XWAYLAND_DISPLAY, terminal.environment["DISPLAY"])
        assertTrue(terminal.scales)
        assertFalse(terminal.xwaylandApp)
    }

    @Test
    fun anAppThatFindsNoXDisplayInWaylandIsRelaunchedWithX11() {
        runtimeWithGl()
        val wayland = tmp.newFolder("wayland")
        fun plan(id: String, sockets: String): LaunchPlan {
            val files = inst.app(id, metadata = appMetadata(id, "app", extra = "[Context]\nsockets=$sockets\n"))
            File(files, "bin").mkdirs()
            File(files, "bin/app").writeBytes(ExecutableTest.elf(0xb7))
            return Ready(planner.plan(id, dirs.copy(waylandSockets = wayland), LaunchOptions()))
        }
        for (line in listOf(
            "qt.qpa.screen: QXcbConnection: Could not connect to display ", "Could not connect to any X display.",
            "(app:12): Gtk-WARNING **: cannot open display: ", "Error: Can't open display: (null)",
            "Missing X server or \$DISPLAY", "java.awt.AWTError: Can't connect to X11 window server using ':0' as the value of the DISPLAY variable.",
        )) assertTrue(line, LaunchPlanner.saysNoXDisplay(line))
        assertFalse(LaunchPlanner.saysNoXDisplay("Failed to create wl_display (No such file or directory)"))
        val both = plan("org.example.Both", "x11;wayland;")
        assertTrue(LaunchPlanner.needsX11(both, saidNoXDisplay = true, failed = true, ranMillis = 5_000))
        // Ended by itself soon after, or failed later: either counts. Neither, or no such line: no.
        assertTrue(LaunchPlanner.needsX11(both, saidNoXDisplay = true, failed = false, ranMillis = 5_000))
        assertTrue(LaunchPlanner.needsX11(both, saidNoXDisplay = true, failed = true, ranMillis = 600_000))
        assertFalse(LaunchPlanner.needsX11(both, saidNoXDisplay = true, failed = false, ranMillis = 600_000))
        assertFalse(LaunchPlanner.needsX11(both, saidNoXDisplay = false, failed = true, ranMillis = 5_000))
        // Only Wayland asked for: X11 can't be forced.
        assertFalse(LaunchPlanner.needsX11(plan("org.example.WaylandOnly", "wayland;"), saidNoXDisplay = true, failed = true, ranMillis = 5_000))
    }

    @Test
    fun onlyAStandaloneX11SessionDrawnThroughGlGetsGlx() {
        runtimeWithGl()
        val wayland = tmp.newFolder("wayland")
        fun plan(id: String, sockets: String, software: Boolean, standaloneX: Boolean = true): LaunchPlan {
            val files = inst.app(id, metadata = appMetadata(id, "app", extra = "[Context]\nsockets=$sockets\n"))
            File(files, "bin").mkdirs()
            File(files, "bin/app").writeBytes(ExecutableTest.elf(0xb7))
            return Ready(planner.plan(id, dirs.copy(waylandSockets = wayland), LaunchOptions(softwareRendering = software, standaloneX = standaloneX)))
        }
        assertTrue(plan("org.example.GlX11", "x11;", software = false).glx)
        assertFalse(plan("org.example.SoftwareX11", "x11;", software = true).glx)
        // Xwayland's GLX is its own.
        assertFalse(plan("org.example.GlXwayland", "x11;", software = false, standaloneX = false).glx)
        assertFalse(plan("org.example.GlWayland", "wayland;", software = false).glx)
    }

    @Test
    fun aTerminalAppGetsAWaylandSessionWithoutX11() {
        val runtime = runtimeWithGl()
        val wayland = tmp.newFolder("wayland")
        fun plan(id: String, sockets: String, force: Boolean = false): LaunchPlan {
            val files = inst.app(id, metadata = appMetadata(id, "app", extra = "[Context]\nsockets=$sockets\n"))
            File(files, "bin").mkdirs()
            File(files, "bin/app").writeBytes(ExecutableTest.elf(0xb7))
            return Ready(planner.plan(id, dirs.copy(waylandSockets = wayland), LaunchOptions(forceX11 = force, terminal = true)))
        }
        // No display of its own: the session is Wayland for its terminal, and the app gets no display at all.
        val plain = plan("org.example.Game", "pulseaudio;")
        assertTrue(plain.wayland)
        assertTrue(plain.terminal)
        assertEquals(null, plain.binds.x11Sockets)
        assertEquals(null, plain.binds.waylandSockets)
        assertEquals(null, plain.environment["DISPLAY"])
        assertEquals(null, plain.environment["WAYLAND_DISPLAY"])
        assertEquals(LaunchPlanner.FALLBACK_TERM, plain.environment["TERM"])
        assertEquals("truecolor", plain.environment["COLORTERM"])
        // One that takes X11 only gets none (no X server runs); one that takes Wayland keeps it, Force X11 or not.
        assertEquals(null, plan("org.example.X11Only", "x11;").binds.x11Sockets)
        val both = plan("org.example.Both", "x11;wayland;", force = true)
        assertTrue(both.wayland)
        assertEquals(wayland.path, both.binds.waylandSockets)
        assertEquals(null, both.binds.x11Sockets)
        // The terminal's own name where the runtime describes it.
        File(runtime, LaunchPlanner.FOOT_TERMINFO).apply { parentFile!!.mkdirs() }.writeText("")
        assertEquals(LaunchPlanner.FOOT_TERM, plan("org.example.Game2", "pulseaudio;").environment["TERM"])
        // Not a terminal app: no TERM.
        assertEquals(null, Ready(planner.plan("org.example.Game", dirs)).environment["TERM"])
    }

    @Test
    fun theAppsTerminalRunsAShellInItsRoot() {
        runtimeWithGl()
        val id = "org.example.Editor"
        val files = inst.app(id, metadata = appMetadata(id, "app", extra = "[Context]\nsockets=x11;\n"))
        File(files, "bin").mkdirs()
        // An app of another architecture: the shell runs whatever the app's command is.
        File(files, "bin/app").writeBytes(ExecutableTest.elf(0x3e))
        val shell = Ready(planner.plan(id, dirs, LaunchOptions(shell = true, extraArgs = listOf("--flag"))))
        assertEquals(listOf(LaunchPlanner.RUNTIME_SHELL, "-l"), shell.command.takeLast(2))
        assertTrue(shell.terminal)
        assertTrue(shell.wayland)
        assertNotNull(shell.environment["TERM"])
    }

    @Test
    fun theSessionBusIsBoundWithItsAddress() {
        inst.runtime("org.kde.Platform", "6.10", "[Runtime]\nname=org.kde.Platform\n")
        val files = inst.app("org.kde.kmines", metadata = appMetadata("org.kde.kmines", "kmines", "org.kde.Platform/aarch64/6.10"))
        File(files, "bin").mkdirs()
        File(files, "bin/kmines").writeBytes(ExecutableTest.elf(0xb7))
        val bus = tmp.newFolder("bus")

        assertFalse("DBUS_SESSION_BUS_ADDRESS" in Ready(planner.plan("org.kde.kmines", dirs)).environment)
        val plan = Ready(planner.plan("org.kde.kmines", dirs.copy(sessionBus = bus)))
        assertEquals(baseExtra("org.kde.kmines") + (bus.path to "/run/flatpak"), plan.binds.extra)
        assertEquals("unix:path=/run/flatpak/bus", plan.environment["DBUS_SESSION_BUS_ADDRESS"])
    }

    @Test
    fun missingRuntimeAndCommandAreReported() {
        inst.app("a.App", metadata = appMetadata("a.App", "a"))
        assertEquals(PlanResult.RuntimeMissing("org.freedesktop.Platform/aarch64/26.08"), planner.plan("a.App", dirs))
        assertEquals(PlanResult.NotInstalled("b.App"), planner.plan("b.App", dirs))
        runtimeWithGl()
        inst.app("c.App", metadata = "[Application]\nname=c.App\nruntime=org.freedesktop.Platform/aarch64/26.08\n")
        assertEquals(PlanResult.NoCommand("c.App"), planner.plan("c.App", dirs))
    }

    @Test
    fun linksToGuestPathsOutsideAppAreNotReadOnTheHost() {
        runtimeWithGl()
        val files = inst.app("y.App", metadata = appMetadata("y.App", "y"))
        File(files, "bin").mkdirs()
        // Means the runtime's /usr inside the root, not the host's /usr: not followed.
        TestInstallation.link(File(files, "bin/y"), "/usr/bin/env")
        assertEquals(listOf("/app/bin/y"), Ready(planner.plan("y.App", dirs)).command)
        // A binary reached through link2symlink's directory (a host path) is checked.
        val content = File(l2s, ".l2s.z0001.0002").apply { writeBytes(ExecutableTest.elf(0x3e)) }
        val files2 = inst.app("z.App", metadata = appMetadata("z.App", "z"))
        File(files2, "bin").mkdirs()
        TestInstallation.link(File(files2, "bin/z"), content.path)
        assertEquals(PlanResult.WrongArchitecture("/app/bin/z", "x86_64"), planner.plan("z.App", dirs))
    }

    @Test
    fun foreignNativeBinaryIsRefused() {
        runtimeWithGl()
        val files = inst.app("x.App", metadata = appMetadata("x.App", "x"))
        File(files, "bin").mkdirs()
        File(files, "bin/x").writeBytes(ExecutableTest.elf(0x3e))
        assertEquals(PlanResult.WrongArchitecture("/app/bin/x", "x86_64"), planner.plan("x.App", dirs))
    }

    @Test
    fun electronAppSkipsZypakAndFollowsGuestLinks() {
        runtimeWithGl()
        val files = inst.app("md.obsidian.Obsidian", metadata = appMetadata("md.obsidian.Obsidian", "obsidian"))
        File(files, "bin").mkdirs()
        File(files, "obsidian.sh").writeText("#!/bin/sh\nexec zypak-wrapper /app/obsidian \"\$@\"\n")
        // A link to a guest path: only resolvable inside /app.
        TestInstallation.link(File(files, "bin/obsidian"), "/app/obsidian.sh")
        File(files, "obsidian").writeBytes(ExecutableTest.elf(0xb7))

        val plan = Ready(planner.plan("md.obsidian.Obsidian", dirs, LaunchOptions(extraArgs = listOf("--x"))))
        assertTrue(plan.isElectron)
        assertEquals(listOf("/app/obsidian") + Electron.BASE_FLAGS + "--x", plan.command)

        val fallback = Ready(planner.plan("md.obsidian.Obsidian", dirs, LaunchOptions(fallbackElectronFlags = true)))
        assertEquals(listOf("/app/obsidian") + Electron.BASE_FLAGS + Electron.FALLBACK_FLAGS + Electron.OZONE_X11, fallback.command)
    }

    @Test
    fun electronThroughFlatdroidsZypakWhenTheAppHasZypak() {
        runtimeWithGl()
        val files = inst.app("md.obsidian.Obsidian", metadata = appMetadata("md.obsidian.Obsidian", "obsidian"))
        File(files, "bin").mkdirs()
        File(files, "obsidian.sh").writeText("#!/bin/sh\nexec zypak-wrapper /app/obsidian \"\$@\"\n")
        TestInstallation.link(File(files, "bin/obsidian"), "/app/obsidian.sh")
        File(files, "obsidian").writeBytes(ExecutableTest.elf(0xb7))
        File(files, "bin/zypak-wrapper.sh").writeText("#!/usr/bin/bash\n")
        File(files, "bin/zypak-helper").writeBytes(ExecutableTest.elf(0xb7))
        // zypak's link to its script: reached through the script's bind.
        TestInstallation.link(File(files, "bin/zypak-wrapper"), "/app/bin/zypak-wrapper.sh")
        val standIn = File(tmp.root, "zypak")

        val plan = Ready(planner.plan("md.obsidian.Obsidian", dirs.copy(zypakStandIn = standIn), LaunchOptions(extraArgs = listOf("--x"))))
        assertTrue(plan.isElectron)
        assertEquals(listOf("/app/bin/obsidian", "--x"), plan.command)
        assertEquals(
            listOf(standIn.path to "/app/bin/zypak-wrapper.sh", standIn.path to "/app/bin/zypak-helper"),
            plan.binds.extra.filter { it.first == standIn.path },
        )
        assertTrue("exec \"\$binary\" '--no-sandbox' '--disable-gpu' '--disable-dev-shm-usage' '--in-process-gpu' \"\$@\"" in plan.zypakStandIn!!)
        // Electron as Node: the same flags, after its script.
        assertTrue("'--disable-dev-shm-usage' '--in-process-gpu'; placed=1" in plan.zypakStandIn!!)
        // Without a stand-in's place, the binary itself.
        assertEquals(listOf("/app/obsidian") + Electron.BASE_FLAGS, Ready(planner.plan("md.obsidian.Obsidian", dirs)).command)
    }

    @Test
    fun electronFlagsNameTheSession() {
        assertEquals(Electron.BASE_FLAGS, Electron.flags(fallback = false, wayland = false))
        assertEquals(Electron.BASE_FLAGS + Electron.OZONE_WAYLAND, Electron.flags(fallback = false, wayland = true))
        assertEquals(Electron.BASE_FLAGS + Electron.FALLBACK_FLAGS + Electron.OZONE_WAYLAND, Electron.flags(fallback = true, wayland = true))
        assertEquals(Electron.BASE_FLAGS + Electron.OZONE_WAYLAND + Electron.REDUCED_MOTION, Electron.flags(fallback = false, wayland = true, reduceMotion = true))
        assertEquals(Electron.BASE_FLAGS + Electron.REDUCED_MOTION, Electron.flags(fallback = false, wayland = false, reduceMotion = true))
    }

    @Test
    fun cobaltBrowserRunsWithoutCobalt() {
        runtimeWithGl()
        val files = inst.app("com.google.Chrome", metadata = appMetadata("com.google.Chrome", "chrome"))
        File(files, "bin").mkdirs()
        File(files, "bin/chrome").writeText("#!/usr/bin/bash\nexec cobalt \"\$@\"\n")
        File(files, "extra").mkdirs()
        File(files, "extra/chrome").writeBytes(ExecutableTest.elf(0xb7))

        val plan = Ready(planner.plan("com.google.Chrome", dirs))
        assertTrue(plan.isElectron)
        assertEquals(listOf("/app/extra/chrome") + Electron.BASE_FLAGS, plan.command)
        // Its extra data downloaded for another architecture.
        File(files, "extra/chrome").writeBytes(ExecutableTest.elf(0x3e))
        assertEquals(PlanResult.WrongArchitecture("/app/extra/chrome", "x86_64"), planner.plan("com.google.Chrome", dirs))
    }

    @Test
    fun foreignElectronNeedsASwapUntilOneIsPrepared() {
        runtimeWithGl()
        val id = "dev.bambosh.UnofficialHomestuckCollection"
        val files = inst.app(id, metadata = appMetadata(id, "uhc"))
        File(files, "bin").mkdirs()
        File(files, "bin/uhc").writeText("#!/bin/sh\nexec zypak-wrapper.sh /app/uhc/uhc \"\$@\"\n")
        File(files, "uhc/resources").mkdirs()
        File(files, "uhc/uhc").writeBytes(ExecutableTest.elf(0x3e) + "..Electron/9.4.4 ".toByteArray())

        val needed = planner.plan(id, dirs) as PlanResult.ElectronSwapNeeded
        assertEquals("9.4.4", needed.version)
        assertEquals("x86_64", needed.binaryArch)
        assertEquals("/app/uhc", needed.appDir)
        assertEquals("uhc", needed.binaryName)
        assertEquals(File(files, "uhc"), needed.hostAppDir)
        assertFalse(needed.hasNativeModules)

        val swap = tmp.newFolder("swap")
        File(swap, "uhc").writeBytes(ExecutableTest.elf(0xb7))
        val plan = Ready(planner.plan(id, dirs, LaunchOptions(electronSwap = swap)))
        assertEquals(baseExtra(id) + (swap.path to "/app/uhc"), plan.binds.extra)
        assertEquals(listOf("/app/uhc/uhc") + Electron.BASE_FLAGS, plan.command)
    }

    @Test
    fun devFollowsTheMetadatasDevices() {
        val devPlanner = LaunchPlanner(FlatpakInstallation(inst.root, "aarch64"), "aarch64", l2s, TestInstallation::readlink) { it != "/dev/kvm" }
        runtimeWithGl()
        fun plan(id: String, devices: String?, options: LaunchOptions = LaunchOptions()): LaunchPlan {
            val context = devices?.let { "\n[Context]\ndevices=$it\n" } ?: ""
            File(inst.app(id, metadata = appMetadata(id, "x", extra = context)), "bin").mkdirs()
            return Ready(devPlanner.plan(id, dirs, options))
        }
        assertEquals(DevNodes.BASE, plan("a.Plain", null).binds.dev)
        assertEquals(DevNodes.BASE + "/dev/dri", plan("a.Dri", "dri;").binds.dev)
        val all = plan("a.All", "all;")
        assertEquals(DevNodes.BASE + listOf("/dev/dri", "/dev/input", "/dev/bus/usb"), all.binds.dev)
        assertFalse(all.binds.wholeDev)
        assertTrue(plan("a.All2", "all;", LaunchOptions(wholeDev = true)).binds.wholeDev)
        // The setting applies to any app, whatever it asks for.
        assertTrue(plan("a.Dri2", "dri;", LaunchOptions(wholeDev = true)).binds.wholeDev)
        assertTrue(plan("a.Plain2", null, LaunchOptions(wholeDev = true)).binds.wholeDev)
    }

    @Test
    fun flatpakInfoUnlessTheAppRunsWithoutIt() {
        runtimeWithGl()
        File(inst.app("org.kde.konsole", metadata = appMetadata("org.kde.konsole", "x")), "bin").mkdirs()
        assertTrue(Ready(planner.plan("org.kde.konsole", dirs)).flatpakInfo!!.contains("build=true"))
        assertEquals(null, Ready(planner.plan("org.kde.konsole", dirs, LaunchOptions(flatpakInfo = false))).flatpakInfo)
        // GLib, which reads it, sees a network only where the app has one.
        assertTrue("[Context]\nshared=network;\n" in Ready(planner.plan("org.kde.konsole", dirs)).flatpakInfo!!)
        assertFalse("shared=network" in Ready(planner.plan("org.kde.konsole", dirs, LaunchOptions(network = false))).flatpakInfo!!)
    }

    @Test
    fun mergedFoldersLinkEveryExtensionsEntries() {
        runtimeWithGl()
        val id = "org.example.Host"
        val point = "[Extension org.example.Plugins]\ndirectory=extensions/Plugins\nsubdirectories=true\nmerge-dirs=ladspa;policies/managed;../x;\nversion=1\n"
        File(inst.app(id, metadata = appMetadata(id, "host", extra = point)), "bin").mkdirs()
        val a = inst.runtime("org.example.Plugins.A", "1")
        val b = inst.runtime("org.example.Plugins.B", "1")
        for (f in listOf("ladspa/one.so", "ladspa/both.so", "policies/managed/p.json")) File(a, f).apply { parentFile.mkdirs() }.writeText("a")
        File(b, "ladspa/both.so").apply { parentFile.mkdirs() }.writeText("b")
        File(b, "ladspa/two.so").writeText("b")
        val merged = File(tmp.root, "merged")
        val plan = Ready(planner.plan(id, dirs.copy(mergedDirs = merged)))
        assertEquals(
            listOf(
                MergedDir(File(merged, "0"), "/app/extensions/Plugins/ladspa", mapOf("both.so" to "../A/ladspa/both.so", "one.so" to "../A/ladspa/one.so", "two.so" to "../B/ladspa/two.so")),
                MergedDir(File(merged, "1"), "/app/extensions/Plugins/policies/managed", mapOf("p.json" to "../../A/policies/managed/p.json")),
            ),
            plan.mergedDirs,
        )
        assertTrue(File(merged, "0").path to "/app/extensions/Plugins/ladspa" in plan.binds.extra)
        assertEquals(emptyList<MergedDir>(), Ready(planner.plan(id, dirs)).mergedDirs)
    }

    @Test
    fun flatpakInfoListsWhatTheAppAskedForAndGets() {
        runtimeWithGl()
        val id = "org.example.Browser"
        val context = "[Context]\nshared=network;ipc;\nsockets=x11;wayland;pulseaudio;fallback-x11;cups;session-bus;\n" +
            "devices=all;shm;\nfeatures=devel;per-app-dev-shm;\nfilesystems=xdg-download;/media;host-os;xdg-run/pipewire-0;~/Games:create;host:ro;\n" +
            "persistent=.example;\n\n[Session Bus Policy]\norg.freedesktop.Notifications=talk\norg.freedesktop.portal.*=talk\n" +
            "[Extension org.example.Browser.Plugin]\ndirectory=plugins\nsubdirectories=true\n"
        File(inst.app(id, metadata = appMetadata(id, "browser", extra = context)), "bin").mkdirs()
        inst.runtime("org.example.Browser.Plugin.One", "stable")
        val all = LaunchPlanner(FlatpakInstallation(inst.root, "aarch64"), "aarch64", l2s, TestInstallation::readlink, devExists = { true })
        val withBus = dirs.copy(sessionBus = File(tmp.root, "bus"), sdcard = File(tmp.root, "sdcard"))
        val info = Ready(all.plan(id, withBus, LaunchOptions(flatpakVersion = "1.16.1"))).flatpakInfo!!
        assertTrue("app-extensions=org.example.Browser.Plugin.One=0123abcd\n" in info)
        assertTrue("flatpak-version=1.16.1\nsession-bus-proxy=true\nbuild=true\n" in info)
        // A Wayland session: no X11 socket. No cups, no whole bus; the private /dev/shm is always the app's.
        assertTrue(
            "[Context]\nshared=network;ipc;\nsockets=wayland;pulseaudio;fallback-x11;\ndevices=dri;input;kvm;usb;shm;\nfeatures=per-app-dev-shm;\n" +
                "filesystems=xdg-download;~/Games:create;home:ro;/sdcard;\npersistent=.example;\n\n" in info,
        )
        // The portal's names stay Flatdroid's; the whole bus reaches Flatdroid's own names, and Flatpak for the host.
        assertTrue(
            "[Session Bus Policy]\norg.freedesktop.Notifications=talk\norg.freedesktop.ScreenSaver=talk\n" +
                "org.freedesktop.FileManager1=talk\norg.gnome.SessionManager=talk\norg.freedesktop.PowerManagement=talk\n" +
                "org.gnome.ScreenSaver=talk\norg.gnome.Mutter.IdleMonitor=talk\norg.freedesktop.Flatpak=talk\n" in info,
        )
        val x11 = Ready(all.plan(id, dirs, LaunchOptions(forceX11 = true, audio = false, wholeDev = true))).flatpakInfo!!
        assertTrue("sockets=x11;fallback-x11;\ndevices=all;\n" in x11)
        assertFalse("session-bus-proxy" in x11)
    }

    @Test
    fun noSoundLeavesOutPulseAudio() {
        runtimeWithGl()
        File(inst.app("a.Quiet", metadata = appMetadata("a.Quiet", "x")), "bin").mkdirs()
        assertEquals(File(dirs.pulseSockets, "").path, Ready(planner.plan("a.Quiet", dirs)).binds.pulseSockets)
        assertEquals(null, Ready(planner.plan("a.Quiet", dirs, LaunchOptions(audio = false))).binds.pulseSockets)
    }

    @Test
    fun electronBehindAnIdeWrapperIsFound() {
        runtimeWithGl()
        val id = "com.vscodium.codium"
        val files = inst.app(id, metadata = appMetadata(id, id))
        File(files, "bin").mkdirs()
        // The command script sets things up and hands over to a wrapper, which calls zypak's helper.
        File(files, "bin/$id").writeText("#!/usr/bin/bash\nexec_editor() {\n  exec \"/app/bin/$id-wrapper\" \"/app/share/codium/resources/app/out/cli.js\" \"\$@\"\n}\nexec_editor \"\$@\"\n")
        File(files, "bin/$id-wrapper").writeText("#!/usr/bin/bash\nexec \"/app/bin/zypak-helper\" host - /app/share/codium/$id \"\$@\"\n")
        File(files, "share/codium").mkdirs()
        File(files, "share/codium/$id").writeBytes(ExecutableTest.elf(0xb7))

        val plan = Ready(planner.plan(id, dirs))
        assertTrue(plan.isElectron)
        assertEquals(listOf("/app/share/codium/$id") + Electron.BASE_FLAGS, plan.command)
    }

    @Test
    fun runtimeDirLocaleAndContainerAsFlatpaksOrGeneric() {
        val runtime = runtimeWithGl()
        File(runtime, "lib/locale/de_DE.utf8").mkdirs()
        val files = inst.app("org.xfce.mousepad", metadata = appMetadata("org.xfce.mousepad", "mousepad"))
        File(files, "bin").mkdirs()
        File(files, "bin/mousepad").writeBytes(ExecutableTest.elf(0xb7))
        val withRuntimeDir = dirs.copy(runtimeDir = File(tmp.root, "run"), userId = 10235)

        val shared = Ready(planner.plan("org.xfce.mousepad", withRuntimeDir, LaunchOptions(languageTags = listOf("de-DE"))))
        assertEquals("/run/user/10235", shared.environment["XDG_RUNTIME_DIR"])
        assertTrue(File(tmp.root, "run").path to "/run/user/10235" in shared.binds.extra)
        assertEquals("de_DE.UTF-8", shared.environment["LANG"])
        assertEquals("flatpak", shared.environment["container"])

        // Not shared: the generic locale; without /.flatpak-info, no `container` either.
        val generic = Ready(planner.plan("org.xfce.mousepad", withRuntimeDir, LaunchOptions(flatpakInfo = false)))
        assertEquals(LaunchEnvironment.GENERIC_LOCALE, generic.environment["LANG"])
        assertFalse("container" in generic.environment)
        assertTrue(LaunchPlanner.LOCALTIME in LaunchPlanner.ETC_OVERRIDES && LaunchPlanner.TIMEZONE in LaunchPlanner.ETC_OVERRIDES)
    }

    @Test
    fun anAlpineProgramRunsOnAlpinesFoldersWithoutTheStore() {
        val rootfs = File(tmp.root, "rootfs").apply { for (d in listOf("usr/bin", "lib", "bin", "sbin", "etc")) File(this, d).mkdirs() }
        val emptyApp = File(tmp.root, "app").apply { mkdirs() }
        val program = AlpineProgram(
            "alpine+org.xfce.mousepad", "mousepad", "Mousepad", listOf("/usr/bin/mousepad", "--opt"), terminal = false, icon = null,
            display = AlpinePackages.Display.WAYLAND_AND_X11,
        )
        val root = AlpineRoot.of(program, rootfs, emptyApp, "aarch64", "v3.24", l2sBinds = listOf("${l2s.path}/abc.0001" to "${l2s.path}/abc"))
        val plan = Ready(planner.plan(program.id, dirs, LaunchOptions(alpine = root, extraArgs = listOf("--dev"))))
        assertEquals(listOf("/usr/bin/mousepad", "--opt", "--dev"), plan.command)
        assertEquals(File(rootfs, "usr").path, plan.binds.runtimeFiles)
        assertEquals(File(rootfs, "etc").path, plan.binds.etc())
        assertEquals(emptyApp.path, plan.binds.appFiles)
        assertEquals(emptyList<String>(), plan.usrLinks)
        assertEquals(null, plan.flatpakInfo)
        assertTrue(plan.wayland)
        assertTrue(plan.binds.extensions.isEmpty())
        val extra = plan.binds.extra
        for (dir in listOf("lib", "bin", "sbin")) assertTrue(dir, File(rootfs, dir).path to "/$dir" in extra)
        assertTrue("${l2s.path}/abc.0001" to "${l2s.path}/abc" in extra)
        // Alpine's fontconfig cache is in /var, outside the root.
        assertFalse(extra.any { it.second == "/usr/lib/fontconfig/cache" })
        assertEquals("/usr/bin:/bin:/usr/sbin:/sbin", plan.environment["PATH"])
        assertEquals(null, plan.environment["FLATPAK_ID"])
        assertEquals("1", plan.environment["PYTHONDONTWRITEBYTECODE"])
        // Alpine has no /etc/passwd here: a bind would make proot put one into Alpine's own folder.
        assertEquals(emptyMap<String, String>(), plan.binds.etc)
        File(rootfs, "etc/passwd").writeText("")
        File(rootfs, "etc/shells").writeText("")
        val shells = dirs.copy(etc = dirs.etc + (LaunchPlanner.SHELLS to File(tmp.root, "shells")))
        val withPasswd = Ready(planner.plan(program.id, shells, LaunchOptions(alpine = root)))
        // Alpine keeps its own list of shells (with what apk added).
        assertEquals(setOf("passwd"), withPasswd.binds.etc.keys)
        // GSettings' defaults go over the empty file Flatdroid made in Alpine, not over the user's.
        val withDefaults = dirs.copy(gsettingsDefaults = File(tmp.root, "gsettings-defaults"))
        fun boundDefaults() = Ready(planner.plan(program.id, withDefaults, LaunchOptions(alpine = root))).binds.extra.any { it.second == AlpineRoot.GSETTINGS_DEFAULTS }
        assertFalse(boundDefaults())
        val defaults = File(rootfs, AlpineRoot.GSETTINGS_DEFAULTS).apply { parentFile!!.mkdirs(); writeText("") }
        assertTrue(boundDefaults())
        defaults.writeText("[org/gnome/desktop/interface]\n")
        assertFalse(boundDefaults())
        // The refusing bwrap goes over Alpine's own, only where Alpine has one.
        val standIn = File(tmp.root, "bwrap").apply { writeText("") }
        val withBwrap = root.copy(bwrap = standIn.path)
        assertFalse(Ready(planner.plan(program.id, dirs, LaunchOptions(alpine = withBwrap))).binds.extra.any { it.second == AlpineRoot.BWRAP })
        File(rootfs, "usr/bin/bwrap").writeText("")
        assertTrue(standIn.path to AlpineRoot.BWRAP in Ready(planner.plan(program.id, dirs, LaunchOptions(alpine = withBwrap))).binds.extra)
    }
}
