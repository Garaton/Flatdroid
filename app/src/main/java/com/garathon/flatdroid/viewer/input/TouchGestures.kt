package com.garathon.flatdroid.viewer.input

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sign

/** What touch gestures do to the remote pointer; coordinates are the screen's (the view's). */
interface PointerOutput {
    fun click(button: Int, x: Float, y: Float)
    fun press(button: Int, x: Float, y: Float)
    fun move(x: Float, y: Float)
    fun release(x: Float, y: Float)
    /** Wheel notches at the point: positive [down] scrolls the content down, positive [right] right. */
    fun scroll(x: Float, y: Float, down: Int, right: Int)
    /** The pointer goes to the finger without a button, as a mouse hovers there. */
    fun hover(x: Float, y: Float)
    /** The hold was recognised (the moment to vibrate). */
    fun held()
    /** While [TouchGestures.steering]: the finger travelled [dx], [dy] (screen px); the pointer moves by as much. */
    fun look(dx: Float, dy: Float) {}
}

/**
 * One finger, phone-style: a tap clicks; a drag scrolls (the content follows the finger); a hold
 * ([holdRecognised], after the system's long-press delay without moving) then a move drags with the
 * left button, a hold then lift is a right-click. A touch that follows a tap as a double tap's
 * second ([down]'s afterTap) and then moves or holds presses the left button at once and keeps
 * it, so the app gets a held double click: a drag selects by words, as in Android's text. A second
 * finger cancels the gesture (it zooms instead). Not thread-safe: called from the UI thread.
 *
 * [slop]: movement (px) that still counts as holding still; [scrollStep]: finger travel (px) per
 * wheel notch, which a scroll takes up when it starts. A drag let go with speed goes on through [flingTo]
 * (the viewer moves a virtual finger on, slowing down).
 *
 * The pointer hovers where the finger is from the moment it touches until a drag scrolls. A
 * scroll's notches all go to where the drag started, and the pointer stays there until the scroll
 * has ended ([scrollEnded]), then goes to where the finger lifted: a pointer move between the
 * notches ends some apps' scroll (Gecko's stops at once). With [pointerFollowsScroll], the
 * pointer follows the finger as it scrolls instead, each step going to where the finger is (moved
 * there first, on its own: [follow]), and a fling's steps to where it lifted.
 *
 * While [steering] (the app has hidden its pointer and moves it back itself, as a game does to
 * turn the view by the mouse), a drag moves the pointer by the finger's travel ([PointerOutput.look])
 * instead of scrolling, also during a held drag; taps and holds stay clicks.
 */
class TouchGestures(private val output: PointerOutput, private val slop: Float, scrollStep: Float) {
    /**
     * Changed during a scroll (a speed just learnt), it applies from the next one: the scroll and
     * its fling keep the step they started with, so the content doesn't jump under the finger.
     */
    var scrollStep = scrollStep
    /** As [scrollStep], sideways (apps may scroll a different distance across than down). */
    var scrollStepAcross = scrollStep
    /** The steps of the scroll going on. */
    private var stepDown = scrollStep
    private var stepAcross = scrollStep

    /**
     * The pointer follows the finger while it scrolls, so what is under it lights up as it would
     * under a mouse ([follow]). For a Wayland app's scrolls in steps; read at each [down].
     */
    var pointerFollowsScroll = false
    private var following = false

    /** The app steers by the pointer: drags move it by their travel instead of scrolling. */
    var steering = false

    /** [SCROLLED]: a drag ended; [flingTo] still scrolls on from it. [STEERING]: a drag while [steering]. */
    private enum class State { IDLE, DOWN, SCROLLING, SCROLLED, STEERING, HELD, DRAGGING, CANCELLED }

