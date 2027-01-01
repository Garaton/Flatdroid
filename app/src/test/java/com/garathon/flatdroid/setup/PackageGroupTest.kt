package com.garathon.flatdroid.setup

import com.garathon.flatdroid.alpine.programs.AlpinePrograms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PackageGroupTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun aSessionNeedsX11OnlyWithoutWaylandAndTheTerminalOnlyForATerminalApp() {
        assertEquals(emptyList<PackageGroup>(), PackageGroup.needed(waylandSession = true, terminal = false))
        assertEquals(listOf(PackageGroup.X11), PackageGroup.needed(waylandSession = false, terminal = false))
        assertEquals(listOf(PackageGroup.TERMINAL), PackageGroup.needed(waylandSession = true, terminal = true))
        // wayvnc only for a Wayland session that goes through it; an X11 session's VNC server is Xvnc.
        assertEquals(listOf(PackageGroup.VNC), PackageGroup.needed(waylandSession = true, terminal = false, wayvnc = true))
        assertEquals(listOf(PackageGroup.X11), PackageGroup.needed(waylandSession = false, terminal = false, wayvnc = true))
        assertEquals(listOf(PackageGroup.VNC, PackageGroup.TERMINAL), PackageGroup.needed(waylandSession = true, terminal = true, wayvnc = true))
    }

    @Test
    fun setupLeavesTheGroupsOut() {
        for (group in PackageGroup.entries) {
            for (monospace in listOf(true, false)) assertTrue(group.packages(monospace).none { it in AlpineSetup.PACKAGES })
            assertTrue(group.files.none { it in AlpineSetup.PACKAGE_FILES })
        }
        assertEquals(listOf("foot", AlpineSetup.CURSORS), PackageGroup.TERMINAL.packages(androidMonospace = true))
        assertEquals(listOf("foot", AlpineSetup.CURSORS, PackageGroup.DEJAVU), PackageGroup.TERMINAL.packages(androidMonospace = false))
    }

    private val setup = listOf("add", "--virtual", ".flatdroid-setup") + AlpineSetup.PACKAGES

    /** An Alpine with [world], virtual packages as apk records them ([held]) and [files]. */
    private fun alpine(world: List<String>, held: Map<String, List<String>> = emptyMap(), files: List<String> = emptyList()): File {
        val rootfs = tmp.newFolder()
        fun write(path: String, text: String) = File(rootfs, path).apply { parentFile!!.mkdirs() }.writeText(text)
        // apk writes a virtual package's version after its name.
        write("etc/apk/world", world.joinToString("\n", postfix = "\n") { if (it.startsWith(".")) "$it=20270101.120000" else it })
        write(
            "lib/apk/db/installed",
            held.entries.joinToString("") { (name, packages) -> "P:$name\nV:20270101.120000\nT:virtual meta package\nD:${packages.joinToString(" ")}\n\n" } +
                "P:flatpak\nV:1.16.1-r0\nD:so:libostree-1.so.1 !conflict\n\n",
        )
        for (path in files) write(path, "")
        return rootfs
    }

    @Test
    fun anAlpineWithEverythingInPlaceNeedsNothing() {
        val world = listOf(".flatdroid-setup", ".flatdroid-x11", "alpine-baselayout", "kate")
        val held = mapOf(".flatdroid-setup" to AlpineSetup.PACKAGES.sorted(), ".flatdroid-x11" to listOf("openbox", "tigervnc"))
        val rootfs = alpine(world, held, PackageGroup.X11.files)
        assertTrue(PackageGroup.X11.addedIn(rootfs))
        assertEquals(emptyList<List<String>>(), AlpineSetup.updateCommands(rootfs, androidMonospace = true))
    }

    @Test
    fun packagesAddedByNameMoveUnderTheVirtualPackagesOnce() {
        // As 1.0.0's setup left it, with a program of the user's and a group's package they added themselves.
        val named = listOf(
            "flatpak", "ostree", "labwc", "wayvnc", "wlr-randr", "font-cantarell", "pulseaudio", "ca-certificates", "dbus", "xdg-dbus-proxy", "pipewire",
            "wireplumber", "xdg-desktop-portal", "gst-plugin-pipewire", "gstreamer-tools", "gst-plugins-good", "pipewire-tools",
        )
        val world = listOf("alpine-baselayout", "kate", "foot") + named
        val rootfs = alpine(world, files = PackageGroup.VNC.files)
        assertEquals(listOf("alpine-baselayout", "kate", "foot"), AlpinePrograms.userPackages(world.toSet()))
        val commands = AlpineSetup.updateCommands(rootfs, androidMonospace = true)
        // Held first, then taken out of the world by name: nothing is uninstalled on the way.
        assertEquals(listOf(PackageGroup.VNC.addArgs(true), setup), commands.dropLast(1))
        assertEquals("del", commands.last().first())
        assertEquals(named.toSet(), commands.last().drop(1).toSet())
    }

    @Test
    fun aNameNoVirtualPackageHoldsStays() {
        // Openbox without Xvnc isn't the X11 group: taking its name out would uninstall it.
        val rootfs = alpine(listOf("flatpak", "openbox", AlpineSetup.CURSORS), files = listOf("usr/bin/openbox"))
        assertEquals(
            listOf(listOf("add", "--virtual", AlpineSetup.CURSORS_VIRTUAL, AlpineSetup.CURSORS), setup, listOf("del", "flatpak", AlpineSetup.CURSORS)),
            AlpineSetup.updateCommands(rootfs, androidMonospace = true),
        )
    }

    @Test
    fun aPackageThatLeftSetupIsNeverTheUsers() {
        // Set up by another version, whose setup had one more package: no list names it.
        val rootfs = alpine(listOf(".flatdroid-setup", "kate"), mapOf(".flatdroid-setup" to AlpineSetup.PACKAGES + "dropped"))
        assertEquals(listOf("kate"), AlpinePrograms.userPackages(rootfs))
        assertEquals(listOf(setup), AlpineSetup.updateCommands(rootfs, androidMonospace = true))
    }

    @Test
    fun whatTheUserAddsAfterTheMoveIsTheirs() {
        val world = setOf(".flatdroid-setup", "openbox", "wayvnc")
        assertEquals(listOf("openbox", "wayvnc"), AlpinePrograms.userPackages(world))
    }

    @Test
    fun groupsAreAddedUnderTheirVirtualPackages() {
        assertEquals(listOf("add", "--virtual", ".flatdroid-terminal", "foot", AlpineSetup.CURSORS), PackageGroup.TERMINAL.addArgs(androidMonospace = true))
        // A terminal added where Android had its font, on a device without it.
        val held = mapOf(".flatdroid-setup" to AlpineSetup.PACKAGES, ".flatdroid-terminal" to listOf("foot", AlpineSetup.CURSORS))
        val rootfs = alpine(held.keys.toList(), held, PackageGroup.TERMINAL.files)
        assertEquals(
            listOf(listOf("add", "--virtual", ".flatdroid-terminal", "foot", AlpineSetup.CURSORS, PackageGroup.DEJAVU)),
            AlpineSetup.updateCommands(rootfs, androidMonospace = false),
        )
    }

    @Test
    fun theCursorThemeStaysFlatdroidsHoweverItCame() {
        // Under its virtual package with the first Alpine program, by name from earlier setups.
        val world = setOf("flatpak", AlpineSetup.CURSORS_VIRTUAL, AlpineSetup.CURSORS, "kate")
        assertEquals(listOf("kate"), AlpinePrograms.userPackages(world))
        assertTrue(AlpineSetup.CURSORS !in AlpineSetup.PACKAGES)
    }
}
