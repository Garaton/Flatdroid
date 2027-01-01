package com.garathon.flatdroid.viewer.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

class ScrollChainTest {
    private val width = 64
    private val stride = width * 4
    private val rows = 200
    private val ms = 1_000_000L

    /** Lines of text, as in ScrollMeterTest: each line's strokes start and run as its own words do. */
    private fun text(y: Double, x: Int): Int {
        fun at(row: Int): Int {
            val line = Math.floorMod(row, 1_000_000) / 20
            val inLine = Math.floorMod(row, 20)
            val hash = (line * 0x9e3779b1.toInt()) ushr 8
            val start = hash % (width - 16)
            return if (inLine in 3..12 && x in start until start + 6 + (hash shr 8) % 10) 220 else 30
        }
        val r = floor(y).toInt()
        val f = y - r
        return (at(r) * (1 - f) + at(r + 1) * f).roundToInt()
    }

    /** The profile of a screen: a still bar of 20 rows on top, then the text from content row [first] on. */
    private fun screen(first: Double): IntArray {
        val pixels = ByteArray(rows * stride)
        for (y in 0 until rows) for (x in 0 until width) {
            val green = if (y < 20) 90 + y else text(first + y - 20, x)
            pixels[y * stride + x * 4 + 1] = green.toByte()
        }
        return IntArray(rows * ScrollMeter.BANDS).also { ScrollMeter.profile(pixels, stride, width, rows, it) }
    }

    /** [screen], with an item lit in part of the width (content rows 90 to 110), as an app shows the one under the pointer: it moves with the content. */
    private fun lit(first: Double): IntArray {
        val pixels = ByteArray(rows * stride)
        for (y in 0 until rows) for (x in 0 until width) {
            val green = if (y < 20) 90 + y else text(first + y - 20, x) + if ((first + y - 20).toInt() in 90 until 110 && x < 24) 40 else 0
            pixels[y * stride + x * 4 + 1] = green.toByte()
        }
        return IntArray(rows * ScrollMeter.BANDS).also { ScrollMeter.profile(pixels, stride, width, rows, it) }
    }

    /** [screen], with a tooltip drawn over rows 120 to 140 of the frame: it stays where it is drawn. */
    private fun tooltip(first: Double): IntArray {
        val pixels = ByteArray(rows * stride)
        for (y in 0 until rows) for (x in 0 until width) {
            val green = if (y < 20) 90 + y else if (y in 120 until 140 && x in 10 until 50) 0 else text(first + y - 20, x)
            pixels[y * stride + x * 4 + 1] = green.toByte()
        }
        return IntArray(rows * ScrollMeter.BANDS).also { ScrollMeter.profile(pixels, stride, width, rows, it) }
    }

    /** A frame whose content changed otherwise (another page): lines up with nothing. */
    private fun other(): IntArray = screen(500_000.0)