    private var state = State.IDLE
    private var downX = 0f
    private var downY = 0f
    /** Where the scroll's steps go: where the drag started, or the finger while [following]. */
    private var atX = 0f
    private var atY = 0f
    /** Where scrolling started, and the notches sent since. */
    private var scrollX = 0f
    private var scrollY = 0f
    private var sentDown = 0
    private var sentRight = 0
    /** The way of the last notch sent down and across (signed), for [notches]. */
    private var wayDown = 0
    private var wayRight = 0
    private var lastX = 0f
    private var lastY = 0f
    /** Where the finger lifted from a scroll: the pointer goes there when the scroll has ended. */
    private var liftX = 0f
    private var liftY = 0f
    /** Where the finger was at the last [PointerOutput.look]. */
    private var lookX = 0f
    private var lookY = 0f

    /** The finger is down and scrolling (a lift now may fling). */
    val scrolling: Boolean get() = state == State.SCROLLING

    /**
     * The app's speed is known better while a drag goes on: from here on the finger's travel is worth
     * as many notches as that says. What was sent stays, so nothing jumps.
     */
    fun correct(step: Float, across: Boolean) {
        if (state != State.SCROLLING || step <= 0) return
        if (across) {
            scrollX = lastX + (scrollX - lastX) / stepAcross * step
            stepAcross = step
        } else {
            scrollY = lastY + (scrollY - lastY) / stepDown * step
            stepDown = step
        }
    }

    /** After a drag, its fling moved the virtual finger to ([x], [y]): the content keeps following. */
    fun flingTo(x: Float, y: Float) {
        if (state != State.SCROLLED) return
        lastX = x; lastY = y
        sendNotches(x, y)
    }

    /** The gesture waits for [holdRecognised] (the view schedules it at the long-press delay). */
    val waitingForHold: Boolean get() = state == State.DOWN

    /** The touch is a double tap's second: a move or hold presses instead of scrolling or holding. */
    private var afterTap = false

    fun down(x: Float, y: Float, afterTap: Boolean = false) {
        state = State.DOWN
        this.afterTap = afterTap && !steering
        downX = x; downY = y
        lastX = x; lastY = y
        atX = x; atY = y
        following = pointerFollowsScroll
        scrollX = 0f; scrollY = 0f
        sentDown = 0; sentRight = 0
        wayDown = 0; wayRight = 0
        if (!steering) output.hover(x, y)
    }

    fun move(x: Float, y: Float) {
        lastX = x; lastY = y
        when (state) {
            State.DOWN -> if (!moved(x, y)) {
                if (!steering) output.hover(x, y)
            } else if (afterTap) {
                state = State.DRAGGING
                output.press(BUTTON_LEFT, downX, downY)
                output.move(x, y)
            } else {
                // Either starts where the finger crossed the slop: no jump of a slop's worth.
                if (steering) {
                    state = State.STEERING
                    lookX = x; lookY = y
                } else {
                    state = State.SCROLLING
                    scrollX = x; scrollY = y
                    stepDown = scrollStep
                    stepAcross = scrollStepAcross
                }
            }
            State.SCROLLING -> {
                if (following) follow(x, y)
                sendNotches(x, y)
            }
            State.STEERING -> look(x, y)
            State.HELD -> if (moved(x, y)) {
                state = State.DRAGGING
                output.press(BUTTON_LEFT, downX, downY)
                if (steering) {
                    lookX = x; lookY = y
                } else {
                    output.move(x, y)
                }
            }
            State.DRAGGING -> if (steering) look(x, y) else output.move(x, y)
            State.SCROLLED, State.IDLE, State.CANCELLED -> Unit
        }
    }

    /**
     * The pointer moves to the finger on its own, then the steps go where it already is: GTK 3 and
     * 4 and Firefox drop a step whose own frame moves the pointer (a GTK 3 editor scrolled less
     * than a line over a whole drag; with the moves apart, as far as with the pointer still).
     */
    private fun follow(x: Float, y: Float) {
        atX = x; atY = y
        output.hover(x, y)
    }

