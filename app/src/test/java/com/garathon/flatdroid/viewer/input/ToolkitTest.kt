package com.garathon.flatdroid.viewer.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ToolkitTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun gtkVersionsAreTold() {
        assertEquals(Toolkit.GTK3, Toolkit.detect(sequenceOf("libgtk-3.so.0", "libglib-2.0.so.0")))
        assertEquals(Toolkit.GTK4, Toolkit.detect(sequenceOf("libgtk-4.so.1")))
    }

    @Test
    fun flutterInItsGtkWindowIsFlutter() {
        assertEquals(Toolkit.FLUTTER, Toolkit.detect(sequenceOf("libgtk-3.so.0", "libflutter_linux_gtk.so", "libapp.so")))
        assertEquals(false, Toolkit.scrollsByHeight(Toolkit.FLUTTER, waylandSteps = false))
        assertNull(Toolkit.heightPower(Toolkit.FLUTTER, waylandSteps = false))
    }

    @Test
    fun browsersThatLoadGtkForDialogsAreTheirOwn() {
        assertEquals(Toolkit.GECKO, Toolkit.detect(sequenceOf("libgtk-3.so.0", "libxul.so")))
        assertEquals(Toolkit.CHROMIUM, Toolkit.detect(sequenceOf("libgtk-3.so.0", Toolkit.CHROMIUM_PROCESS)))
    }

    @Test
    fun qtAppsAreQtWithOrWithoutTheirWebEngine() {
        assertEquals(Toolkit.QT, Toolkit.detect(sequenceOf("libQt6Gui.so.6")))
        assertEquals(Toolkit.QT, Toolkit.detect(sequenceOf("libQt6Gui.so.6", "libQt6WebEngineCore.so.6", Toolkit.CHROMIUM_PROCESS)))
    }

    @Test
    fun anAppWithNoneOfThemHasNoToolkit() {
        assertNull(Toolkit.detect(sequenceOf("libX11.so.6", "libc.so.6")))
    }

    @Test
    fun javaWithSwingsGtkLookIsJava() {
        assertEquals(Toolkit.JAVA, Toolkit.detect(sequenceOf("libjvm.so", "libawt_xawt.so", "libgtk-3.so.0")))
        assertNull(Toolkit.detect(sequenceOf("libjvm.so", "libawt_headless.so")))
    }

    @Test
    fun toolkitsOverGtkAreTheirOwnAndGtk2ScrollsAsGtk3() {
        assertEquals(Toolkit.WX, Toolkit.detect(sequenceOf("libwx_gtk3u_core-3.2.so.0", "libgtk-3.so.0")))
        assertEquals(Toolkit.EFL, Toolkit.detect(sequenceOf("libelementary.so.1")))
        assertEquals(Toolkit.FLTK, Toolkit.detect(sequenceOf("libfltk.so.1.3", "libgtk-3.so.0")))
        assertEquals(Toolkit.TK, Toolkit.detect(sequenceOf("libtk8.6.so")))
        assertEquals(Toolkit.TK, Toolkit.detect(sequenceOf("libtcl9tk9.0.so")))
        assertEquals(Toolkit.GTK2, Toolkit.detect(sequenceOf("libgtk-x11-2.0.so.0")))
        assertEquals(Toolkit.heightPower(Toolkit.GTK3, waylandSteps = false), Toolkit.heightPower(Toolkit.GTK2, waylandSteps = false))
    }

    @Test
    fun sdlIsAToolkitOnlyWithoutAnother() {
        assertEquals(Toolkit.SDL, Toolkit.detect(sequenceOf("libSDL2-2.0.so.0", "libc.so.6")))
        assertEquals(Toolkit.QT, Toolkit.detect(sequenceOf("libSDL2-2.0.so.0", "libQt6Gui.so.6")))
    }

    @Test
    fun onlyJavaOnX11ScrollsSidewaysByShift() {
        assertEquals(true, Toolkit.sidewaysByShift(Toolkit.JAVA, "xwayland"))
        assertEquals(true, Toolkit.sidewaysByShift(Toolkit.JAVA, "x11"))
        assertEquals(false, Toolkit.sidewaysByShift(Toolkit.JAVA, "wayland"))
        assertEquals(false, Toolkit.sidewaysByShift(Toolkit.GTK3, "xwayland"))
        assertEquals(false, Toolkit.sidewaysByShift(null, "x11"))
    }

    /**
     * A 64-bit little-endian shared library named [soname] (none: null) that [needs] libraries: one
     * loaded segment, a dynamic section and its strings.
     */
    private fun library(soname: String?, needs: List<String> = emptyList()): ByteArray {
        val names = listOfNotNull(soname) + needs
        val offsets = names.runningFold(1) { at, name -> at + name.length + 1 }
        val strings = byteArrayOf(0) + names.flatMap { (it + "\u0000").toByteArray().toList() }.toByteArray()
        val entries = 1 + names.size + 1
        val phoff = 64
        val dynamicAt = phoff + 2 * 56
        val strtabAt = dynamicAt + entries * 16
        val size = strtabAt + strings.size
        val vaddr = 0x10000L
        val b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0, 0x464c457f).put(4, 2).put(5, 1).put(6, 1)
        b.putLong(0x20, phoff.toLong()).putShort(0x36, 56).putShort(0x38, 2)
        // PT_LOAD over the whole file at vaddr; PT_DYNAMIC.
        b.putInt(phoff, 1).putLong(phoff + 8, 0).putLong(phoff + 16, vaddr).putLong(phoff + 32, size.toLong())
        b.putInt(phoff + 56, 2).putLong(phoff + 56 + 8, dynamicAt.toLong()).putLong(phoff + 56 + 32, entries * 16L)
        b.putLong(dynamicAt, 5).putLong(dynamicAt + 8, vaddr + strtabAt) // DT_STRTAB
        names.forEachIndexed { i, _ ->
            val tag = if (i == 0 && soname != null) 14L else 1L // DT_SONAME, DT_NEEDED
            b.putLong(dynamicAt + 16 * (i + 1), tag).putLong(dynamicAt + 16 * (i + 1) + 8, offsets[i].toLong())
        }
        b.position(strtabAt)
        b.put(strings)
        return b.array()
    }

    @Test
    fun aLibraryIsKnownByItsOwnNameUnderAnyFileName() {
        val file = folder.newFile(".l2s.0109b73fe7ebee5df42786746b1c7e8e.file0001.0003")
        file.writeBytes(library("libgtk-4.so.1"))
        assertEquals("libgtk-4.so.1", ElfName.soname(file))
        val data = folder.newFile(".l2s.17e3231514ec626f.file0001.0002")
        data.writeBytes(ByteArray(200) { it.toByte() })
        assertNull(ElfName.soname(data))
    }

    @Test
    fun anExecutableIsElfWithoutAName() {
        val file = folder.newFile(".l2s.9d6b62283959771e.file0001")
        file.writeBytes(library(null))
        assertEquals(ElfName.Elf(null), ElfName.read(file))
        // A Python module needs Tk by the name Tk was linked as: Tk's library has no soname.
        val module = folder.newFile(".l2s.2a7c55c1.file0001")
        module.writeBytes(library(null, listOf("libtk8.6.so", "libtcl8.6.so", "libc.so.6")))
        assertEquals(ElfName.Elf(null, listOf("libtk8.6.so", "libtcl8.6.so", "libc.so.6")), ElfName.read(module))
        // A library's own name is enough: what it needs is loaded under names of its own.
        val named = folder.newFile(".l2s.5e1d.file0001")
        named.writeBytes(library("libgtk-3.so.0", listOf("libglib-2.0.so.0")))
        assertEquals(ElfName.Elf("libgtk-3.so.0"), ElfName.read(named))
        val data = folder.newFile("fonts.cache")
        data.writeBytes(ByteArray(200) { it.toByte() })
        assertNull(ElfName.read(data))
    }

    @Test
    fun fltkLinkedIntoTheExecutableCountsAsItsLibrary() {
        assertEquals(Toolkit.FLTK, Toolkit.detect(sequenceOf("libgtk-3.so.0", "libX11.so.6")) { true })
        assertEquals(Toolkit.FLTK, Toolkit.detect(sequenceOf("libX11.so.6")) { true })
        assertEquals(Toolkit.GTK3, Toolkit.detect(sequenceOf("libgtk-3.so.0")) { false })
        // Asked only where FLTK would win.
        assertEquals(Toolkit.QT, Toolkit.detect(sequenceOf("libQt6Gui.so.6")) { error("not asked") })
    }

    @Test
    fun fltkIsFoundAcrossReadChunks() {
        val marker = "fltk.org".toByteArray()
        for (at in listOf(0, 64 * 1024 - 3, 64 * 1024, 200_000)) {
            val bytes = ByteArray(300_000)
            marker.copyInto(bytes, at)
            assertEquals(true, FltkInside.found(bytes.inputStream()))
        }
        assertEquals(false, FltkInside.found(ByteArray(300_000).also { "fltk.or".toByteArray().copyInto(it, 64 * 1024 - 3) }.inputStream()))
        val file = folder.newFile("polishedmap")
        file.writeBytes(ByteArray(1000) + marker)
        assertEquals(true, FltkInside.found(file))
    }

    @Test
    fun everyToolkitStartsOnEveryDisplayBothWays() {
        for (toolkit in Toolkit.entries) for (display in listOf("wayland", "xwayland", "x11")) for (across in listOf(false, true)) {
            val start = Toolkit.start(toolkit, display, across) ?: error("$toolkit $display $across")
            assertEquals(start, ScrollSpeed().apply { start(start) }.share, 0f) // plausible: taken
        }
        assertEquals(0.2f, Toolkit.start(Toolkit.GECKO, "x11", across = true))
        assertNull(Toolkit.start(Toolkit.GECKO, "vnc"))
    }

    @Test
    fun aToolkitsSpeedIsOnlyWhereAnAppWithoutOneStarts() {
        val fresh = ScrollSpeed()
        fresh.start(1.35f)
        assertEquals(1.35f, fresh.share, 0f)
        assertEquals(true, fresh.measuring)
        val saved = ScrollSpeed("unit=5.00 good=0.900 o=p last=1\np=0.900 pr=1020 u=1.00")
        saved.start(1.35f)
        assertEquals(0.9f, saved.share, 0f)
    }

    @Test
    fun onlySomeToolkitsScrollByTheirHeight() {
        assertEquals(true, Toolkit.scrollsByHeight(Toolkit.GTK3, waylandSteps = true))
        assertEquals(true, Toolkit.scrollsByHeight(null, waylandSteps = true))
        assertEquals(false, Toolkit.scrollsByHeight(Toolkit.GTK4, waylandSteps = true))
        assertEquals(true, Toolkit.scrollsByHeight(Toolkit.GTK4, waylandSteps = false))
        assertEquals(true, Toolkit.scrollsByHeight(Toolkit.QT, waylandSteps = true))
        assertEquals(true, Toolkit.scrollsByView(Toolkit.QT))
        for (t in listOf(Toolkit.GECKO, Toolkit.CHROMIUM, Toolkit.GTK3, Toolkit.GTK4, null)) assertEquals(false, Toolkit.scrollsByView(t))
        for (t in listOf(Toolkit.GECKO, Toolkit.CHROMIUM)) assertEquals(false, Toolkit.scrollsByHeight(t, waylandSteps = false))
        assertEquals(3, Toolkit.layouts(Toolkit.QT, "wayland", across = false).size)
        assertEquals(0.21f, Toolkit.layouts(Toolkit.QT, "x11", across = true).first())
        for (t in listOf(Toolkit.GTK3, Toolkit.GECKO, null)) assertEquals(emptyList<Float>(), Toolkit.layouts(t, "wayland", across = false))
        assertEquals(2f / 3, Toolkit.heightPower(Toolkit.GTK3, waylandSteps = true))
        assertEquals(2f / 3, Toolkit.heightPower(Toolkit.GTK4, waylandSteps = false))
        assertNull(Toolkit.heightPower(Toolkit.GTK4, waylandSteps = true))
        for (t in listOf(Toolkit.QT, null)) assertNull(Toolkit.heightPower(t, waylandSteps = false))
    }

    @Test
    fun onlyQtsDisplaysDifferByAFactor() {
        assertEquals(0.55f / 1.4f, Toolkit.displayFactor(Toolkit.QT, "wayland", "x11", across = false)!!, 0.001f)
        assertEquals(1.2f / 0.45f, Toolkit.displayFactor(Toolkit.QT, "x11", "wayland", across = true)!!, 0.001f)
        assertEquals(null, Toolkit.displayFactor(Toolkit.GECKO, "wayland", "x11", across = false))
        assertEquals(null, Toolkit.displayFactor(Toolkit.QT, "wayland", "wayland", across = false))
    }
}
