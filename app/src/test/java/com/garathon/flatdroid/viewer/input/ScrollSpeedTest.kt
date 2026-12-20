package com.garathon.flatdroid.viewer.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class ScrollSpeedTest {
    @Test
    fun startsAtTheTypicalUnitAndMeasures() {
        val speed = ScrollSpeed()
        assertEquals(1f, speed.share, 0f)
        assertTrue(speed.measuring)
    }

    @Test
    fun threeAgreeingMeasurementsSettleIt() {
        val speed = ScrollSpeed()
        speed.measured(1.8f)
        speed.measured(1.9f)
        assertTrue(speed.measuring)
        speed.measured(1.85f)
        assertFalse(speed.measuring)
        assertEquals(1.85f, speed.share, 0.01f)
    }

    @Test
    fun oneDragGivesASpeedLaterOnesImproveAndOneOutlierMovesLittle() {
        val speed = ScrollSpeed()
        speed.measured(0.6f) // replaces the starting guess
        assertEquals(0.6f, speed.share, 0f)
        speed.measured(0.9f) // two: their mean
        assertEquals(0.75f, speed.share, 0.001f)
        speed.measured(0.62f) // three: the middle one
        assertEquals(0.62f, speed.share, 0f)
    }

    @Test
    fun aSpeedThatKeepsLearningNeverSettlesAndFollowsANewLayout() {
        val speed = ScrollSpeed("unit=5.00 good=0.800 o=p last=1\np=0.800 pr=1020 ps u=1.00")
        speed.keepsLearning = true
        assertFalse(speed.settled)
        repeat(5) { speed.measured(0.8f) }
        assertTrue(speed.measures())
        repeat(3) { speed.measured(0.5f) } // a pane half as wide
        assertEquals(0.5f, speed.share, 0.001f)
    }

    @Test
    fun aMeasurementFarOffWaitsForAnotherFarOffTheSameWay() {
        fun measured() = ScrollSpeed().apply { measured(1f) }
        val speed = measured()
        speed.measured(0.1f) // one drag lined up wrongly, say
        assertEquals(1f, speed.share, 0f)
        speed.measured(1.05f)
        speed.measured(0.1f) // the held one was dropped by the measurement between
        assertEquals(1f, speed.share, 0.06f)
        val learnt = measured()
        learnt.measured(0.1f)
        learnt.measured(0.105f) // two drags agree: both count, the middle of the three
        assertEquals(0.105f, learnt.share, 0.001f)
        val spread = measured()
        spread.measured(2.27f)
        spread.measured(0.3f) // far the other way: held instead
        assertEquals(1f, spread.share, 0f)
        spread.measured(0.4f) // far the same way as the held one: both count
        assertEquals(0.4f, spread.share, 0.001f)
        val above = measured()
        above.measured(2.27f)
        above.measured(3.26f) // both far above, though apart
        assertEquals(2.27f, above.share, 0.001f)
        // Against the start, one counts at once.
        assertEquals(0.1f, ScrollSpeed().apply { measured(0.1f) }.share, 0f)
    }

    @Test
    fun aSpeedThatMeasuresNothingMovesHalfwayBackTowardTheLastGoodOne() {
        val speed = ScrollSpeed()
        speed.measured(0.1f) // replaces the start at once: a fluke, say
        assertEquals(0.1f, speed.share, 0.001f)
        assertEquals(1f, speed.lastGood, 0f) // the speed the drag was measured at
        repeat(ScrollSpeed.STEP_BACK_AFTER - 1) { speed.measured(null) }
        assertEquals(0.1f, speed.share, 0.001f)
        speed.measured(null)
        assertEquals(0.316f, speed.share, 0.001f) // halfway on a log scale
        // A value in between starts the count again.
        repeat(ScrollSpeed.STEP_BACK_AFTER - 1) { speed.measured(null) }
        speed.measured(0.3f)
        repeat(ScrollSpeed.STEP_BACK_AFTER - 1) { speed.measured(null) }
        assertTrue(speed.share < 0.32f)
        // Kept between sessions.
        assertEquals(speed.lastGood, ScrollSpeed(speed.saved()).lastGood, 0.001f)
    }

    @Test
    fun aSpeedThatMeasuredAtItsOwnValueStaysWhenDragsGiveNoValue() {
        val speed = ScrollSpeed()
        repeat(2) { speed.measured(1.4f) }
        repeat(ScrollSpeed.STEP_BACK_AFTER * 2) { speed.measured(null) }
        assertEquals(1.4f, speed.share, 0.001f)
    }

    @Test
    fun aWheelNotchFarBelowTheTypicalUnitIsLearnt() {
        val speed = ScrollSpeed()
        repeat(3) { speed.measured(0.1f) }
        assertEquals(0.1f, speed.share, 0.001f)
        assertFalse(speed.measuring)
        speed.measured(0.05f) // below the least plausible: left alone
        assertEquals(0.1f, speed.share, 0.001f)
    }

    @Test
    fun dragsThatScrollNothingLeaveTheSpeedAndEndMeasuringForTheSession() {
        val speed = ScrollSpeed("unit=0.00 good=1.400 o=p last=1\np=1.400 pr=0 u=0.00")
        repeat(ScrollSpeed.MAX_FAILURES - 1) { speed.measured(null) }
        speed.measured(10f) // implausible: counts as one more
        assertEquals(1.4f, speed.share, 0f)
        assertFalse(speed.measuring)
        // The next session tries again from where this one was.
        assertTrue(ScrollSpeed(speed.saved()).measuring)
    }

    @Test
    fun aDragWithAValueCountsFailuresAgainFromNone() {
        val speed = ScrollSpeed().apply { keepsLearning = true }
        repeat(3) {
            repeat(ScrollSpeed.MAX_FAILURES - 1) { speed.measured(null) }
            speed.measured(1f)
        }
        assertTrue(speed.measuring)
        repeat(ScrollSpeed.MAX_FAILURES) { speed.measured(null) }
        assertFalse(speed.measuring)
    }

    @Test
    fun aSureDragReplacesTheOtherOrientationsGuessAtOnce() {
        val speed = ScrollSpeed()
        speed.setup(1020, 5f, landscape = false)
        repeat(3) { speed.measured(1f) }
        speed.setup(480, 5f, landscape = true)
        assertEquals(1f, speed.share, 0.001f) // guessed from portrait
        speed.measured(2.5f, sure = true)
        assertEquals(2.5f, speed.share, 0.001f)
        // One only seen settling is held, as against a speed learnt.
        val unsure = ScrollSpeed(speed.saved()).apply { setup(1020, 5f, landscape = false) }
        unsure.setup(480, 5f, landscape = true)
        assertEquals(2.5f, unsure.share, 0.001f) // landscape's own now
        val fresh = ScrollSpeed().apply { setup(1020, 5f, landscape = false); repeat(3) { measured(1f) } }
        fresh.setup(480, 5f, landscape = true)
        fresh.measured(2.5f, sure = false) // any measurement replaces a guess
        assertEquals(2.5f, fresh.share, 0.001f)
        // Against a speed learnt, a sure drag far off is held as before.
        val learnt = ScrollSpeed().apply { measured(1f) }
        learnt.measured(2.5f, sure = true)
        assertEquals(1f, learnt.share, 0.001f)
    }

    @Test
    fun aSettledSpeedIsKeptAndNotMeasuredAgain() {
        val speed = ScrollSpeed()
        repeat(3) { speed.measured(0.45f) }
        val next = ScrollSpeed(speed.saved()).apply { setup(0, 0f) }
        assertEquals(0.45f, next.share, 0.001f)
        assertFalse(next.measuring)
    }

    @Test
    fun aSettledSpeedIsLearntAgainForAnotherFrameOrInterfaceSize() {
        val speed = ScrollSpeed()
        speed.setup(1020, 12f)
        repeat(3) { speed.measured(1.8f) }
        val same = ScrollSpeed(speed.saved()).apply { setup(1020, 12f) }
        assertFalse(same.measuring)
        val taller = ScrollSpeed(speed.saved()).apply { setup(1400, 12f) }
        assertTrue(taller.measuring)
        assertEquals(1.8f, taller.share, 0.001f) // learnt again from where it was
        val larger = ScrollSpeed(speed.saved()).apply { setup(1020, 16f) }
        assertTrue(larger.measuring)
        // An app whose step doesn't depend on its height keeps its speed through a rotation, not a new interface size.
        assertFalse(ScrollSpeed(speed.saved()).apply { setup(1400, 12f, byHeight = false) }.measuring)
        assertTrue(ScrollSpeed(speed.saved()).apply { setup(1400, 16f, byHeight = false) }.measuring)
    }

    @Test
    fun aSpeedThatKeepsLearningSwitchesToALayoutSeenBeforeInOneDrag() {
        val speed = ScrollSpeed().apply { keepsLearning = true; knowLayouts(listOf(1.25f, 1.49f, 2.54f)) }
        speed.measured(1.26f) // the toolkit's layout, instead of the start
        speed.measured(1.3f)
        assertEquals(1.26f, speed.share, 0.001f)
        speed.measured(2.5f) // a split pane, say: the toolkit's own layout
        assertEquals(2.52f, speed.share, 0.001f)
        speed.measured(1.27f) // back: the speed it had
        assertEquals(1.275f, speed.share, 0.01f)
        // Kept between sessions.
        val next = ScrollSpeed(speed.saved()).apply { keepsLearning = true }
        next.measured(2.55f)
        assertEquals(2.52f, next.share, 0.04f)
    }

    @Test
    fun aSpeedThatKeepsLearningStartsANewLayoutFromOneDragAndComesBackFromAFluke() {
        val speed = ScrollSpeed().apply { keepsLearning = true }
        speed.measured(1f)
        speed.measured(1.6f) // no layout known there: from this drag
        assertEquals(1.6f, speed.share, 0.001f)
        speed.measured(1.02f) // the one before, remembered
        assertEquals(1.01f, speed.share, 0.001f)
        speed.measured(1.15f) // a drag's own spread: the middle of the latest
        assertEquals(1.02f, speed.share, 0.001f)
        speed.measured(3f) // far off and new: held as before
        assertEquals(1.02f, speed.share, 0.001f)
        speed.measured(3.1f) // the two far off, not the older drags
        assertEquals(3.05f, speed.share, 0.001f)
    }

    @Test
    fun aSpeedThatKeepsLearningTakesANewFarOffLayoutFromOneSureDrag() {
        val speed = ScrollSpeed().apply { keepsLearning = true; start(2.45f) }
        speed.measured(2.45f)
        speed.measured(0.83f, sure = true) // confirmed by the drag's ends
        assertEquals(0.83f, speed.share, 0.001f)
        speed.measured(2.46f) // a fluke would cost one drag: the old one comes back at once
        assertEquals(2.455f, speed.share, 0.001f)
        // A speed that settles holds a far-off sure drag as before.
        val settling = ScrollSpeed().apply { start(2.45f); measured(2.45f) }
        settling.measured(0.83f, sure = true)
        assertEquals(2.45f, settling.share, 0.001f)
    }

    @Test
    fun onlyASpeedThatKeepsLearningSwitchesLayouts() {
        val speed = ScrollSpeed().apply { knowLayouts(listOf(1.25f)) }
        speed.measured(1f)
        assertEquals(2, ScrollSpeed(speed.saved()).profileCount) // the toolkit's, saved
        speed.measured(1.6f)
        assertEquals(1.3f, speed.share, 0.001f) // the middle, not a switch
        assertEquals(1, ScrollSpeed().apply { measured(1f) }.profileCount)
    }

    @Test
    fun aSpeedThatKeepsLearningKeepsAtMostItsMostUsedLayouts() {
        val speed = ScrollSpeed().apply { keepsLearning = true }
        val random = java.util.Random(7)
        var most = 0
        repeat(400) { i ->
            if (i % 5 == 0) speed.setup(if (i % 10 == 0) 540 else 1020, 5f, landscape = i % 10 != 0)
            speed.measured(0.07f * 50f.pow(random.nextFloat()), sure = true)
            most = maxOf(most, speed.profileCount)
            assertTrue(speed.profileCount <= ScrollSpeed.MAX_PROFILES)
        }
        assertEquals(ScrollSpeed.MAX_PROFILES, most)
        assertEquals(speed.profileCount, ScrollSpeed(speed.saved()).profileCount)
    }

    @Test
    fun eachOrientationKeepsItsOwnSpeedForEachLayout() {
        // Down a file manager, say: a layout at 3 in portrait and 1.5 in landscape, another at 1 and 0.5.
        val speed = ScrollSpeed().apply { keepsLearning = true; start(2.8f) }
        speed.setup(1020, 5f, landscape = false)
        speed.measured(3f)
        speed.setup(480, 5f, landscape = true)
        assertEquals(3f, speed.share, 0.001f) // not learnt in landscape: from portrait's (Qt's views step alike at any size)
        speed.measured(1.5f) // replaces the guess
        assertEquals(1.5f, speed.share, 0.001f)
        speed.setup(1020, 5f, landscape = false)
        assertEquals(3f, speed.share, 0.001f) // as learnt
        speed.measured(1f, sure = true) // the other layout
        speed.setup(480, 5f, landscape = true)
        assertEquals(0.5f, speed.share, 0.02f) // guessed as the first layout changed with the size
        speed.measured(0.5f)
        assertEquals(2, ScrollSpeed(speed.saved()).profileCount)
        // Portrait in the first layout; a rotation goes to its landscape speed, then to the second layout,
        // and a rotation back goes to that one's portrait speed.
        val next = ScrollSpeed(speed.saved()).apply { keepsLearning = true }
        next.setup(1020, 5f, landscape = false)
        next.measured(3f)
        assertEquals(3f, next.share, 0.001f)
        next.setup(480, 5f, landscape = true)
        assertEquals(1.5f, next.share, 0.001f)
        next.measured(0.5f)
        assertEquals(0.5f, next.share, 0.001f)
        next.setup(1020, 5f, landscape = false)
        assertEquals(1f, next.share, 0.001f)
    }

    @Test
    fun layoutsAlikeInOneOrientationStayApartByTheOther() {
        val speed = ScrollSpeed().apply { keepsLearning = true; start(2f) }
        speed.setup(540, 5f, landscape = false)
        speed.measured(2f)
        speed.setup(1080, 5f, landscape = true)
        repeat(3) { speed.measured(1f) } // the first: 2 and 1, used most
        speed.setup(540, 5f, landscape = false)
        speed.measured(1f, sure = true) // another layout between
        speed.measured(2.05f) // back to 2, then 3 in landscape: a third layout, 2 and 3
        speed.setup(1080, 5f, landscape = true)
        speed.measured(1f) // the first's landscape: seen before
        speed.measured(3f, sure = true)
        assertEquals(3, speed.profileCount) // not merged with the first
        // Back in portrait at 2: the first, used most, so its landscape follows a rotation.
        speed.setup(540, 5f, landscape = false)
        speed.measured(1f)
        speed.measured(2f)
        speed.setup(1080, 5f, landscape = true)
        assertEquals(1f, speed.share, 0.02f)
    }

    /** A Qt app's speed on Wayland: a file manager's whole view at 2 and its split pane at 0.97. */
    private fun waylandLayouts() = ScrollSpeed().apply {
        keepsLearning = true
        start(2f)
        setup(540, 5f, landscape = false)
        measured(2f)
        measured(0.97f, sure = true)
    }

    @Test
    fun anotherDisplaysLayoutsAreGuessesTheFirstDragReplaces() {
        val x11 = ScrollSpeed().apply { seed(waylandLayouts(), 0.4f) } // 0.8 and 0.39
        val next = ScrollSpeed(x11.saved()).apply { keepsLearning = true; setup(540, 100f, landscape = false) }
        assertEquals(2, next.profileCount)
        assertEquals(0.8f, next.share, 0.01f)
        next.measured(0.9f) // within a quarter: replaces the guess
        assertEquals(0.9f, next.share, 0.001f)
        next.measured(0.45f) // near the other copy: switches to it, measured here
        assertEquals(0.45f, next.share, 0.001f)
        assertEquals(2, next.profileCount)
    }

    @Test
    fun theToolkitsOwnLayoutsOnADisplayWinOverCopies() {
        val x11 = ScrollSpeed().apply { seed(waylandLayouts(), 0.4f) }
        x11.knowLayouts(listOf(0.83f, 0.21f), rows = 540) // measured on X11: 0.83 near the copied 0.8
        assertEquals(3, x11.profileCount)
        x11.setup(540, 100f, landscape = false)
        x11.keepsLearning = true
        x11.measured(0.84f) // the toolkit's, not a guess: within a tenth, seen before
        assertEquals(0.835f, x11.share, 0.001f)
    }

    @Test
    fun copiesFollowTheOtherDisplayAndLeaveWhatThisOneLearnt() {
        val x11 = ScrollSpeed().apply { keepsLearning = true; start(0.8f); setup(540, 100f, landscape = false); measured(0.81f) }
        x11.seed(waylandLayouts(), 0.4f) // 0.8 is learnt here already: only 0.39 is copied
        assertEquals(2, x11.profileCount)
        val wayland = waylandLayouts().apply { measured(3f, sure = true) } // a third layout there
        x11.seed(wayland, 0.4f) // the copies again: 0.39 and 1.2
        assertEquals(3, x11.profileCount)
        x11.seed(wayland, 0.4f)
        assertEquals(3, x11.profileCount)
    }

    @Test
    fun aRotationGoesBackToTheSettledSpeedOfThatOrientation() {
        val speed = ScrollSpeed()
        speed.setup(1020, 5f, power = 2f / 3, landscape = false)
        repeat(3) { speed.measured(2.25f) }
        speed.setup(480, 5f, power = 2f / 3, landscape = true)
        assertEquals(2.25f * 0.6045f, speed.share, 0.005f) // moved by GTK's power
        repeat(3) { speed.measured(1.4f) }
        assertFalse(speed.measuring)
        val back = ScrollSpeed(speed.saved()).apply { setup(1020, 5f, power = 2f / 3, landscape = false) }
        assertEquals(2.25f, back.share, 0.001f)
        assertFalse(back.measuring) // settled there before
        // An app whose step doesn't follow its size has one speed for both.
        val same = ScrollSpeed(speed.saved()).apply { setup(1020, 5f, byHeight = false, landscape = true) }
        assertEquals(2.25f, same.share, 0.001f)
    }

    @Test
    fun anOrientationNotLearntFollowsHowTheAppsOtherLayoutsChangedWithTheSize() {
        // Sideways in a file manager: a tenth of the width a step, so twice the speed in a frame twice as wide.
        val speed = ScrollSpeed().apply { keepsLearning = true; start(2f) }
        speed.setup(540, 5f, landscape = false)
        speed.measured(2f)
        speed.setup(1080, 5f, landscape = true)
        speed.measured(4f)
        speed.setup(540, 5f, landscape = false)
        speed.measured(0.9f, sure = true) // a split pane
        speed.setup(1080, 5f, landscape = true)
        assertEquals(1.8f, speed.share, 0.01f)
    }

    @Test
    fun aSpeedThatGrowsWithTheHeightIsMovedByAsMuchForANewOne() {
        val speed = ScrollSpeed()
        speed.setup(1020, 5f, power = 2f / 3)
        repeat(3) { speed.measured(2.25f) }
        val landscape = ScrollSpeed(speed.saved()).apply { setup(480, 5f, power = 2f / 3) }
        assertEquals(2.25f * 0.6045f, landscape.share, 0.005f) // (480 / 1020)^(2/3)
        assertTrue(landscape.measuring) // learnt from there
        val back = ScrollSpeed(landscape.saved()).apply { setup(1020, 5f, power = 2f / 3) }
        assertEquals(2.25f, back.share, 0.01f)
        // Not where the step doesn't follow the height, nor without a known power.
        assertEquals(2.25f, ScrollSpeed(speed.saved()).apply { setup(480, 5f, byHeight = false, power = 2f / 3) }.share, 0.001f)
        assertEquals(2.25f, ScrollSpeed(speed.saved()).apply { setup(480, 5f) }.share, 0.001f)
        // A toolkit's start is for the frame it was measured in.
        val fresh = ScrollSpeed().apply { start(1.5f, rows = 540) }
        fresh.setup(1080, 5f, power = 2f / 3)
        assertEquals(1.5f * 1.5874f, fresh.share, 0.005f)
    }

    @Test
    fun agreeingHalvesOfADragCountTwice() {
        val speed = ScrollSpeed()
        speed.measured(1.0f, 0.98f to 1.02f)
        assertTrue(speed.measuring)
        speed.measured(1.01f)
        assertFalse(speed.measuring)
        assertEquals(1.01f, speed.share, 0.02f)
    }

    @Test
    fun aSettledSpeedIsCheckedOnOneDragInTen() {
        val speed = ScrollSpeed()
        repeat(3) { speed.measured(0.8f) }
        val drags = (1..20).map { speed.measures() }
        assertEquals(listOf(10, 20), drags.withIndex().filter { it.value }.map { it.index + 1 })
    }

    @Test
    fun aCheckCloseToTheSpeedKeepsItSettled() {
        val speed = ScrollSpeed()
        repeat(3) { speed.measured(0.8f) }
        speed.measured(0.88f)
        assertTrue(speed.settled)
        assertEquals(0.8f, speed.share, 0.001f)
    }

    @Test
    fun aCheckFarOffLearnsTheSpeedAgainUntilMeasurementsOutvoteIt() {
        val speed = ScrollSpeed()
        repeat(3) { speed.measured(0.8f) }
        speed.measured(1.0f)
        assertFalse(speed.settled)
        assertTrue(speed.measures())
        assertEquals(0.9f, speed.share, 0.001f) // one check moves it halfway
        speed.measured(1.0f)
        speed.measured(1.0f)
        assertEquals(1.0f, speed.share, 0.001f)
        assertTrue(speed.settled)
    }

    @Test
    fun aSavedValueThatMakesNoSenseIsIgnored() {
        // Junk, and the forms kept before each app had its own file: learnt again from the start.
        for (saved in listOf("junk", "40 settled", "1.800 settled 2340 100.00", "v2 5.00 1.000 p 0 0.570s@540:-:0.00", "unit=5.00\np=40 pr=540")) {
            assertEquals(saved, 1f, ScrollSpeed(saved).share, 0f)
            assertTrue(saved, ScrollSpeed(saved).measuring)
        }
    }

    @Test
    fun theKeptFormNamesItsFieldsAndSkipsThoseItDoesNotKnow() {
        val speed = ScrollSpeed()
        speed.setup(1020, 5f, landscape = false)
        repeat(2) { speed.measured(1.4f) }
        speed.measured(null)
        assertEquals("unit=5.00 good=1.400 o=p last=1\np=1.400 pr=1020 pd=2 pn=1 pf=1.00 u=1.99", speed.saved())
        // A field added later, for the profile or a speed, leaves the rest as it was.
        val later = ScrollSpeed("unit=5.00 good=1.400 o=p last=1 z=1\np=1.400 pr=1020 ps pz=3 k=2 u=1.99")
        assertEquals(1.4f, later.share, 0f)
        assertTrue(later.settled)
    }

    @Test
    fun aSessionStartsInTheLayoutMostOftenFirstNotTheOneLastUsed() {
        // A file manager opens on its whole view (2), and the last session ended in a split pane (0.97).
        val first = ScrollSpeed().apply { keepsLearning = true; start(2f) }
        first.setup(540, 5f, landscape = false)
        first.measured(2f)
        first.measured(0.97f, sure = true)
        val second = ScrollSpeed(first.saved()).apply { keepsLearning = true }
        assertEquals("portrait: profile 1 of 2 (most often first): 2.00", second.setup(540, 5f, landscape = false))
        assertEquals(2f, second.share, 0.001f)
        // This one starts in the pane: once each, the latest counts more.
        second.measured(0.97f)
        val third = ScrollSpeed(second.saved()).apply { keepsLearning = true }
        third.setup(540, 5f, landscape = false)
        assertEquals(0.97f, third.share, 0.001f)
        // Without a first drag in this orientation: the one last used.
        val turned = ScrollSpeed(second.saved()).apply { keepsLearning = true }
        assertEquals(0.97f, turned.share, 0.001f)
        turned.setup(1080, 5f, landscape = true)
        assertEquals(0.97f, turned.share, 0.001f)
    }
}