    private fun look(x: Float, y: Float) {
        output.look(x - lookX, y - lookY)
        lookX = x; lookY = y
    }

    /**
     * Content follows the finger (moving up scrolls down): as many notches as the travel since
     * scrolling started is worth, to the nearest one, less those already sent ([notches]).
     */
    private fun sendNotches(x: Float, y: Float) {
        val down = notches((scrollY - y) / stepDown, sentDown, wayDown)
        val right = notches((scrollX - x) / stepAcross, sentRight, wayRight)
        if (down != 0 || right != 0) {
            output.scroll(atX, atY, down, right)
            sentDown += down
            sentRight += right
            if (down != 0) wayDown = down.sign
            if (right != 0) wayRight = right.sign
        }
    }

    /**
     * The notches to send for a travel worth [steps], [sent] sent already, the last of them
     * [way]: to the nearest step, but back against [way] only by a whole one. Android predicts a
     * touch's position to the screen's refresh, and the next one can land a hair behind it: near
     * half a step, that sent a notch back and forth (content jumping back by a step, a drag that
     * looked turned back to its measuring).
     */
    private fun notches(steps: Float, sent: Int, way: Int): Int = when {
        way > 0 && steps < sent -> ceil(steps).toInt() - sent
        way < 0 && steps > sent -> floor(steps).toInt() - sent
        else -> steps.roundToInt() - sent
    }

    /** A drag's scroll, and its fling, have ended (the app was told): the pointer goes to where the finger lifted. */
    fun scrollEnded() {
        if (state == State.SCROLLED && !steering) output.hover(liftX, liftY)
    }

    fun holdRecognised() {
        if (state != State.DOWN) return
        output.held()
        if (afterTap) {
            // The double click stays held: what it selected, a later move extends.
            state = State.DRAGGING
            output.press(BUTTON_LEFT, downX, downY)
            return
        }
        state = State.HELD
    }

    fun up(x: Float, y: Float) {
        when (state) {
            State.DOWN -> output.click(BUTTON_LEFT, downX, downY)
            State.HELD -> output.click(BUTTON_RIGHT, downX, downY)
            State.DRAGGING -> output.release(x, y)
            State.SCROLLING -> {
                lastX = x; lastY = y
                liftX = x; liftY = y
                if (following) follow(x, y)
                sendNotches(x, y)
                state = State.SCROLLED
                return
            }
            State.STEERING, State.SCROLLED, State.IDLE, State.CANCELLED -> Unit
        }
        state = State.IDLE
    }

    /** A second finger, or the system took the gesture: a drag is let go where it is, anything else dropped. */
    fun cancel() {
        if (state == State.DRAGGING) output.release(lastX, lastY)
        if (state != State.IDLE) state = State.CANCELLED
    }

    private fun moved(x: Float, y: Float) = hypot(abs(x - downX), abs(y - downY)) > slop

    companion object {
        /**
         * [down] and [right] notches (signs give the direction) in the order a diagonal travels them:
         * each as soon as its share of the way is reached, rather than all of one axis first.
         * True for a vertical notch, false for a horizontal one.
         */
        fun interleave(down: Int, right: Int): List<Boolean> {
            val v = abs(down)
            val h = abs(right)
            val order = ArrayList<Boolean>(v + h)
            var sentV = 0
            var sentH = 0
            while (sentV < v || sentH < h) {
                // Each notch sits at the middle of its share of the way; the one that comes first goes first.
                val nextV = if (sentV < v) (sentV + 0.5f) / v else Float.MAX_VALUE
                val nextH = if (sentH < h) (sentH + 0.5f) / h else Float.MAX_VALUE
                if (nextV <= nextH) { order += true; sentV++ } else { order += false; sentH++ }
            }
            return order
        }

        /** RFB button numbers (bit positions in the pointer message's mask). */
        const val BUTTON_LEFT = 0
        const val BUTTON_MIDDLE = 1
        const val BUTTON_RIGHT = 2
    }
}
