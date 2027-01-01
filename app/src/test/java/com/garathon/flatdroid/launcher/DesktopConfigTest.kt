package com.garathon.flatdroid.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopConfigTest {
    @Test
    fun noMinimiseAndDarkModeForGtk() {
        val dark = DesktopConfig.gtkSettings(dark = true)
        assertTrue("gtk-decoration-layout=menu:maximize,close\n" in dark)
        assertTrue("gtk-application-prefer-dark-theme=1\n" in dark)
        assertTrue("gtk-application-prefer-dark-theme=0\n" in DesktopConfig.gtkSettings(dark = false))
    }

    @Test
    fun theCursorStopsBlinkingAfterThreeSeconds() {
        assertTrue("gtk-cursor-blink-timeout=3\n" in DesktopConfig.gtkSettings(dark = false))
    }

    @Test
    fun reducingMotionTurnsGtkAnimationsOff() {
        assertTrue("gtk-enable-animations" !in DesktopConfig.gtkSettings(dark = false))
        assertTrue("gtk-enable-animations=0\n" in DesktopConfig.gtkSettings(dark = false, reduceMotion = true))
    }

    @Test
    fun gtkThemeOnlyWhenThereIsOne() {
        assertTrue("gtk-theme-name=Flatdroid-c2410c\n" in DesktopConfig.gtkSettings(dark = true, theme = "Flatdroid-c2410c"))
        assertTrue("gtk-theme-name" !in DesktopConfig.gtkSettings(dark = true))
    }

    @Test
    fun theThemeAsAGSettingsDefault() {
        assertEquals("[org/gnome/desktop/interface]\ngtk-theme='Flatdroid-c2410c'\n", DesktopConfig.gsettingsDefaults("Flatdroid-c2410c"))
        assertEquals("", DesktopConfig.gsettingsDefaults(null))
    }

    @Test
    fun kdesBluesInTheAccentAndNothingElse() {
        val scheme = "[Colors:Button]\nBackgroundNormal=49,54,59\nDecorationFocus=61,174,233\n\n" +
            "[Colors:Selection]\nBackgroundAlternate=30,87,116\nBackgroundNormal=61,174,233\nForegroundNormal=252,252,252\n\n" +
            "[Colors:View]\nForegroundLink=29,153,243\nForegroundNegative=218,68,83\nForegroundVisited=155,89,182\n\n[General]\nColorScheme=Breeze\n"
        for (dark in listOf(true, false)) {
            val colors = DesktopConfig.kdeglobals(dark, scheme, 0xC2410C)!!.lines()
            assertTrue("BackgroundNormal=49,54,59" in colors)
            assertTrue("DecorationFocus=194,65,12" in colors)
            assertTrue("BackgroundNormal=194,65,12" in colors)
            assertTrue("ForegroundNormal=252,252,252" in colors)
            assertTrue("ForegroundNegative=218,68,83" in colors)
            assertTrue("ForegroundVisited=155,89,182" in colors)
            assertTrue("ColorScheme=Breeze" in colors)
            val (red, _, blue) = colors.first { it.startsWith("ForegroundLink=") }.substringAfter('=').split(',').map { it.toInt() }
            assertTrue(red > blue)
        }
    }

    @Test
    fun aSchemeWithoutSelectionColorsIsLeftAlone() {
        assertEquals("[General]\n", DesktopConfig.kdeglobals(true, "[General]\n", 0xC2410C))
        assertNull(DesktopConfig.kdeglobals(false, "[General]\n", 0xC2410C))
    }

    @Test
    fun kdeglobalsOnlyInDarkModeWithTheRuntimesScheme() {
        assertEquals("[General]\nColorScheme=BreezeDark\n", DesktopConfig.kdeglobals(true, "[General]\nColorScheme=BreezeDark\n"))
        assertNull(DesktopConfig.kdeglobals(false, "[General]\n"))
        assertNull(DesktopConfig.kdeglobals(true, null))
    }
}
