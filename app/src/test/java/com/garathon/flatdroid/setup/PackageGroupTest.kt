package com.garathon.flatdroid.setup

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

    @Test
    fun aGroupIsAddedWhenItsProgramsAreThereAndUpdatesKeepIt() {
        val rootfs = tmp.newFolder("rootfs")
        assertFalse(PackageGroup.X11.addedIn(rootfs))
        assertEquals(AlpineSetup.PACKAGES, AlpineSetup.updateList(rootfs, androidMonospace = true))
        // An Alpine set up before X11 was left out of setup already has it.
        for (path in PackageGroup.X11.files) File(rootfs, path).apply { parentFile!!.mkdirs() }.writeText("")
        assertTrue(PackageGroup.X11.addedIn(rootfs))
        assertEquals(AlpineSetup.PACKAGES + listOf("tigervnc", "openbox"), AlpineSetup.updateList(rootfs, androidMonospace = true))
        File(rootfs, "usr/bin/foot").writeText("")
        assertEquals(
            AlpineSetup.PACKAGES + listOf("tigervnc", "openbox", "foot", AlpineSetup.CURSORS, PackageGroup.DEJAVU),
            AlpineSetup.updateList(rootfs, androidMonospace = false),
        )
        assertEquals(
            listOf(listOf("add") + AlpineSetup.PACKAGES, PackageGroup.X11.addArgs(true), PackageGroup.TERMINAL.addArgs(true)),
            AlpineSetup.updateAdds(rootfs, androidMonospace = true),
        )
    }

    @Test
    fun groupsAreAddedUnderTheirVirtualPackages() {
        assertEquals(listOf("add", "--virtual", ".flatdroid-terminal", "foot", AlpineSetup.CURSORS), PackageGroup.TERMINAL.addArgs(androidMonospace = true))
        val rootfs = tmp.newFolder("virtual")
        assertEquals(listOf(listOf("add") + AlpineSetup.PACKAGES), AlpineSetup.updateAdds(rootfs, androidMonospace = true))
        File(rootfs, "usr/bin/foot").apply { parentFile!!.mkdirs() }.writeText("")
        assertEquals(
            listOf(listOf("add") + AlpineSetup.PACKAGES, listOf("add", "--virtual", ".flatdroid-terminal", "foot", AlpineSetup.CURSORS, PackageGroup.DEJAVU)),
            AlpineSetup.updateAdds(rootfs, androidMonospace = false),
        )
    }

    @Test
    fun theCursorThemeStaysFlatdroidsHoweverItCame() {
        // Under its virtual package with the first Alpine program, by name from earlier setups.
        val world = setOf(AlpineSetup.CURSORS_VIRTUAL, AlpineSetup.CURSORS, "kate")
        assertEquals(listOf("kate"), com.garathon.flatdroid.alpine.programs.AlpinePrograms.userPackages(world))
        assertTrue(AlpineSetup.CURSORS !in AlpineSetup.PACKAGES)
    }
}