    @Test
    fun aDragGoingOnTellsItsSpeedOnceTwoReadingsAgree() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        val told = (1..20).map { frame ->
            chain.notch(2, frame * 16 * ms)
            chain.frame(screen(frame * 10.0), frame * 16 * ms + 5 * ms)
            chain.soFar()
        }
        assertNull(told[0])
        assertNull(told[1])
        assertTrue("$told", told.indexOfFirst { it != null } in 2..9)
        for (speed in told.filterNotNull()) assertEquals(5f, speed, 0.25f)
        // Another page: nothing is sure any more.
        chain.notch(2, 21 * 16 * ms)
        chain.frame(other(), 21 * 16 * ms + 5 * ms)
        assertNull(chain.soFar())
    }

    @Test
    fun severalNotchesAnsweredInOneJumpAreNotTakenForOne() {
        // 20 rows a frame for 2 notches, in a tall jump as a wheel notch's.
        val chain = ScrollChain(rows, screen(0.0), 0)
        val told = (1..20).mapNotNull { frame ->
            chain.notch(2, frame * 16 * ms)
            chain.frame(screen(frame * 20.0), frame * 16 * ms + 5 * ms)
            chain.soFar()
        }
        assertTrue(told.isNotEmpty())
        for (speed in told) assertEquals(10f, speed, 0.5f)
    }

    @Test
    fun wheelNotchesFarApartTellTheirJump() {
        // 40 rows a notch, answered a notch late.
        val chain = ScrollChain(rows, screen(0.0), 0)
        val told = (1..8).mapNotNull { i ->
            chain.notch(1, i * 100 * ms)
            chain.frame(screen((i - 1) * 40.0), i * 100 * ms + 5 * ms)
            chain.soFar()
        }
        assertTrue(told.isNotEmpty())
        for (speed in told) assertEquals(40f, speed, 1f)
    }

    @Test
    fun aDragFarLongerThanTheFrameIsMeasuredFrameToFrame() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        var at = 0.0
        for (frame in 1..30) {
            chain.notch(2, frame * 16 * ms)
            at += 9 + frame % 5 // uneven moves, 330 rows in all: more than the frame shows
            chain.frame(screen(at), frame * 16 * ms + 5 * ms)
        }
        val result = chain.finish()
        assertEquals(60, result.units)
        assertEquals(at.toInt(), result.moved)
    }

    @Test
    fun aFrameThatLinesUpWithNothingIsPassedOver() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        chain.notch(10, 0)
        chain.frame(screen(12.0), 16 * ms)
        chain.frame(other(), 32 * ms)
        chain.frame(screen(36.0), 48 * ms)
        assertEquals(36, chain.finish().moved)
    }

    @Test
    fun framesThatNeverLineUpAgainGiveNoValue() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        chain.notch(10, 0)
        chain.frame(screen(12.0), 16 * ms)
        repeat(ScrollChain.MAX_MISSED + 1) { chain.frame(other(), (32 + 16 * it) * ms) }
        val result = chain.finish()
        assertNull(result.moved)
        assertNull(result.skipped)
    }

    @Test
    fun theLastFrameMustLineUp() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        chain.notch(10, 0)
        chain.frame(screen(12.0), 16 * ms)
        chain.frame(other(), 32 * ms)
        assertNull(chain.finish().moved)
    }

    @Test
    fun notchesAfterTheContentStoppedTeachNothing() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        chain.notch(5, 0)
        chain.frame(screen(20.0), 30 * ms)
        chain.notch(5, 400 * ms) // the end of the page: nothing moved after it
        val result = chain.finish()
        assertNull(result.moved)
        assertEquals("the content stopped before the notches", result.skipped)
    }

    @Test
    fun aDragThatTurnsBackTeachesNothing() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        chain.notch(5, 0)
        chain.frame(screen(20.0), 30 * ms)
        chain.notch(-3, 40 * ms)
        assertEquals("the drag turned back", chain.finish().skipped)
    }

    /** A drag of [notches] at one a 10 ms, shown 30 ms later at [speed] rows a notch (then [later] for the second half), a frame every 16 ms. */
    private fun steadyDrag(notches: Int, speed: Double, later: Double = speed, profiledFrom: Long = 0L): ScrollChain.Result {
        val chain = ScrollChain(rows, screen(0.0), 0)
        var late = false
        var sent = 0
        var t = 0L
        var shownNotches = 0
        var moved = 0.0
        val end = (notches * 10 + 100) * ms
        while (t <= end) {
            if (t % (10 * ms) == 0L && sent < notches) {
                chain.notch(1, t)
                sent++
            }
            if (t % (16 * ms) == 0L && t > 0) {
                val shown = (((t - 30 * ms) / (10 * ms)).toInt() + 1).coerceIn(0, notches)
                while (shownNotches < shown) {
                    moved += if (shownNotches < notches / 2) speed else later
                    shownNotches++
                }
                if (t < profiledFrom) late = true else chain.frame(screen(moved), t, late).also { late = false }
            }
            t += 2 * ms
        }
        return chain.finish()
    }

    @Test
    fun theHalvesOfASteadyDragAgree() {
        val result = steadyDrag(40, speed = 5.0)
        assertEquals(200, result.moved)
        val halves = assertNotNullAnd(result.halves)
        assertEquals(5f, halves.first, 0.25f)
        assertEquals(5f, halves.second, 0.25f)
    }

    @Test
    fun halvesFollowTheAppsLagAtTheEndWhenTheFirstFramesWerentLookedAt() {
        // The first frame profiled already shows the content moved: when it started is unknown.
        // (Taken from there, the lag would be 48 ms, not 32: halves of 5.36 and 4.6.)
        val result = steadyDrag(41, speed = 5.0, profiledFrom = 64 * ms)
        assertEquals(205, result.moved)
        val halves = assertNotNullAnd(result.halves)
        assertEquals(5f, halves.first, 0.25f)
        assertEquals(5f, halves.second, 0.25f)
    }

    @Test
    fun aMoveBeyondWhatTheNotchesCanHaveMovedIsNotLookedFor() {
        val chain = ScrollChain(rows, screen(0.0), 0, perNotch = 4f)
        chain.notch(2, 0)
        chain.frame(screen(30.0), 16 * ms) // 30 rows from 2 notches of at most 4: passed over
        chain.notch(8, 20 * ms)
        chain.frame(screen(36.0), 32 * ms)
        val result = chain.finish()
        assertEquals(36, result.moved)
        assertEquals(2, result.wide)
    }

    @Test
    fun aDragLongerThanTheFrameWhoseHalvesDisagreeGivesNoValue() {
        // Nothing else confirms the sum: the first and last frames share no content.
        val result = steadyDrag(40, speed = 4.0, later = 6.0)
        assertNull(result.halves)
        assertNull(result.moved)
        assertNull(result.skipped)
    }

    @Test
    fun aDragWithinTheFrameIsConfirmedByItsFirstAndLastFrames() {
        val result = steadyDrag(16, speed = 4.0, later = 6.0)
        assertNull(result.halves)
        assertEquals(80, result.moved)
    }

    @Test
    fun aDragWhoseAppLitTheItemUnderThePointerFirstIsMeasuredFromTheLitFrame() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        chain.notch(1, 0)
        chain.frame(lit(0.0), 16 * ms) // the app answers the touch before the scroll
        for (frame in 1..9) {
            chain.notch(1, frame * 16 * ms)
            chain.frame(lit(frame * 5.0), frame * 16 * ms + 20 * ms)
        }
        val result = chain.finish()
        assertEquals(10, result.units)
        assertEquals(45, result.moved)
        assertTrue(result.whole)
    }

    @Test
    fun aTooltipShownOrHiddenOverStillContentIsNoMove() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        chain.notch(10, 0)
        chain.frame(screen(20.0), 16 * ms)
        chain.frame(tooltip(20.0), 32 * ms) // shown as the content stops
        chain.frame(screen(20.0), 300 * ms) // and hidden
        assertEquals(20, chain.finish().moved)
    }

    @Test
    fun anAppMovingInStepsOfSeveralNotchesIsMeasuredThroughItsMoves() {
        // 30 lines a step for each 10 notches, its frames read a little after; the last notches add up to no step.
        val chain = ScrollChain(rows, screen(0.0), 0)
        var sent = 0
        for (tick in 1..34) {
            chain.notch(2, tick * 16 * ms)
            sent += 2
            if (tick % 3 == 0) chain.frame(screen(sent / 10 * 30.0), tick * 16 * ms + 5 * ms)
        }
        chain.frame(screen(sent / 10 * 30.0), 900 * ms)
        val result = chain.finish()
        val perNotch = result.moved!!.toFloat() / result.units
        assertTrue("$perNotch", abs(perNotch - 3f) <= 0.15f)
    }

    @Test
    fun aShortScreensFourStepsAreEnough() {
        // A notch every 33 ms, a step of 20 lines shown after the 7th, 17th, 27th and 37th of 38
        // (a recorded drag's): the first step's notches look like a lag of about 220 ms, so the drag
        // seems to stop at the content's end.
        val chain = ScrollChain(rows, screen(0.0), 0)
        val stepsAt = listOf(7, 17, 27, 37)
        for (n in 1..38) {
            chain.notch(1, n * 33 * ms)
            if (n in stepsAt) chain.frame(screen((stepsAt.indexOf(n) + 1) * 20.0), n * 33 * ms + 20 * ms)
        }
        chain.frame(screen(80.0), 1_900 * ms)
        val result = chain.finish()
        val perNotch = result.moved!!.toFloat() / result.units
        assertTrue("$perNotch", abs(perNotch - 2f) <= 0.1f)
    }

    @Test
    fun aShortDragHasNoHalves() {
        val result = steadyDrag(6, speed = 5.0)
        assertNull(result.halves)
        assertEquals(30, result.moved)
    }

    private fun <T> assertNotNullAnd(value: T?): T {
        assertNotNull(value)
        return value!!
    }

    @Test
    fun aDragThatLosesTheContentCountsUpToItsLastSureFrame() {
        // 2 notches every 16 ms shown 32 ms later at 4 rows a notch, then the page changes for good.
        val chain = ScrollChain(rows, screen(0.0), 0)
        for (frame in 1..20) chain.notch(2, frame * 16 * ms)
        for (frame in 3..12) chain.frame(screen((frame - 2) * 8.0), frame * 16 * ms + 2 * ms)
        repeat(ScrollChain.MAX_MISSED + 1) { chain.frame(other(), (13 + it) * 16 * ms + 2 * ms) }
        val result = chain.finish()
        assertEquals(true, result.partial)
        assertEquals(80, result.moved)
        assertEquals(20, result.units)
    }

    @Test
    fun aDragThatReachesTheEndCountsUpToTheFrameBeforeItStopped() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        for (frame in 1..20) chain.notch(2, frame * 16 * ms)
        for (frame in 3..12) chain.frame(screen((frame - 2) * 8.0), frame * 16 * ms + 2 * ms)
        // The end of the page: the last move falls short, and notches go on for long after.
        chain.frame(screen(83.0), 13 * 16 * ms + 2 * ms)
        for (frame in 21..40) chain.notch(2, frame * 16 * ms)
        val result = chain.finish()
        assertEquals(true, result.partial)
        assertEquals(80, result.moved)
        assertEquals(20, result.units)
    }

    @Test
    fun anAppThatLagsBehindItsNotchesStillShowsWhereItReachedTheEnd() {
        // Shown 150 ms after its notches (an animated scroll), 4 rows a notch, and its end 120 rows on:
        // the content stops 100 ms before the last notch, which it would show 150 ms after.
        val chain = ScrollChain(rows, screen(0.0), 0)
        for (frame in 1..30) chain.notch(2, frame * 16 * ms)
        for (frame in 1..45) {
            val t = frame * 16 * ms
            val shown = (((t - 150 * ms) / (16 * ms)).toInt()).coerceIn(0, 30) * 2
            chain.frame(screen(minOf(shown * 4.0, 120.0)), t)
        }
        val result = chain.finish()
        assertEquals(true, result.partial)
        assertEquals(4f, assertNotNullAnd(result.moved).toFloat() / result.units, 0.3f)
    }

    @Test
    fun aShortLostDragStillGivesNoValue() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        chain.notch(4, 0)
        chain.frame(screen(16.0), 30 * ms)
        repeat(ScrollChain.MAX_MISSED + 1) { chain.frame(other(), (50 + 16 * it) * ms) }
        assertNull(chain.finish().moved)
    }

    @Test
    fun framesTornOnTheWayAreMeasuredWhereTheContentSettled() {
        // 3 notches, the content drawn halfway in every frame of the animation, then still 90 rows on.
        val chain = ScrollChain(rows, screen(0.0), 0)
        chain.notch(3, 0)
        for (frame in 1..ScrollChain.MAX_MISSED + 3) chain.frame(other(), frame * 16 * ms)
        chain.frame(screen(90.0), 200 * ms)
        val result = chain.finish()
        assertEquals(true, result.settled)
        assertEquals(90, result.moved)
        assertEquals(3, result.units)
    }

    /** A frame drawn in pieces: [top]'s content above row [split], [rest]'s below it. */
    private fun pieces(top: Double, rest: Double, split: Int = 90): IntArray =
        screen(top).copyOf(split * ScrollMeter.BANDS) + screen(rest).let { it.copyOfRange(split * ScrollMeter.BANDS, it.size) }

    @Test
    fun aMoveDrawnInTwoPiecesCountsOnce() {
        // 20 notches of 12 rows, more than the frame shows: each move's top is drawn a frame before the rest.
        val chain = ScrollChain(rows, screen(0.0), 0)
        for (i in 1..20) {
            val at = i * 32L
            chain.notch(1, at * ms)
            chain.frame(pieces(i * 12.0, (i - 1) * 12.0), (at + 5) * ms)
            chain.frame(screen(i * 12.0), (at + 21) * ms)
        }
        val result = chain.finish()
        assertEquals(20, result.units)
        assertEquals(240, result.moved)
    }

    @Test
    fun aPieceStillMissingWhenTheNextMoveStartsCountsOnce() {
        // Every other frame holds the end of one move and the start of the next.
        val chain = ScrollChain(rows, screen(0.0), 0)
        for (i in 1..20) {
            val at = i * 32L
            chain.notch(1, at * ms)
            if (i % 2 == 1) chain.frame(pieces(i * 12.0, (i - 1) * 12.0), (at + 5) * ms)
            else {
                chain.frame(pieces(i * 12.0, (i - 1) * 12.0), (at + 5) * ms)
                chain.frame(screen(i * 12.0), (at + 21) * ms)
            }
        }
        assertEquals(240, chain.finish().moved)
    }

    @Test
    fun contentThatSettledAFewLinesOnGivesNoValue() {
        // Too small a move to tell from a part that changed otherwise.
        val chain = ScrollChain(rows, screen(0.0), 0)
        chain.notch(2, 0)
        for (frame in 1..ScrollChain.MAX_MISSED + 3) chain.frame(other(), frame * 16 * ms)
        chain.frame(screen(1.0), 200 * ms)
        assertNull(chain.finish().moved)
    }

    @Test
    fun contentThatNeverSettlesOnItsLinesGivesNoValue() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        chain.notch(3, 0)
        for (frame in 1..ScrollChain.MAX_MISSED + 3) chain.frame(other(), frame * 16 * ms)
        assertNull(chain.finish().moved)
    }

    @Test
    fun oneWheelNotchIsMeasured() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        chain.notch(1, 0)
        chain.frame(screen(12.0), 30 * ms)
        chain.frame(screen(30.0), 60 * ms)
        val result = chain.finish()
        assertEquals(1, result.units)
        assertEquals(30, result.moved)
    }

    @Test
    fun theChainKnowsWhenTheContentLastChanged() {
        val chain = ScrollChain(rows, screen(0.0), 0)
        chain.notch(1, 0)
        chain.frame(screen(12.0), 30 * ms)
        chain.frame(screen(30.0), 60 * ms)
        chain.frame(screen(30.0), 90 * ms) // the same again: still
        assertEquals(60 * ms, chain.changedAt)
        assertEquals(30 * ms, chain.longestGap) // from the first change to the next
    }
}
