package com.garathon.flatdroid.flatpak

import com.garathon.flatdroid.flatpak.tasks.FlatpakCommands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class InstalledAppsTest {
    @Test
    fun appIdsThatCouldBeOptionsOrPathsAreInvalid() {
        assertTrue(InstalledApps.isValidId("org.xfce.mousepad"))
        assertTrue(InstalledApps.isValidId("dev.bambosh.UnofficialHomestuckCollection"))
        assertTrue(InstalledApps.isValidId("com.github.johnfactotum.Foliate"))
        for (bad in listOf("", "mousepad", "-y.x", "--help.x", "a/b.c", "a..b", "a.b ", "../x.y", "a.b;rm")) {
            assertFalse(bad, InstalledApps.isValidId(bad))
        }
        // An Alpine program's ID is one Flatdroid keeps data for, but never one for Flatpak.
        assertTrue(InstalledApps.isValidId("alpine+htop"))
        assertFalse(InstalledApps.isFlatpakId("alpine+htop"))
        assertTrue(InstalledApps.isFlatpakId("org.xfce.mousepad"))
        assertEquals(null, InstalledApps.parseIds("org.xfce.mousepad alpine+htop"))
    }

    @Test
    fun severalIdsAreSplitOnWhitespace() {
        assertEquals(listOf("org.xfce.mousepad"), InstalledApps.parseIds(" org.xfce.mousepad "))
        assertEquals(listOf("org.xfce.mousepad", "org.kde.kcalc"), InstalledApps.parseIds("org.xfce.mousepad  org.kde.kcalc\torg.xfce.mousepad"))
        for (bad in listOf("", "   ", "org.xfce.mousepad --help.x", "org.xfce.mousepad mousepad")) {
            assertEquals(bad, null, InstalledApps.parseIds(bad))
        }
    }

    @Test
    fun commandsRefuseBadIds() {
        assertEquals(listOf(FlatpakCommands.FLATPAK, "--user", "install", "-y", "flathub", "org.kde.kcalc"), FlatpakCommands.install(listOf("org.kde.kcalc")))
        assertEquals(
            listOf(FlatpakCommands.FLATPAK, "--user", "install", "-y", "flathub", "org.kde.kcalc", "org.xfce.mousepad"),
            FlatpakCommands.install(listOf("org.kde.kcalc", "org.xfce.mousepad")),
        )
        assertEquals(
            listOf(FlatpakCommands.FLATPAK, "--user", "uninstall", "-y", "--no-related", "app/org.kde.kcalc/aarch64/stable", "runtime/org.kde.Platform/aarch64/6.9"),
            FlatpakCommands.uninstall(listOf(FlatpakRef("org.kde.kcalc", "aarch64", "stable")), listOf(FlatpakRef("org.kde.Platform", "aarch64", "6.9"))),
        )
        assertEquals(
            listOf(FlatpakCommands.FLATPAK, "--user", "install", "--reinstall", "-y", "flatpark", "app/org.ladybird.Ladybird/aarch64/stable"),
            FlatpakCommands.reinstall("flatpark", listOf("app/org.ladybird.Ladybird/aarch64/stable")),
        )
        for (refused in listOf({ FlatpakCommands.uninstall(listOf(FlatpakRef("--all", "aarch64", "stable")), emptyList()) }, { FlatpakCommands.reinstall("--system", listOf("org.kde.kcalc")) })) {
            try {
                refused()
                throw AssertionError("expected a refusal")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun repositoryCleanUpScriptParses() {
        val (sh, flag, script) = FlatpakCommands.cleanRepository
        assertEquals(listOf("/bin/sh", "-c"), listOf(sh, flag))
        val check = ProcessBuilder("/bin/sh", "-n", "-c", script).redirectErrorStream(true).start()
        assertEquals(check.inputStream.bufferedReader().readText(), 0, check.waitFor())
        assertTrue("grep -qxF \"deploy/${'$'}{ref#*:}\"" in script)
    }

    @Test
    fun desktopNamesPreferTheLocale() {
        val desktop = Keyfile.parse("[Desktop Entry]\nName=Text Editor\nName[de]=Texteditor\nName[pt_BR]=Editor de texto\n")
        assertEquals("Texteditor", InstalledApps.localizedName(desktop, Locale.GERMANY))
        assertEquals("Editor de texto", InstalledApps.localizedName(desktop, Locale.forLanguageTag("pt-BR")))
        assertEquals("Text Editor", InstalledApps.localizedName(desktop, Locale.JAPAN))
    }

    @Test
    fun iconsAreLookedUpByTheDesktopFilesNameFirst() {
        val id = "org.libreoffice.LibreOffice"
        assertEquals(listOf("$id.startcenter", id), InstalledApps.iconNames(Keyfile.parse("[Desktop Entry]\nIcon=$id.startcenter\n"), id))
        assertEquals(listOf(id), InstalledApps.iconNames(Keyfile.parse("[Desktop Entry]\nIcon=$id\n"), id))
        assertEquals(listOf(id), InstalledApps.iconNames(Keyfile.parse("[Desktop Entry]\nIcon=$id.png\n"), id))
        assertEquals(listOf(id), InstalledApps.iconNames(null, id))
        // Not the app's own: a path, another app's name, a name the ID only starts without a dot.
        for (other in listOf("/usr/share/x.png", "document-new", "org.kde.kcalc", "${id}Extra", "$id./../x")) {
            assertEquals(other, listOf(id), InstalledApps.iconNames(Keyfile.parse("[Desktop Entry]\nIcon=$other\n"), id))
        }
    }

    @Test
    fun terminalAppsAreToldFromTheirDesktopFile() {
        assertEquals(true, InstalledApps.runsInTerminal(Keyfile.parse("[Desktop Entry]\nName=A\nTerminal=true\n")))
        assertEquals(false, InstalledApps.runsInTerminal(Keyfile.parse("[Desktop Entry]\nName=A\nTerminal=false\n")))
        assertEquals(false, InstalledApps.runsInTerminal(Keyfile.parse("[Desktop Entry]\nName=A\n")))
    }
}
