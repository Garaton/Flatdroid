package com.garathon.flatdroid.viewer.input

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerKeysTest {
    private val sent = mutableListOf<String>()
    private val keys = ViewerKeys({ down, keysym -> sent += (if (down) "+" else "-") + Integer.toHexString(keysym) })

    @Test
    fun charactersBecomeLatin1OrUnicodeKeysyms() {
        assertEquals('a'.code, Keysyms.ofChar('a'.code))
        assertEquals(0xe9, Keysyms.ofChar('é'.code))
        assertEquals(0x010020ac, Keysyms.ofChar('€'.code))
        assertEquals(0x0101f600, Keysyms.ofChar(0x1f600))
        assertEquals(Keysyms.RETURN, Keysyms.ofChar('\n'.code))
        assertEquals(Keysyms.TAB, Keysyms.ofChar('\t'.code))
        assertNull(Keysyms.ofChar(0x07))
        assertNull(Keysyms.ofChar(0x85))
    }

    @Test
    fun keysThatArentCharacters() {
        assertEquals(Keysyms.BACKSPACE, Keysyms.ofKeyCode(KeyEvent.KEYCODE_DEL))
        assertEquals(Keysyms.DELETE, Keysyms.ofKeyCode(KeyEvent.KEYCODE_FORWARD_DEL))
        assertEquals(Keysyms.F1 + 11, Keysyms.ofKeyCode(KeyEvent.KEYCODE_F12))
        assertEquals(Keysyms.CONTROL_L, Keysyms.ofKeyCode(KeyEvent.KEYCODE_CTRL_LEFT))
        assertNull(Keysyms.ofKeyCode(KeyEvent.KEYCODE_A))
    }

    @Test
    fun typingTapsEachCharacterIncludingOnesOutsideTheBasicPlane() {
        keys.type("aé😀\n")
        assertEquals(listOf("+61", "-61", "+e9", "-e9", "+101f600", "-101f600", "+ff0d", "-ff0d"), sent)
    }

    @Test
    fun latchedModifiersHoldForTheNextKeyOnly() {
        var changes = 0
        keys.onLatchChanged = { changes++ }
        keys.toggle(Keysyms.CONTROL_L)
        keys.toggle(Keysyms.SHIFT_L)
        keys.type("tx")
        assertEquals(listOf("+ffe3", "+ffe1", "+74", "-74", "-ffe1", "-ffe3", "+78", "-78"), sent)
        assertFalse(keys.isLatched(Keysyms.CONTROL_L) || keys.isLatched(Keysyms.SHIFT_L))
        assertEquals(3, changes)
    }

    @Test
    fun aLatchWaitsThroughModifierKeys() {
        keys.toggle(Keysyms.CONTROL_L)
        keys.down(Keysyms.SHIFT_L)
        keys.down('a'.code)
        keys.up('a'.code)
        keys.up(Keysyms.SHIFT_L)
        assertEquals(listOf("+ffe1", "+ffe3", "+61", "-61", "-ffe3", "-ffe1"), sent)
    }

    @Test
    fun anUntoggledLatchSendsNothing() {
        keys.toggle(Keysyms.ALT_L)
        keys.toggle(Keysyms.ALT_L)
        keys.tap(Keysyms.ESCAPE)
        assertEquals(listOf("+ff1b", "-ff1b"), sent)
    }

    @Test
    fun aHeldModifierStaysDownForEveryKeyUntilLifted() {
        keys.hold(Keysyms.SHIFT_L)
        keys.tap(Keysyms.LEFT)
        keys.tap(Keysyms.LEFT)
        keys.release(Keysyms.SHIFT_L, tapped = true)
        assertEquals(listOf("+ffe1", "+ff51", "-ff51", "+ff51", "-ff51", "-ffe1"), sent)
        assertFalse(keys.isLatched(Keysyms.SHIFT_L))
    }

    @Test
    fun aModifierHeldAloneIsATapAndSendsNothing() {
        keys.hold(Keysyms.ALT_L)
        keys.release(Keysyms.ALT_L, tapped = true)
        assertEquals(emptyList<String>(), sent)
        assertTrue(keys.isLatched(Keysyms.ALT_L))
        keys.hold(Keysyms.CONTROL_L)
        keys.release(Keysyms.CONTROL_L, tapped = false)
        assertFalse(keys.isLatched(Keysyms.CONTROL_L))
    }

    @Test
    fun aHeldModifierThatIsAlsoLatchedIsPressedOnce() {
        keys.toggle(Keysyms.CONTROL_L)
        keys.toggle(Keysyms.SHIFT_L)
        keys.hold(Keysyms.SHIFT_L)
        keys.tap('a'.code)
        keys.tap('b'.code)
        keys.release(Keysyms.SHIFT_L, tapped = true)
        assertEquals(listOf("+ffe1", "+ffe3", "+61", "-61", "-ffe3", "+62", "-62", "-ffe1"), sent)
        assertFalse(keys.isLatched(Keysyms.SHIFT_L) || keys.isLatched(Keysyms.CONTROL_L))
    }

    @Test
    fun theSharedStartNeverSplitsACharacter() {
        assertEquals(3, sharedStart("abc", "abd".replace('d', 'c')))
        assertEquals(2, sharedStart("abc", "abd"))
        // Two emoji sharing their first half.
        assertEquals(1, sharedStart("a\uD83D\uDE00", "a\uD83D\uDE01"))
    }

    @Test
    fun onlyCharactersBeyondAsciiAreOutsideTheKeymap() {
        assertEquals(false, Keysyms.outsideKeymap('a'.code))
        assertEquals(false, Keysyms.outsideKeymap(Keysyms.RETURN))
        assertEquals(true, Keysyms.outsideKeymap(Keysyms.ofChar(0xe9)!!))
        assertEquals(true, Keysyms.outsideKeymap(Keysyms.ofChar(0x1f600)!!))
    }

    @Test
    fun textMixingTheKeymapAndBeyondGoesOneWay() {
        val plain = mutableListOf<Int>()
        val typed = mutableListOf<Int>()
        val keys = ViewerKeys({ down, keysym -> if (down) plain += keysym }, { down, keysym -> if (down) typed += keysym })
        keys.type("ab")
        assertEquals(listOf('a'.code, 'b'.code), plain)
        plain.clear()
        keys.type("a\u00e9")
        assertEquals(emptyList<Int>(), plain)
        assertEquals(listOf('a'.code, 0xe9), typed)
    }

    @Test
    fun releasingAllLetsGoOfWhatTheRowHolds() {
        val sent = mutableListOf<Pair<Boolean, Int>>()
        val keys = ViewerKeys({ down, keysym -> sent += down to keysym })
        keys.hold(Keysyms.ALT_L)
        keys.tap('a'.code)
        sent.clear()
        keys.releaseAll()
        assertEquals(listOf(false to Keysyms.ALT_L), sent)
    }

    @Test
    fun theRowsModifiersAreOnWhileTheirKeyIsSent() {
        val on = mutableListOf<Boolean>()
        lateinit var keys: ViewerKeys
        keys = ViewerKeys({ _, keysym -> if (keysym == 'a'.code) on += keys.modifiersOn })
        keys.toggle(Keysyms.SHIFT_L)
        keys.type("aa")
        keys.hold(Keysyms.SHIFT_L)
        keys.type("a")
        keys.release(Keysyms.SHIFT_L, tapped = true)
        // A hardware keyboard's own Shift isn't the row's.
        keys.down(Keysyms.SHIFT_L)
        keys.type("a")
        assertEquals(listOf(true, true, false, false, true, true, false, false), on)
    }

    @Test
    fun onlyAKeyThatEndsASelectionIsTakenToLeaveNone() {
        val keys = KeyPresses()
        fun press(vararg keysyms: Int): FieldSync.Press {
            val last = keysyms.map { keys.key(true, it) }.last()
            keysyms.reversed().forEach { keys.key(false, it) }
            assertFalse(keys.modifierDown)
            return last
        }
        // A hardware keyboard's Ctrl+A and Shift+Home, and a keyboard's Select all: pressed by no latch of the row.
        assertEquals(FieldSync.Press.SELECT, press(Keysyms.CONTROL_L, 'a'.code))
        assertEquals(FieldSync.Press.SELECT, press(Keysyms.SHIFT_R, Keysyms.HOME))
        assertEquals(FieldSync.Press.SELECT, press(Keysyms.CONTROL_L, Keysyms.SHIFT_L, 'z'.code))
        // What was selected from a menu stays.
        assertEquals(FieldSync.Press.SELECT, press(Keysyms.ESCAPE))
        assertEquals(FieldSync.Press.SELECT, press(Keysyms.F1))
        assertEquals(FieldSync.Press.SELECT, press(Keysyms.SHIFT_L))
        assertEquals(FieldSync.Press.MOVE, press(Keysyms.HOME))
        assertEquals(FieldSync.Press.MOVE, press(Keysyms.BACKSPACE))
        assertEquals(FieldSync.Press.MOVE, press('a'.code))
        assertEquals(FieldSync.Press.MOVE, press(Keysyms.SHIFT_L, 'A'.code))
        assertEquals(FieldSync.Press.MOVE, press(Keysyms.ofChar(0x3b1)!!))
    }
}
