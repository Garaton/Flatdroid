package com.garathon.flatdroid.viewer.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchGesturesTest {
    private class Recorder : PointerOutput {
        val events = mutableListOf<String>()
        /** Hovers apart, so the other tests see only what acts; [withHovers] has both in order. */
        val withHovers = mutableListOf<String>()
        override fun click(button: Int, x: Float, y: Float) { record("click $button ${x.toInt()},${y.toInt()}") }
        override fun press(button: Int, x: Float, y: Float) { record("press $button ${x.toInt()},${y.toInt()}") }
        override fun move(x: Float, y: Float) { record("move ${x.toInt()},${y.toInt()}") }
        override fun release(x: Float, y: Float) { record("release ${x.toInt()},${y.toInt()}") }
        override fun scroll(x: Float, y: Float, down: Int, right: Int) { record("scroll ${x.toInt()},${y.toInt()} down $down right $right") }
        override fun held() { record("held") }
        override fun hover(x: Float, y: Float) { withHovers += "hover ${x.toInt()},${y.toInt()}" }
        private fun record(event: String) { events += event; withHovers += event }
        override fun look(dx: Float, dy: Float) { record("look ${dx.toInt()},${dy.toInt()}") }
    }

    private val out = Recorder()
    private val touch = TouchGestures(out, slop = 10f, scrollStep = 50f)

    @Test
    fun aTapClicksWhereTheFingerWentDownEvenWithATremble() {
        touch.down(100f, 200f)
        touch.move(105f, 203f)
        touch.up(105f, 203f)
        assertEquals(listOf("click 0 100,200"), out.events)
    }

    @Test
    fun aDoubleTapsSecondTouchDraggedHoldsTheDoubleClickToSelectByWords() {
        touch.down(100f, 200f, afterTap = true)
        touch.move(103f, 201f) // within the slop: nothing yet
        touch.move(160f, 205f) // a drag: pressed where it went down, then moved, not scrolled
        touch.up(200f, 210f)
        assertEquals(listOf("press 0 100,200", "move 160,205", "release 200,210"), out.events)
    }

    @Test
    fun aDoubleTapsSecondTouchHeldKeepsTheDoubleClickPressed() {
        touch.down(100f, 200f, afterTap = true)
        touch.holdRecognised() // not a right-click: the word stays selected
        touch.move(180f, 200f)
        touch.up(180f, 200f)
        assertEquals(listOf("held", "press 0 100,200", "move 180,200", "release 180,200"), out.events)
        // Let go at once, it is the double click's second tap.
        out.events.clear()
        touch.down(100f, 200f, afterTap = true)
        touch.up(100f, 200f)
        assertEquals(listOf("click 0 100,200"), out.events)
    }

    @Test
    fun aDragScrollsOneNotchPerStepAndTheContentFollowsTheFinger() {
        touch.down(100f, 500f)
        touch.move(100f, 480f) // past the slop: scrolling starts here
        touch.move(100f, 460f) // 20 px: under half a notch, none yet
        touch.move(100f, 370f) // 110 px up: two notches down (to the nearest)
        touch.move(160f, 370f) // 60 px right: one notch left
        touch.up(160f, 370f)
        assertEquals(listOf("scroll 100,500 down 2 right 0", "scroll 100,500 down 0 right -1"), out.events)
    }

    @Test
    fun scrollingInStepsThePointerFollowsTheFingerAndAFlingStaysWhereItLifted() {
        touch.pointerFollowsScroll = true
        touch.down(100f, 500f)
        touch.move(100f, 480f) // past the slop: scrolling starts here
        touch.move(100f, 440f) // the pointer moves first, on its own, then the notch goes where it is
        touch.move(100f, 420f) // no notch more: only the pointer moves
        touch.up(100f, 400f)
        touch.flingTo(100f, 300f) // the fling's notches go where the finger lifted
        touch.scrollEnded()
        assertEquals(
            listOf(
                "hover 100,500", "hover 100,440", "scroll 100,440 down 1 right 0", "hover 100,420",
                "hover 100,400", "scroll 100,400 down 1 right 0", "scroll 100,400 down 2 right 0", "hover 100,400",
            ),
            out.withHovers,
        )
    }

    @Test
    fun thePointerHoversAtTheFingerUntilADragScrollsThenWhereTheFingerLifted() {
        touch.down(100f, 500f)
        touch.move(102f, 498f) // a tremble: the pointer follows
        touch.move(100f, 480f) // scrolling starts: the pointer stays, as any move ends some apps' scroll
        touch.move(100f, 420f)
        touch.up(100f, 400f)
        touch.flingTo(100f, 300f)
        touch.scrollEnded()
        assertEquals(
            listOf(
                "hover 100,500", "hover 102,498",
                "scroll 100,500 down 1 right 0", "scroll 100,500 down 1 right 0", "scroll 100,500 down 2 right 0",
                "hover 100,400",
            ),
            out.withHovers,
        )
    }

    @Test
    fun aScrollEndAfterANewTouchDoesntMoveThePointer() {
        touch.down(100f, 500f)
        touch.move(100f, 400f)
        touch.up(100f, 400f)
        touch.down(300f, 300f)
        touch.scrollEnded()
        assertEquals("hover 300,300", out.withHovers.last())
    }

    @Test
    fun steeringDoesntHover() {
        touch.steering = true
        touch.down(100f, 200f)
        touch.move(103f, 200f)
        touch.up(103f, 200f)
        assertEquals(listOf("click 0 100,200"), out.withHovers)
    }

    @Test
    fun aHoldThenLiftIsARightClick() {
        touch.down(100f, 200f)
        assertTrue(touch.waitingForHold)
        touch.holdRecognised()
        assertFalse(touch.waitingForHold)
        touch.move(104f, 200f)
        touch.up(104f, 200f)
        assertEquals(listOf("held", "click 2 100,200"), out.events)
    }

    @Test
    fun aHoldThenMoveDragsWithTheLeftButton() {
        touch.down(100f, 200f)
        touch.holdRecognised()
        touch.move(130f, 200f)
        touch.move(160f, 250f)
        touch.up(170f, 260f)
        assertEquals(listOf("held", "press 0 100,200", "move 130,200", "move 160,250", "release 170,260"), out.events)
    }

    @Test
    fun aHoldAfterScrollingStartedIsIgnored() {
        touch.down(100f, 200f)
        touch.move(100f, 150f)
        touch.holdRecognised()
        touch.up(100f, 150f)
        assertEquals(emptyList<String>(), out.events)
    }

    @Test
    fun aSecondFingerLetsADragGoAndDropsAnythingElse() {
        touch.down(100f, 200f)
        touch.holdRecognised()
        touch.move(150f, 200f)
        touch.cancel()
        touch.move(300f, 300f)
        touch.up(300f, 300f)
        assertEquals(listOf("held", "press 0 100,200", "move 150,200", "release 150,200"), out.events)

        out.events.clear()
        touch.down(10f, 10f)
        touch.cancel()
        touch.up(10f, 10f)
        assertEquals(emptyList<String>(), out.events)
    }

    @Test
    fun aNewStepDuringADragAppliesFromTheNextScroll() {
        touch.down(100f, 500f)
        touch.move(100f, 480f)
        touch.move(100f, 430f) // one notch at 50 px
        touch.scrollStep = 100f // learnt meanwhile: this drag keeps 50
        touch.move(100f, 380f) // 100 px: two
        touch.up(100f, 380f)
        touch.scrollEnded()
        out.events.clear()
        touch.down(100f, 500f)
        touch.move(100f, 480f)
        touch.move(100f, 380f) // 100 px at the new step: one
        assertEquals(listOf("scroll 100,500 down 1 right 0"), out.events.filter { it.startsWith("scroll") })
    }

    @Test
    fun aHairBackNearHalfAStepSendsNoNotchBackOnlyAWholeStepDoes() {
        touch.down(100f, 500f)
        touch.move(100f, 480f) // scrolling starts here
        touch.move(100f, 450f) // 30 px up: past half a step, one notch down
        touch.move(100f, 457f) // 7 px back: under half a step now, but no notch back
        touch.move(100f, 452f)
        touch.move(100f, 481f) // back a whole step from the notch: one notch up
        touch.up(100f, 481f)
        assertEquals(listOf("scroll 100,500 down 1 right 0", "scroll 100,500 down -1 right 0"), out.events)
    }

    @Test
    fun aStepCorrectedDuringADragCountsFromThereOnAndNothingJumps() {
        fun sent() = out.events.sumOf { Regex("down (-?\\d+)").find(it)!!.groupValues[1].toInt() }
        touch.down(100f, 500f)
        touch.move(100f, 480f) // scrolling starts here
        touch.move(100f, 380f)
        assertEquals(2, sent())
        touch.correct(25f, across = false)
        touch.move(100f, 380f) // still: what was sent stays
        assertEquals(2, sent())
        touch.move(100f, 330f)
        assertEquals(4, sent())
        touch.correct(50f, across = true) // the other way's step leaves this one alone
        touch.move(100f, 280f)
        assertEquals(6, sent())
        touch.up(100f, 280f)
        touch.correct(5f, across = false) // the drag is over
        touch.flingTo(100f, 230f)
        assertEquals(8, sent())
    }

    @Test
    fun sidewaysHasAStepOfItsOwn() {
        touch.scrollStepAcross = 25f
        touch.down(500f, 500f)
        touch.move(480f, 480f) // scrolling starts here
        touch.move(430f, 430f) // 50 px each way: one notch down, two across
        assertEquals(listOf("scroll 500,500 down 1 right 2"), out.events)
    }

    @Test
    fun aFlingGoesOnFromWhereTheDragWasLetGo() {
        touch.down(100f, 500f)
        touch.move(100f, 480f)
        touch.move(100f, 430f) // one notch
        assertTrue(touch.scrolling)
        touch.up(100f, 420f)
        assertFalse(touch.scrolling)
        touch.flingTo(100f, 330f) // the virtual finger, two notches on
        touch.down(100f, 300f) // a touch ends it
        touch.flingTo(100f, 100f)
        assertEquals(listOf("scroll 100,500 down 1 right 0", "scroll 100,500 down 2 right 0"), out.events)
    }

    @Test
    fun aDiagonalsNotchesAlternateAlongItsWay() {
        assertEquals(listOf(true, false, true, false), TouchGestures.interleave(2, -2))
        assertEquals(listOf(true, false, true, true, false, true), TouchGestures.interleave(-4, 2))
        assertEquals(listOf(false, false, false), TouchGestures.interleave(0, 3))
        assertEquals(emptyList<Boolean>(), TouchGestures.interleave(0, 0))
    }

    @Test
    fun whileSteeringADragMovesThePointerByItsTravelAndTapsStayClicks() {
        touch.steering = true
        touch.down(100f, 500f)
        touch.move(100f, 480f) // past the slop: steering starts here, no jump
        touch.move(130f, 460f)
        touch.move(140f, 460f)
        touch.up(140f, 460f)
        assertEquals(listOf("look 30,-20", "look 10,0"), out.events)
        out.events.clear()
        touch.down(300f, 300f)
        touch.up(300f, 300f)
        assertEquals(listOf("click 0 300,300"), out.events)
        out.events.clear()
        // A hold then a drag holds the left button while turning.
        touch.down(300f, 300f)
        touch.holdRecognised()
        touch.move(330f, 300f)
        touch.move(340f, 310f)
        touch.up(340f, 310f)
        assertEquals(listOf("held", "press 0 300,300", "look 10,10", "release 340,310"), out.events)
    }
}