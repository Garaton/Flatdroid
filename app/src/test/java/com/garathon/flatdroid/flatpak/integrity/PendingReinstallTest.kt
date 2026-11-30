package com.garathon.flatdroid.flatpak.integrity

import org.junit.Assert.assertEquals
import org.junit.Test

class PendingReinstallTest {
    private val app = PendingPackage("app/org.xfce.mousepad/aarch64/stable", changed = listOf("bin/mousepad", "share/a\tb\nc"), removed = listOf("share/x"))
    private val runtime = PendingPackage("runtime/org.gnome.Platform/aarch64/48", auto = false, missing = true)

    @Test
    fun theRecordReadsBackAsWritten() {
        assertEquals(listOf(app, runtime), PendingReinstall.parse(PendingReinstall.write(listOf(app, runtime))))
        assertEquals(emptyList<PendingPackage>(), PendingReinstall.parse(""))
        assertEquals("org.xfce.mousepad", app.name)
        assertEquals(true, app.isApp)
        assertEquals(false, runtime.isApp)
    }

    @Test
    fun aPackageKeepsTheRemoteItCameFrom() {
        val fromElsewhere = runtime.copy(origin = "flatpark")
        assertEquals(listOf(app, fromElsewhere), PendingReinstall.parse(PendingReinstall.write(listOf(app, fromElsewhere))))
        // A record written before origins were kept, and a name that could pass for an option.
        assertEquals(listOf(runtime), PendingReinstall.parse("ask\t${runtime.ref}\tmissing\n"))
        assertEquals(listOf(runtime), PendingReinstall.parse("ask\t${runtime.ref}\tmissing\tfrom=--system\n"))
    }

    @Test
    fun aLineThatNamesNoRefIsLeftOutWithItsPaths() {
        for (ref in listOf("--system", "app/-x/aarch64/stable", "app/org.xfce.mousepad", "app/../aarch64/stable", "other/a.b/aarch64/stable")) {
            assertEquals(ref, listOf(runtime), PendingReinstall.parse("auto\t$ref\nchanged\tbin/x\n" + PendingReinstall.write(listOf(runtime))))
        }
    }

    @Test
    fun packagesTakeThePlaceOfThoseWithTheirRef() {
        val asked = app.copy(auto = false, changed = emptyList())
        assertEquals(listOf(runtime, asked), PendingReinstall.with(listOf(app, runtime), listOf(asked)))
        assertEquals(listOf(runtime), PendingReinstall.without(listOf(app, runtime), listOf(app.ref)))
    }

    @Test
    fun installedAndUninstalledPackagesLeaveTheRecord() {
        assertEquals(listOf(runtime), PendingReinstall.withoutApps(listOf(app, runtime), listOf("org.xfce.mousepad")))
        assertEquals(emptyList<PendingPackage>(), PendingReinstall.withoutApps(listOf(app, runtime), listOf("org.xfce.mousepad"), listOf(runtime.ref)))
        // A runtime isn't an app of the same name.
        assertEquals(listOf(runtime), PendingReinstall.withoutApps(listOf(runtime), listOf("org.gnome.Platform")))
    }

    @Test
    fun aReinstallRecordsAgainOnlyWhatItDownloadedOrWhatIsGone() {
        val paths = IntegrityGuard.adoptedPaths(listOf("bin/a"), listOf("share/back", "share/gone")) { it != "share/gone" }
        assertEquals(listOf("bin/a", "share/gone"), paths)
    }
}
