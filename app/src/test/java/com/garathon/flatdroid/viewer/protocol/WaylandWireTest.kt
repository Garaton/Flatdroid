package com.garathon.flatdroid.viewer.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WaylandWireTest {
    private fun ints(vararg values: Int): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.nativeOrder())
        values.forEach(buffer::putInt)
        return buffer.array()
    }

    @Test
    fun aMessageHasItsSizeAndOpcodeInOneWord() {
        assertArrayEquals(ints(1, (12 shl 16) or 1, 2), WaylandWire.message(1, 1, 2))
    }

    @Test
    fun stringsCountTheirNulAndArePaddedTo4Bytes() {
        val message = WaylandWire.message(5, 0, "abc") // 3 + NUL: 4 bytes, no more padding
        assertEquals(8 + 4 + 4, message.size)
        assertEquals(8 + 4 + 8, WaylandWire.message(5, 0, "abcd").size) // 4 + NUL + 3 of padding
    }

    @Test
    fun wholeMessagesAreParsedAndAPartOneLeft() {
        val first = WaylandWire.message(2, 0, 7, "wl_seat", 9)
        val second = WaylandWire.message(3, 1, 4)
        val data = first + second
        val (events, used) = WaylandWire.parse(data, data.size - 2)
        assertEquals(first.size, used)
        assertEquals(1, events.size)
        val event = events[0]
        assertEquals(2, event.target)
        assertEquals(7, event.int())
        assertEquals("wl_seat", event.string())
        assertEquals(9, event.int())
    }

    @Test(expected = java.io.IOException::class)
    fun aStringLongerThanItsMessageIsRefused() {
        val (events, _) = WaylandWire.parse(ints(2, (16 shl 16), 1, 0x7ffffff0), 16)
        events[0].int()
        events[0].string()
    }

    @Test(expected = java.io.IOException::class)
    fun aNegativeStringLengthIsRefused() {
        val (events, _) = WaylandWire.parse(ints(2, (12 shl 16), -16), 12)
        events[0].string()
    }

    @Test
    fun usKeysAreOnTheirOwnKeyCodesWithShiftsLevel() {
        val keymap = WaylandWire.Keymap()
        // Linux's KEY_Z is 44, KEY_S 31, KEY_LEFTCTRL 29.
        assertEquals(44 to 0, keymap.key('z'.code))
        assertEquals(44 to 1, keymap.key('Z'.code))
        assertEquals(31 to 0, keymap.key('s'.code))
        assertEquals(29 to 0, keymap.key(0xffe3))
        assertEquals(43 to 1, keymap.key('|'.code))
        val text = keymap.text()
        assert("<K44> = 52;" in text)
        assert("key <K44> { type = \"TWO_LEVEL\", [ 0x7a, 0x5a ] };" in text)
        assert("modifier_map Control { <K29>, <K97> };" in text)
    }

    @Test
    fun otherKeysymsGetFreeCodesUntilTheyRunOut() {
        val keymap = WaylandWire.Keymap()
        assertNull(keymap.key(0xe9))
        keymap.add(0xe9)
        keymap.add(0x0101f600)
        val (e, level) = keymap.key(0xe9)!!
        assertEquals(0, level)
        assertEquals(183, e) // F13 first
        assertNotEquals(e, keymap.key(0x0101f600)!!.first)
        assert("key <K183> { [ 0xe9 ] };" in keymap.text())
        // Full: the earlier ones go, the US keys stay.
        repeat(1000) { keymap.add(0x01000100 + it) }
        assertNull(keymap.key(0xe9))
        assertEquals(44 to 0, keymap.key('z'.code))
        val codes = (0x01000100 until 0x01000100 + 1000).mapNotNull { keymap.key(it)?.first }
        assertEquals(codes.size, codes.toSet().size)
        assert(codes.none { it in listOf(44, 29, 57) } && codes.all { it in 1..247 })
    }

    @Test
    fun aCutCopyEndsWithWholeCharacters() {
        val text = "a€😀".toByteArray()
        assertEquals(text.size, WaylandWire.wholeUtf8(text))
        // € (3 bytes) cut after 1 or 2 of them; 😀 (4 bytes) after 1 to 3.
        assertEquals(1, WaylandWire.wholeUtf8(text.copyOf(2)))
        assertEquals(1, WaylandWire.wholeUtf8(text.copyOf(3)))
        for (cut in 5..7) assertEquals(4, WaylandWire.wholeUtf8(text.copyOf(cut)))
        assertEquals(0, WaylandWire.wholeUtf8(ByteArray(0)))
        assertEquals(3, WaylandWire.wholeUtf8("abc".toByteArray()))
    }

    @Test
    fun aCharacterTheUsersKeyboardHasOnShiftGoesWithoutIt() {
        val keymap = WaylandWire.Keymap()
        val shift = setOf(0xffe1)
        // Shift+7 on a German keyboard, Shift+1 on a French one.
        assertTrue(keymap.withoutShift('/'.code, shift))
        assertTrue(keymap.withoutShift('1'.code, setOf(0xffe2)))
        // On Shift here too, no Shift held, or a shortcut.
        assertFalse(keymap.withoutShift('A'.code, shift))
        assertFalse(keymap.withoutShift('/'.code, emptySet()))
        assertFalse(keymap.withoutShift('/'.code, shift + 0xffe3))
        // Shift+Left selects, Shift+Tab goes back.
        assertFalse(keymap.withoutShift(0xff51, shift))
        assertFalse(keymap.withoutShift(0xff09, shift))
    }
}
