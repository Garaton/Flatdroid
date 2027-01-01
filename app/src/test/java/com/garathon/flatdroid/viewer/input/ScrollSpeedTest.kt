package com.garathon.flatdroid.viewer.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollSpeedTest {
    private fun speed(saved: String? = null, qt: Boolean = false, rows: Int = 1000, power: Float = 0f, landscape: Boolean = false) =
        ScrollSpeed(saved).apply { switchesLayouts = qt; setup(rows, power, landscape) }

    private fun ScrollSpeed.drags(vararg values: Float) = values.forEach { measured(it, sure = true) }

    @Test
    fun startsAtTheToolkitsSpeedAndTheFirstDragReplacesIt() {
        val s = speed()
        assertEquals(1f, s.share, 0f)
        assertFalse(s.known)
        s.start(2.5f)
        assertEquals(2.5f, s.share, 0f)
        assertFalse(s.learnt)
        s.drags(1.4f)
        assertEquals(1.4f, s.share, 0f)
        assertTrue(s.learnt)
    }

    @Test
    fun laterDragsImproveItAndOneFarOffChangesNothing() {
        val s = speed()
        s.drags(1f, 1.1f, 0.9f, 1f)
        assertEquals(1f, s.share, 0.03f)
        val before = s.share
        s.drags(3f)
        assertEquals(before, s.share, 0f)
        // Measured again at once; a second one that agrees counts.
        assertTrue(s.measures())
        s.drags(3f)
        assertEquals(3f, s.share, 0f)
    }

    @Test
    fun aSettledSpeedIsMeasuredOnceASessionThenSeldom() {
        val s = speed()
        s.drags(1f, 1f, 1f, 1f)
        assertEquals(1, (1..10).count { s.measures() })
        val next = speed(s.saved())
        assertTrue(next.measures())
        next.drags(1f)
        assertFalse(next.measures())
        // A turn: its other orientation is to be learnt.
        next.setup(500, 0f, landscape = true)
        assertTrue(next.measures())
    }

    @Test
    fun aSpeedNothingCanBeMeasuredAtIsForgotten() {
        val s = speed()
        s.start(1.5f)
        s.drags(12f) // one drag lined up wrongly
        repeat(5) { s.measured(null, sure = false) }
        assertEquals(1.5f, s.share, 0f)
        assertFalse(s.learnt)
        // Not one that several drags gave.
        s.drags(2f, 2f)
        repeat(40) { s.measured(null, sure = false) }
        assertEquals(2f, s.share, 0f)
        assertFalse(s.measures())
        assertEquals(1, (1..10).count { s.measures() })
    }

    @Test
    fun eachOrientationKeepsItsOwnSpeedAndIsGuessedFromTheOther() {
        val s = speed()
        s.drags(2f, 2f)
        s.setup(500, 0f, landscape = true)
        assertEquals(2f, s.share, 0f)
        s.drags(1.2f)
        assertEquals(1.2f, s.share, 0f)
        s.setup(1000, 0f, landscape = false)
        assertEquals(2f, s.share, 0f)
        val next = speed(s.saved(), landscape = true, rows = 500)
        assertEquals(1.2f, next.share, 0.001f)
    }

    @Test
    fun aStepThatGrowsWithTheHeightIsMovedToTheFramesHeight() {
        val s = speed(power = 0.5f)
        s.start(2f, rows = 4000)
        assertEquals(1f, s.share, 0.001f)
        s.drags(3f)
        s.setup(250, 0.5f, landscape = false)
        assertEquals(1.5f, s.share, 0.001f)
    }

    @Test
    fun aQtAppsLayoutsAreToldApartByOneDrag() {
        val s = speed(qt = true)
        s.drags(1f, 1f, 1f, 1f, 2.5f)
        assertEquals(2.5f, s.share, 0f)
        s.drags(1.02f)
        assertEquals(1f, s.share, 0.03f)
        // One drag's layout, left again, was a fluke.
        assertEquals(2, s.saved().lines().size)
        assertTrue(s.measures())
        // Without halves that agree a new layout needs a second drag.
        s.measured(2.5f, sure = false)
        assertEquals(1f, s.share, 0.03f)
        s.measured(2.4f, sure = false)
        assertEquals(2.45f, s.share, 0.1f)
    }

    @Test
    fun aQtAppsSessionStartsInTheLayoutMostOftenFirst() {
        var kept: String? = null
        for (first in listOf(1f, 1f, 1f, 2.5f)) {
            val s = speed(kept, qt = true)
            s.drags(first, first, first, 2.5f, 2.5f)
            kept = s.saved()
        }
        assertEquals(1f, speed(kept, qt = true).share, 0.05f)
    }

    @Test
    fun keepsAtMostFourLayouts() {
        val s = speed(qt = true)
        for (v in listOf(0.5f, 1f, 2f, 4f, 8f)) s.drags(v, v, v)
        assertEquals(1 + 4, s.saved().lines().size)
        assertEquals(8f, s.share, 0f)
    }

    @Test
    fun whatMakesNoSenseIsLeftOut() {
        val s = speed()
        s.drags(40f, 0.01f)
        assertFalse(s.learnt)
        for (bad in listOf("", "x", "layouts=1\np=", "layouts=1\np=900 pr=1 pd=3 first=1", "layouts=1\np=NaN pd=2")) {
            assertEquals(bad, 1f, speed(bad).share, 0f)
        }
    }

    @Test
    fun readsTheSpeedsOfTheFormBefore() {
        val s = speed("unit=40.00 good=1.200 o=p last=1\np=1.500 pr=1000 ps pd=6 l=1.200 lr=480 ld=2 u=3.00", landscape = true, rows = 480)
        assertEquals(1.2f, s.share, 0f)
        s.setup(1000, 0f, landscape = false)
        assertEquals(1.5f, s.share, 0f)
    }
}
