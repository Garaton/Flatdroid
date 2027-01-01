package com.garathon.flatdroid.alpine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestFilesTest {
    @Test
    fun resolvConfUsesNetworkServers() {
        assertEquals("nameserver 192.168.1.1\nnameserver 2001:db8::1\n", GuestFiles.resolvConf(listOf("192.168.1.1", "2001:db8::1")))
    }

    @Test
    fun resolvConfDropsScopesLinkLocalAndExtras() {
        val conf = GuestFiles.resolvConf(listOf("fe80::1%wlan0", "10.0.0.1", "2001:db8::2%rmnet0", "10.0.0.1", "10.0.0.2", "10.0.0.3"))
        assertEquals("nameserver 10.0.0.1\nnameserver 2001:db8::2\nnameserver 10.0.0.2\n", conf)
    }

    @Test
    fun resolvConfListsOnlyThePrivateDnsProviderWhenThereIsOne() {
        val conf = GuestFiles.resolvConf(listOf("10.0.0.1", "10.0.0.2"), preferred = listOf("2001:db8::53", "192.0.2.53", "198.51.100.53", "203.0.113.53"))
        assertEquals("nameserver 2001:db8::53\nnameserver 192.0.2.53\nnameserver 198.51.100.53\n", conf)
        // Without a provider (or none answering) the network's servers stay.
        assertEquals("nameserver 10.0.0.1\n", GuestFiles.resolvConf(listOf("10.0.0.1"), emptyList()))
    }

    @Test
    fun resolvConfFallsBackWhenNothingUsable() {
        assertEquals("nameserver 1.1.1.1\nnameserver 9.9.9.9\n", GuestFiles.resolvConf(emptyList()))
        assertEquals("nameserver 1.1.1.1\nnameserver 9.9.9.9\n", GuestFiles.resolvConf(listOf("fe80::1%wlan0")))
    }

    @Test
    fun flatpakLanguagesAreLanguageCodesPlusEnglish() {
        assertEquals("de;fr;en", GuestFiles.flatpakLanguages(listOf("de-DE", "fr-CA", "de-AT")))
        assertEquals("en", GuestFiles.flatpakLanguages(listOf("en-US", "en-GB")))
        assertEquals("pt;en", GuestFiles.flatpakLanguages(listOf("pt_BR", "und")))
        assertEquals("en", GuestFiles.flatpakLanguages(emptyList()))
    }

    @Test
    fun openboxMaximisesNormalWindowsAndKeepsDecorations() {
        val rc = GuestFiles.openboxRc()
        assertTrue("<maximized>yes</maximized>" in rc)
        assertTrue("type=\"normal\"" in rc)
        assertTrue("<decor>" !in rc)
        // No minimise button (I); the empty desktop brings minimised windows back, with no window list.
        assertTrue("<titleLayout>NLMC</titleLayout>" in rc)
        assertTrue("<context name=\"Root\"><mousebind button=\"Left\" action=\"Press\"><action name=\"ForEach\"><iconified>yes</iconified><then><action name=\"Focus\"/>" in rc)
        assertFalse("ShowMenu" in rc)
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(rc.byteInputStream())
        assertEquals(8 + 6, doc.getElementsByTagName("context").length)
    }

    @Test
    fun openboxWithoutTitleBarsUndecoratesNormalWindowsOnly() {
        val rc = GuestFiles.openboxRc(titleBars = false)
        assertTrue("<application class=\"*\" type=\"normal\"><maximized>yes</maximized><decor>no</decor></application>" in rc)
        javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(rc.byteInputStream())
    }

    @Test
    fun fakeStatHasOneLinePerCpuAndConsistentTotals() {
        val proc = GuestFiles.fakeProc(cpuCount = 8, kernelRelease = "5.15.0", kernelVersion = "#1 SMP", uptimeSeconds = 100, bootEpochSeconds = 1_700_000_000, capLastCap = 37)
        val stat = proc.getValue("/proc/stat").lines()
        val cpuLines = stat.filter { Regex("^cpu\\d+ ").containsMatchIn(it) }
        assertEquals(8, cpuLines.size)
        val total = stat.first().removePrefix("cpu").trim().split(' ').map { it.toLong() }
        val summed = cpuLines.map { l -> l.substringAfter(' ').split(' ').map { it.toLong() } }
            .reduce { a, b -> a.zip(b) { x, y -> x + y } }
        assertEquals(summed, total)
        assertTrue("btime 1700000000" in stat)
        assertTrue(proc.getValue("/proc/version").startsWith("Linux version 5.15.0 "))
        assertTrue(proc.keys.all { it.startsWith("/proc/") })
        assertEquals("37\n", proc.getValue("/proc/sys/kernel/cap_last_cap"))
        assertTrue(proc.keys.containsAll(GuestFiles.REAL_PROC))
        // No PCI devices: an empty list, which libpci reads as none.
        assertEquals("", proc.getValue(GuestFiles.PCI_DEVICES))
    }

    @Test
    fun bootIdLastsOneBoot() {
        val id = "6f1c2a52-3b0e-4d6a-9f3e-0a1b2c3d4e5f"
        val record = GuestFiles.bootIdRecord(1_700_000_000, id)
        assertEquals(id, GuestFiles.storedBootId(record, 1_700_000_000))
        assertEquals(id, GuestFiles.storedBootId(record, 1_700_000_002))
        assertEquals(id, GuestFiles.storedBootId(record, 1_699_999_998))
        // Another boot.
        assertEquals(null, GuestFiles.storedBootId(record, 1_700_000_600))
        assertEquals(null, GuestFiles.storedBootId(null, 1_700_000_000))
        assertEquals(null, GuestFiles.storedBootId("1700000000 not-an-id\n", 1_700_000_000))
        assertEquals(null, GuestFiles.storedBootId("garbage", 1_700_000_000))
        // With Android's boot count, the clock moving doesn't matter, and the count alone tells a new boot.
        val counted = GuestFiles.bootIdRecord(1_700_000_000, id, 12)
        assertEquals(id, GuestFiles.storedBootId(counted, 1_700_003_600, 12))
        assertEquals(null, GuestFiles.storedBootId(counted, 1_700_000_000, 13))
        // A record from before the count was stored: the boot time decides.
        assertEquals(id, GuestFiles.storedBootId(record, 1_700_000_001, 12))
    }

    @Test
    fun machineIdIsRandomHex() {
        val a = GuestFiles.machineId()
        assertTrue(Regex("^[0-9a-f]{32}\n$").matches(a))
        assertTrue(a != GuestFiles.machineId())
    }

    @Test
    fun labwcHasOnlyItsOwnKeysAndTakesTitleBarsOnlyFromMaximisedWindowsWithoutThem() {
        val rc = GuestFiles.labwcRc(titleBars = false)
        assertTrue("key=\"A-F4\"" in rc)
        assertFalse("<default/></keyboard>" in rc || "<keyboard><default" in rc)
        // A window that isn't maximised keeps its title bar, to be moved and maximised again.
        assertTrue("<maximizedDecoration>none</maximizedDecoration>" in rc)
        assertFalse("serverDecoration" in rc)
        assertFalse("maximizedDecoration" in GuestFiles.labwcRc(titleBars = true))
        // Every window but the ones named is maximised, also one without a type.
        val rule = rc.lines().single { "<windowRule " in it }
        assertTrue(rule.startsWith("<windowRule identifier=\"*\"><action name=\"If\"><query type=\"dialog\"/>"))
        assertTrue(rule.endsWith("<else><action name=\"Maximize\"/></else></action></windowRule>"))
        // A window let go near the top is maximized from a finger's reach, never snapped to a corner.
        assertTrue("<snapping><range inner=\"${GuestFiles.SNAP_RANGE}\" outer=\"${GuestFiles.SNAP_RANGE}\"/><cornerRange>0</cornerRange></snapping>" in rc)
        // The empty desktop only brings minimised windows back: no window list with its desktops, no default menu.
        assertFalse("client-list-combined-menu" in rc)
        assertTrue("<context name=\"Root\"><mousebind button=\"Left\" action=\"Press\"><action name=\"ForEach\"><query iconified=\"yes\"/><then><action name=\"Focus\"/>" in rc)
        assertTrue("<mousebind button=\"Right\" action=\"Press\"><action name=\"None\"/>" in rc)
        javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(rc.byteInputStream())
    }

    @Test
    fun openboxWearsLabwcsDefaultLook() {
        assert("<name>${GuestFiles.OPENBOX_THEME}</name>" in GuestFiles.openboxRc())
        assert("<name>" !in GuestFiles.labwcRc())
        assert("window.active.title.bg.color: #e1dedb" in GuestFiles.themerc(dark = false))
    }

    @Test
    fun darkAppsGetDarkDecorations() {
        val dark = GuestFiles.themerc(dark = true)
        assert("window.active.title.bg.color: #303030" in dark)
        assert("window.active.label.text.color: #ffffff" in dark)
        // The same keys either way: only the colours change.
        org.junit.Assert.assertEquals(
            GuestFiles.themerc(dark = false).lines().map { it.substringBefore(':') },
            dark.lines().map { it.substringBefore(':') },
        )
    }

    @Test
    fun interfaceSizesAreScales() {
        org.junit.Assert.assertEquals("1.00", com.garathon.flatdroid.session.helpers.SessionScript.scale(100))
        org.junit.Assert.assertEquals("1.25", com.garathon.flatdroid.session.helpers.SessionScript.scale(125))
        org.junit.Assert.assertEquals("2.00", com.garathon.flatdroid.session.helpers.SessionScript.scale(200))
        org.junit.Assert.assertEquals("0.75", com.garathon.flatdroid.session.helpers.SessionScript.scale(75))
        org.junit.Assert.assertEquals("0.50", com.garathon.flatdroid.session.helpers.SessionScript.scale(50))
    }

    @Test
    fun theTerminalRunsNothingTheAppAsksFor() {
        val ini = GuestFiles.footIni("Pokete\n[url]\nlaunch=/bin/sh", clipboard = false).lines()
        // A title can't add lines (or sections) of its own.
        assertTrue("title=Pokete[url]launch=/bin/sh" in ini)
        assertEquals(1, ini.count { it == "[url]" })
        for (line in listOf("utmp-helper=none", "osc52=disabled", "launch=/bin/true", "command=/bin/true", "spawn-terminal=none")) assertTrue(line, line in ini)
        // With the clipboard shared, the app may copy to it, never read it.
        assertTrue("osc52=copy-enabled" in GuestFiles.footIni("x", clipboard = true).lines())
        // The viewer's Paste key.
        assertTrue(GuestFiles.footIni("x", clipboard = true).lines().any { it.startsWith("clipboard-paste=") && "Shift+Insert" in it })
        val fonts = GuestFiles.terminalFonts("/run/flatdroid/android-fonts")
        assertTrue("<dir>/run/flatdroid/android-fonts</dir>" in fonts)
        assertTrue("<family>Droid Sans Mono</family>" in fonts)
    }
}
