package com.garathon.flatdroid.flatpak

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FlatpakInstallationTest {
    @get:Rule val tmp = TemporaryFolder()

    private val appMetadata = "[Application]\nname=org.xfce.mousepad\nruntime=org.freedesktop.Platform/aarch64/26.08\ncommand=mousepad\n"

    @Test
    fun findsTheCurrentBranchOfAnApp() {
        val inst = TestInstallation(tmp.root)
        inst.app("org.xfce.mousepad", "beta", appMetadata, current = false)
        inst.app("org.xfce.mousepad", "stable", appMetadata)
        val app = FlatpakInstallation(tmp.root, "aarch64").app("org.xfce.mousepad")!!
        assertEquals(FlatpakRef("org.xfce.mousepad", "aarch64", "stable"), app.ref)
        assertEquals("mousepad", app.metadata.command)
        assertEquals(File(tmp.root.canonicalFile, "app/org.xfce.mousepad/aarch64/stable/0123abcd/files"), app.files)
    }

    @Test
    fun aPackageComesFromTheRemoteItsDeployRecordNames() {
        val files = TestInstallation(tmp.root).app("org.xfce.mousepad", metadata = appMetadata)
        val ref = "app/org.xfce.mousepad/aarch64/stable"
        val installation = FlatpakInstallation(tmp.root, "aarch64")
        assertNull(installation.origin(ref))
        // As Flatpak writes it: the origin, then the commit, each ending with a NUL, then more.
        File(files.parentFile, "deploy").writeBytes("flatpark\u0000${"0".repeat(64)}\u0000\u0000\u0001".toByteArray())
        assertEquals("flatpark", installation.origin(ref))
        assertNull(installation.origin("app/org.gnome.TextEditor/aarch64/stable"))
        for (bad in listOf("", "\u0000flathub", "--system\u0000", "no end")) {
            assertNull(bad, FlatpakInstallation.deployOrigin(bad.toByteArray()))
        }
    }

    @Test
    fun theVersionIsTheOneFlatpakInfoShows() {
        // A deploy record as Flatpak wrote it (Mousepad 0.7.0; `flatpak info` says "Version: 0.7.0").
        val record = javaClass.getResourceAsStream("/flatpak/mousepad.deploy")!!.use { it.readBytes() }
        assertEquals("0.7.0", FlatpakInstallation.deployString(record, "appdata-version"))
        assertEquals("Mousepad", FlatpakInstallation.deployString(record, "appdata-name"))
        assertNull(FlatpakInstallation.deployString(record, "appdata-missing"))
        // Not a string.
        assertNull(FlatpakInstallation.deployString(record, "timestamp"))
        // A cut or empty record gives nothing rather than failing.
        for (size in 0 until record.size) FlatpakInstallation.deployString(record.copyOf(size), "appdata-version")

        val files = TestInstallation(tmp.root).app("org.xfce.mousepad", metadata = appMetadata)
        val installation = FlatpakInstallation(tmp.root, "aarch64")
        assertNull(installation.version("org.xfce.mousepad"))
        File(files.parentFile, "deploy").writeBytes(record)
        assertEquals("0.7.0", installation.version("org.xfce.mousepad"))
    }

    @Test
    fun aReinstallCountsFromItsInstall() {
        TestInstallation(tmp.root).app("org.xfce.mousepad", metadata = appMetadata)
        val installation = FlatpakInstallation(tmp.root, "aarch64")
        // The app's folder kept its first install's time through an uninstall.
        File(tmp.root, "app/org.xfce.mousepad").setLastModified(1_000_000L)
        assertEquals(1_000_000L, installation.installed("org.xfce.mousepad"))
        assertTrue(installation.markInstalled("org.xfce.mousepad", now = 2_000_000L))
        assertEquals(2_000_000L, installation.installed("org.xfce.mousepad"))
        assertFalse(installation.markInstalled("a.b.Missing"))
        assertFalse(installation.markInstalled("../x"))
    }

    @Test
    fun withoutCurrentTheOnlyBranchIsUsed() {
        TestInstallation(tmp.root).app("a.b.C", "master", appMetadata, current = false)
        assertEquals("master", FlatpakInstallation(tmp.root, "aarch64").app("a.b.C")!!.ref.branch)
    }

    @Test
    fun listsAppsAndIgnoresOtherArchitectures() {
        val inst = TestInstallation(tmp.root)
        inst.app("b.App", metadata = appMetadata)
        inst.app("a.App", metadata = appMetadata)
        val installation = FlatpakInstallation(tmp.root, "aarch64")
        assertEquals(listOf("a.App", "b.App"), installation.appIds())
        assertNull(FlatpakInstallation(tmp.root, "x86_64").app("a.App"))
        assertNull(installation.app("../x"))
    }

    @Test
    fun foldersWithoutADeploymentAreNotInstalledAndUnfinishedDeploysAreFound() {
        val inst = TestInstallation(tmp.root)
        inst.app("a.App", metadata = appMetadata)
        val locale = File(inst.runtime("a.App.Locale", "stable").parentFile.parentFile, ".${"b".repeat(64)}-en-Qx81Zp").apply { mkdirs() }
        // A cancelled install: only Flatpak's temporary deploy folder.
        val cancelled = File(tmp.root, "app/b.App/aarch64/stable/.${"c".repeat(64)}-FsMG5K").apply { mkdirs() }
        // What an uninstall left: the folder alone.
        File(tmp.root, "app/c.App/aarch64").mkdirs()
        File(tmp.root, "app/d.App/aarch64/stable/.notadeploy").mkdirs()
        val installation = FlatpakInstallation(tmp.root, "aarch64")
        assertEquals(listOf("a.App"), installation.appIds())
        assertEquals(listOf(locale, cancelled).map { it.canonicalFile }.sorted(), installation.unfinishedDeploys())
        assertEquals("/root/.local/share/flatpak/app/b.App/aarch64/stable/${cancelled.name}", installation.alpinePath(installation.unfinishedDeploys()[0]))
    }

    @Test
    fun deploymentsLinkingOutsideTheInstallationAreIgnored() {
        val outside = tmp.newFolder("outside")
        File(outside, "files").mkdirs()
        File(outside, "metadata").writeText(appMetadata)
        TestInstallation.link(File(tmp.root, "inst/app/evil.App/aarch64/stable/active"), outside.path)
        assertNull(FlatpakInstallation(File(tmp.root, "inst"), "aarch64").app("evil.App"))
    }

    @Test
    fun mountsTheFirstInstalledVersionOfEachExtension() {
        val inst = TestInstallation(tmp.root)
        inst.runtime("org.freedesktop.Platform.GL.default", "26.08-extra")
        inst.runtime("org.freedesktop.Platform.GL.default", "26.08")
        inst.runtime("org.freedesktop.Platform.Locale", "26.08")
        inst.runtime("org.freedesktop.Platform.GL32.default", "26.08")
        val points = listOf(
            ExtensionPoint("org.freedesktop.Platform.GL", "lib/aarch64-linux-gnu/GL", listOf("26.08", "26.08-extra"), true, "lib"),
            ExtensionPoint("org.freedesktop.Platform.Locale", "share/runtime/locale", emptyList(), false, null),
            ExtensionPoint("org.freedesktop.Platform.ffmpeg-full", "lib/ffmpeg", listOf("24.08"), false, null),
        )
        val mounted = FlatpakInstallation(tmp.root, "aarch64").extensions(points, "26.08")
        assertEquals(
            listOf(
                "org.freedesktop.Platform.GL.default/aarch64/26.08 -> lib/aarch64-linux-gnu/GL/default (lib)",
                "org.freedesktop.Platform.Locale/aarch64/26.08 -> share/runtime/locale (null)",
            ),
            mounted.map { "${it.deployment.ref} -> ${it.guestPath} (${it.addLdPath})" },
        )
    }

    @Test
    fun unusedRuntimesAreCountedPerBranch() {
        val inst = TestInstallation(tmp.root)
        inst.app("org.xfce.mousepad", metadata = "[Application]\nname=org.xfce.mousepad\nruntime=org.gnome.Platform/aarch64/48\n")
        inst.runtime("org.gnome.Platform", "48")
        val installation = FlatpakInstallation(tmp.root, "aarch64")
        assertEquals(emptyList<FlatpakRef>(), installation.unusedRuntimeRefs())
        // Another branch of a runtime that is in use: unused all the same, as Flatpak sees it.
        inst.runtime("org.gnome.Platform", "47")
        assertEquals(listOf(FlatpakRef("org.gnome.Platform", "aarch64", "47")), installation.unusedRuntimeRefs())
    }

    @Test
    fun everyListedBranchOfAnExtensionCountsAsUsed() {
        val inst = TestInstallation(tmp.root)
        inst.app("org.xfce.mousepad", metadata = "[Application]\nname=org.xfce.mousepad\nruntime=org.freedesktop.Platform/aarch64/25.08\n")
        inst.runtime(
            "org.freedesktop.Platform", "25.08",
            "[Runtime]\nname=org.freedesktop.Platform\n\n[Extension org.freedesktop.Platform.GL]\ndirectory=lib/GL\nversions=25.08;25.08-extra\nsubdirectories=true\n",
        )
        inst.runtime("org.freedesktop.Platform.GL.default", "25.08")
        inst.runtime("org.freedesktop.Platform.GL.default", "25.08-extra")
        val installation = FlatpakInstallation(tmp.root, "aarch64")
        // A launch mounts the first; Flatpak keeps both, and so does the count.
        assertEquals(1, installation.extensions(installation.runtime(FlatpakRef("org.freedesktop.Platform", "aarch64", "25.08"))!!.metadata.extensionPoints, "25.08").size)
        assertEquals(emptyList<FlatpakRef>(), installation.unusedRuntimeRefs())
    }

    @Test
    fun pinnedRuntimesAreNeverUnused() {
        val inst = TestInstallation(tmp.root)
        inst.runtime("org.freedesktop.LinuxAudio.Plugins.swh", "25.08")
        inst.runtime("org.gnome.Platform", "48")
        File(tmp.root, "repo").mkdirs()
        File(tmp.root, "repo/config").writeText("[core]\nrepo_version=1\nxa.pinned=runtime/org.freedesktop.LinuxAudio.Plugins.swh/aarch64/25.08;\n")
        val installation = FlatpakInstallation(tmp.root, "aarch64")
        assertEquals(setOf(FlatpakRef("org.freedesktop.LinuxAudio.Plugins.swh", "aarch64", "25.08")), installation.pinnedRuntimeRefs())
        assertEquals(listOf(FlatpakRef("org.gnome.Platform", "aarch64", "48")), installation.unusedRuntimeRefs())
    }

    @Test
    fun anUninstallFreesOnlyTheRuntimesItsAppsAloneUsed() {
        val inst = TestInstallation(tmp.root)
        fun app(id: String, runtime: String) = inst.app(id, metadata = "[Application]\nname=$id\nruntime=$runtime\n\n[Extension $id.Locale]\ndirectory=share/runtime/locale\nautodelete=true\n")
        app("org.gnome.Tetravex", "org.gnome.Platform/aarch64/48")
        app("org.gnome.Characters", "org.gnome.Platform/aarch64/48")
        app("com.github.tchx84.Flatseal", "org.gnome.Platform/aarch64/47")
        app("org.kde.kcalc", "org.kde.Platform/aarch64/6.9")
        for ((name, branch) in listOf("org.gnome.Platform" to "48", "org.gnome.Platform" to "47", "org.kde.Platform" to "6.9", "org.gnome.Platform" to "46")) inst.runtime(name, branch)
        inst.runtime("com.github.tchx84.Flatseal.Locale", "stable")
        val installation = FlatpakInstallation(tmp.root, "aarch64")
        val gnome47 = FlatpakRef("org.gnome.Platform", "aarch64", "47")
        val kde = FlatpakRef("org.kde.Platform", "aarch64", "6.9")
        // Its runtime and its own extension; GNOME 46, which nothing used, stays for the next update.
        assertEquals(listOf(FlatpakRef("com.github.tchx84.Flatseal.Locale", "aarch64", "stable"), gnome47), installation.freedRuntimeRefs(listOf("com.github.tchx84.Flatseal")))
        // One of two users: the runtime stays.
        assertEquals(emptyList<FlatpakRef>(), installation.freedRuntimeRefs(listOf("org.gnome.Tetravex")))
        // Both users go together.
        assertEquals(listOf(FlatpakRef("org.gnome.Platform", "aarch64", "48")), installation.freedRuntimeRefs(listOf("org.gnome.Tetravex", "org.gnome.Characters")))
        assertEquals(listOf(kde), installation.freedRuntimeRefs(listOf("org.kde.kcalc")))
        // Both uninstalled, Characters keeping its runtimes: only Tetravex frees, and GNOME 48 stays for Characters' choice.
        assertEquals(emptyList<FlatpakRef>(), installation.freedRuntimeRefs(listOf("org.gnome.Tetravex")))
        assertEquals(listOf(FlatpakRef("com.github.tchx84.Flatseal.Locale", "aarch64", "stable"), gnome47), installation.freedRuntimeRefs(listOf("com.github.tchx84.Flatseal", "org.gnome.Tetravex")))
        // An app's own extensions go with it, also when it keeps its runtimes; nothing of its runtime does.
        assertEquals(listOf(FlatpakRef("com.github.tchx84.Flatseal.Locale", "aarch64", "stable")), installation.ownExtensionRefs("com.github.tchx84.Flatseal"))
        assertEquals(emptyList<FlatpakRef>(), installation.ownExtensionRefs("org.gnome.Tetravex"))
    }

    @Test
    fun aRuntimesSharedExtensionIsNotFreedWithIt() {
        val inst = TestInstallation(tmp.root)
        inst.app("com.github.tchx84.Flatseal", metadata = "[Application]\nname=com.github.tchx84.Flatseal\nruntime=org.gnome.Platform/aarch64/47\n")
        inst.app("org.xfce.mousepad", metadata = "[Application]\nname=org.xfce.mousepad\nruntime=org.freedesktop.Platform/aarch64/24.08\n")
        val codecs = "\n[Extension org.freedesktop.Platform.codecs-extra]\ndirectory=lib/codecs-extra\nversion=24.08-extra\nautodelete=true\n"
        inst.runtime("org.gnome.Platform", "47", "[Runtime]\nname=org.gnome.Platform\n$codecs")
        inst.runtime("org.freedesktop.Platform", "24.08", "[Runtime]\nname=org.freedesktop.Platform\n$codecs")
        inst.runtime("org.freedesktop.Platform.codecs-extra", "24.08-extra")
        // Flatpak would take the codecs along with GNOME 47 as related; Mousepad's runtime still uses them.
        assertEquals(listOf(FlatpakRef("org.gnome.Platform", "aarch64", "47")), FlatpakInstallation(tmp.root, "aarch64").freedRuntimeRefs(listOf("com.github.tchx84.Flatseal")))
    }
}
