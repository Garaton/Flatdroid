package com.garathon.flatdroid.viewer.input

import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ScrollFileTest {
    private fun file(): File = File(Files.createTempDirectory("scroll").toFile(), "org.xfce.mousepad.scroll")
    private val now = Executor { it.run() }

    @Test
    fun eachDisplayAndWayIsKeptUnderItsShortNameWithItsProfilesNumbered() {
        val file = file()
        val scroll = ScrollFile(file, now)
        scroll.toolkit = Toolkit.QT
        scroll.put("wayland", false, "unit=5.00 good=1.400 o=p last=2\np=1.400 pr=1020 u=1.00\np=0.940 pr=1020 u=2.00")
        scroll.put("x11", true, "unit=100.00 good=1.000 o=l last=1\nl=0.450 lr=1080 u=1.00")
        assertFalse(file.exists()) // written by save
        scroll.save()
        assertEquals(
            "qt\n" +
                "w.v=unit=5.00 good=1.400 o=p last=2\n" +
                "w.v.1=p=1.400 pr=1020 u=1.00\n" +
                "w.v.2=p=0.940 pr=1020 u=2.00\n" +
                "x.h=unit=100.00 good=1.000 o=l last=1\n" +
                "x.h.1=l=0.450 lr=1080 u=1.00\n",
            file.readText(),
        )
        val again = ScrollFile(file, now)
        assertEquals(Toolkit.QT, again.toolkit)
        assertEquals("unit=5.00 good=1.400 o=p last=2\np=1.400 pr=1020 u=1.00\np=0.940 pr=1020 u=2.00", again.speed("wayland", false))
        assertEquals("unit=100.00 good=1.000 o=l last=1\nl=0.450 lr=1080 u=1.00", again.speed("x11", true))
        assertNull(again.speed("xwayland", false))
        assertNull(File(file.path + ".new").takeIf { it.exists() })
    }

    @Test
    fun anotherToolkitDropsTheSpeedsAndAFirstOneKeepsThem() {
        val scroll = ScrollFile(file(), now)
        scroll.put("wayland", false, "unit=5.00 good=1.400 o=p last=1\np=1.400 pr=1020 u=1.00")
        scroll.toolkit = Toolkit.GTK3
        assertEquals("unit=5.00 good=1.400 o=p last=1\np=1.400 pr=1020 u=1.00", scroll.speed("wayland", false))
        scroll.toolkit = Toolkit.GTK3
        assertEquals("unit=5.00 good=1.400 o=p last=1\np=1.400 pr=1020 u=1.00", scroll.speed("wayland", false))
        scroll.toolkit = Toolkit.GTK4
        assertNull(scroll.speed("wayland", false))
        assertEquals("gtk4\n", scroll.text())
    }

    @Test
    fun profilesReadInTheirNumbersOrderAndUnknownLinesAreDropped() {
        val file = file()
        file.writeText("# a note\nxw.v.10=p=0.5 u=1\nxw.v=unit=5.00 o=p last=1\nxw.v.2=p=0.8 u=1\nsomething\nq.v=x\nxw.v.x=p=1\n")
        val scroll = ScrollFile(file, now)
        assertNull(scroll.toolkit)
        assertEquals("unit=5.00 o=p last=1\np=0.8 u=1\np=0.5 u=1", scroll.speed("xwayland", false))
        // Profiles without a head line are dropped too.
        file.writeText("w.h.1=p=1.0 u=1\n")
        assertNull(ScrollFile(file, now).speed("wayland", true))
    }

    @Test
    fun aSaveNotWrittenYetIsWhatTheNextSessionReads() {
        val file = file()
        val waiting = ArrayDeque<Runnable>()
        val later = Executor { waiting.addLast(it) }
        ScrollFile(file, later).apply { put("wayland", false, "unit=5.00 o=p last=1\np=1.400 u=1.00") }.save()
        assertFalse(file.exists())
        assertEquals("unit=5.00 o=p last=1\np=1.400 u=1.00", ScrollFile(file, now).speed("wayland", false))
        waiting.removeFirst().run()
        assertEquals("unit=5.00 o=p last=1\np=1.400 u=1.00", ScrollFile(file, now).speed("wayland", false))
    }

    @Test
    fun aSpeedReadBackFromTheFileIsTheSameSpeed() {
        val speed = ScrollSpeed().apply { switchesLayouts = true; start(2f) }
        speed.setup(540, 5f, landscape = false)
        repeat(ScrollSpeed.SETTLE_COUNT) { speed.measured(2f) }
        repeat(ScrollSpeed.SETTLE_COUNT) { speed.measured(0.97f, sure = true) }
        val file = file()
        ScrollFile(file, now).apply { put("wayland", true, speed.saved()) }.save()
        val back = ScrollSpeed(ScrollFile(file, now).speed("wayland", true))
        assertEquals(speed.saved(), back.saved())
        assertEquals(2, back.profileCount)
    }
}
