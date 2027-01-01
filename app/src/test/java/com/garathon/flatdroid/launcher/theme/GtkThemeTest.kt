package com.garathon.flatdroid.launcher.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

class GtkThemeTest {
    @get:Rule val folder = TemporaryFolder()

    private val blue = 0x3584E4
    private val orange = 0xC2410C

    private fun gtk(): GResource {
        val file = folder.newFile().apply { writeBytes(GResourceTest.elf(GResourceTest.BUNDLE)) }
        return RandomAccessFile(file, "r").use { GResource.of(it.channel) }!!
    }

    @Test
    fun theBaseBecomesTheAccent() {
        assertEquals(orange, AccentTint(blue, orange).map(blue))
        assertEquals(blue, AccentTint(blue, blue).map(blue))
    }

    @Test
    fun shadesKeepTheirPlaceBetweenBlackAndWhite() {
        val tint = AccentTint(blue, orange)
        val lightness = listOf(0x030C17, 0x15539E, 0x1B6ACB, blue, 0x78ACED, 0xEBF3FC).map { Hsl.of(tint.map(it)).lightness }
        assertEquals(lightness.sorted(), lightness)
        assertTrue(lightness.first() < 0.1f)
        assertTrue(lightness.last() > 0.9f)
        for (shade in listOf(0x15539E, 0x78ACED)) assertEquals(Hsl.of(orange).hue, Hsl.of(tint.map(shade)).hue, 2f)
    }

    @Test
    fun graysAndOtherHuesStay() {
        val tint = AccentTint(blue, orange)
        for (rgb in listOf(0x000000, 0xFFFFFF, 0x2E3436, 0xCDC7C2, 0xE01B24, 0x33D17A, 0x7A59CA)) assertEquals(rgb, tint.map(rgb))
    }

    @Test
    fun aGrayAccentTakesTheColorAway() {
        assertEquals(0x808080, AccentTint(blue, 0x808080).map(blue))
        assertEquals(0f, Hsl.of(AccentTint(blue, 0x808080).map(0x1B6ACB)).saturation, 0f)
    }

    @Test
    fun hslBothWays() {
        for (rgb in listOf(0x000000, 0xFFFFFF, 0x3584E4, 0xC2410C, 0x00FF00, 0xFF00FF, 0x123456)) assertEquals(rgb, Hsl.of(rgb).rgb())
    }

    @Test
    fun everyWayAColorIsWritten() {
        val css = "a { color: #3584E4; border: 1px solid rgba(53, 132, 228, 0.5); background: rgb(53,132,228); outline-color: #cdc7c2; } #x3584e4aa {}"
        assertEquals(
            "a { color: #c2410c; border: 1px solid rgba(194, 65, 12, 0.5); background: rgb(194, 65, 12); outline-color: #cdc7c2; } #x3584e4aa {}",
            GtkTheme.recolor(css, AccentTint(blue, orange)),
        )
        assertEquals(css, GtkTheme.recolor(css, null))
    }

    @Test
    fun whatOnlyLooksLikeAColorStays() {
        val css = "#3584e #3584eg url(#a) rgb( rgba(53, 132) rgb(53, 132, 999) argb(53, 132, 228) border: 1px rgb"
        assertEquals(css, GtkTheme.recolor(css, AccentTint(blue, orange)))
        for (end in listOf("#3584e4", "rgb(53, 132, 228")) assertFalse(end in GtkTheme.recolor(end, AccentTint(blue, orange)))
    }

    @Test
    fun theStylesheetInTheAccent() {
        val sheet = GtkTheme.stylesheet(gtk(), null, orange, dark = false)!!
        assertTrue(sheet.startsWith("@define-color theme_selected_bg_color #c2410c;\n"))
        assertTrue("url(\"resource:///org/gtk/libgtk/theme/Adwaita/assets/x.png\")" in sheet)
        assertFalse("#3584e4" in sheet)
        assertTrue("menubar > menuitem:hover" in sheet)
    }

    @Test
    fun withoutAnAccentGtksBlueStays() {
        val sheet = GtkTheme.stylesheet(gtk(), null, null, dark = false)!!
        assertTrue("@define-color theme_selected_bg_color #3584e4;" in sheet)
        assertTrue("menubar > menuitem:hover" in sheet)
    }

    @Test
    fun noThemeWhenGtkHasNoStylesheet() {
        assertNull(GtkTheme.stylesheet(gtk(), null, orange, dark = true))
    }

    @Test
    fun aNameForEachAccent() {
        assertEquals("Flatdroid-00410c", GtkTheme.name(0x00410C))
        assertEquals("Flatdroid", GtkTheme.name(null))
    }
}
