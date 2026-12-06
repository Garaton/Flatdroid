package com.garathon.flatdroid.viewer

import com.garathon.flatdroid.viewer.DisplayRefresh.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DisplayRefreshTest {
    @Test
    fun ratesGoUpToTheDisplaysFastest() {
        assertEquals(listOf(15, 30, 60), DisplayRefresh.frameRates(listOf(60), selected = 30))
        assertEquals(listOf(15, 30, 60, 90, 120), DisplayRefresh.frameRates(listOf(60, 90, 120), selected = 30))
        // Unknown: as a 60 Hz display.
        assertEquals(listOf(15, 30, 60), DisplayRefresh.frameRates(emptyList(), selected = 30))
        // A rate chosen on another device stays listed.
        assertEquals(listOf(15, 30, 60, 144), DisplayRefresh.frameRates(listOf(60), selected = 144))
        assertEquals(listOf(15, 30, 48), DisplayRefresh.frameRates(listOf(48), selected = 30))
    }

    private val at60 = Mode(1, 1080, 2400, 60f)
    private val at90 = Mode(2, 1080, 2400, 90f)
    private val at120 = Mode(3, 1080, 2400, 120f)
    private val smallAt120 = Mode(4, 720, 1600, 120f)

    @Test
    fun theSlowestModeFastEnoughOfTheSameSizeIsAskedFor() {
        val modes = listOf(at60, at90, at120, smallAt120)
        assertNull(DisplayRefresh.modeFor(modes, at60, 30))
        assertNull(DisplayRefresh.modeFor(modes, at60, 60))
        assertEquals(2, DisplayRefresh.modeFor(modes, at60, 90))
        assertEquals(3, DisplayRefresh.modeFor(modes, at60, 120))
        // None fast enough: the fastest.
        assertEquals(3, DisplayRefresh.modeFor(modes, at60, 144))
        // Already fast enough, or no other size's mode.
        assertNull(DisplayRefresh.modeFor(modes, at120, 90))
        assertNull(DisplayRefresh.modeFor(listOf(Mode(1, 720, 1600, 59.94f), smallAt120.copy(width = 800)), Mode(1, 720, 1600, 59.94f), 60))
    }
}
