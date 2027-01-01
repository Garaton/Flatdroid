package com.garathon.flatdroid.viewer.input

import org.junit.Assert.assertEquals
import org.junit.Test

class ScrollShiftTest {
    private val sent = mutableListOf<String>()
    private val shift = ScrollShift { down, keysym -> sent += "${if (down) "down" else "up"} ${if (keysym == Keysyms.SHIFT_L) "L" else "R"}" }

    @Test
    fun aDiagonalHoldsShiftOnlyForItsSidewaysNotches() {
        for (vertical in TouchGestures.interleave(1, 2)) shift.notch(sideways = !vertical, held = emptySet())
        shift.end(held = emptySet())
        // Across, down, across: Shift down, up, down, then up at the end.
        assertEquals(listOf("down L", "up L", "down L", "up L"), sent)
    }

    @Test
    fun manySidewaysNotchesPressShiftOnce() {
        repeat(3) { shift.notch(sideways = true, held = emptySet()) }
        shift.end(held = emptySet())
        assertEquals(listOf("down L", "up L"), sent)
    }

    @Test
    fun theUsersShiftIsLetGoForTheScrollAndComesBackAtItsEnd() {
        shift.notch(sideways = false, held = setOf(Keysyms.SHIFT_R))
        shift.notch(sideways = true, held = setOf(Keysyms.SHIFT_R))
        shift.end(held = setOf(Keysyms.SHIFT_R))
        assertEquals(listOf("up R", "down L", "up L", "down R"), sent)
    }

    @Test
    fun aScrollOnlyDownWithoutShiftSendsNothing() {
        repeat(3) { shift.notch(sideways = false, held = emptySet()) }
        shift.end(held = emptySet())
        shift.end(held = emptySet())
        assertEquals(emptyList<String>(), sent)
    }
}
