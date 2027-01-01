package com.garathon.flatdroid.viewer.input

/**
 * Shift as a scroll needs it, for an app that scrolls sideways only by Shift and its vertical
 * wheel ([Toolkit.sidewaysByShift]): down for each sideways notch, up for each one down, whatever
 * Shift keys the user holds, which come back when the scroll ends. Sent to the app only ([send]):
 * the extra keys row's Shift stays as it is. Not thread-safe: main thread.
 */
class ScrollShift(private val send: (down: Boolean, keysym: Int) -> Unit) {
    /** The Shift keys down at the app while the scroll holds them; null: as the user has them. */
    private var down: Set<Int>? = null

    /** The next notch is [sideways] (or down); [held]: the Shift keys the user holds. */
    fun notch(sideways: Boolean, held: Set<Int>) {
        val now = down ?: held
        val wanted = if (sideways) SHIFT else emptySet()
        change(now, wanted)
        down = wanted
    }

    /** The scroll ended: Shift goes back to [held], what the user holds. */
    fun end(held: Set<Int>) {
        val now = down ?: return
        down = null
        change(now, held)
    }

    private fun change(from: Set<Int>, to: Set<Int>) {
        for (keysym in from - to) send(false, keysym)
        for (keysym in to - from) send(true, keysym)
    }

    private companion object {
        val SHIFT = setOf(Keysyms.SHIFT_L)
    }
}
