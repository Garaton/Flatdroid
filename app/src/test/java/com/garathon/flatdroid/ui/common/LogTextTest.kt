package com.garathon.flatdroid.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LogTextTest {
    @Test
    fun shortLogShownWhole() {
        val tail = LogTail.of(listOf("a", "bc"), maxLines = 10, maxChars = 100)
        assertEquals("a\nbc", tail.text)
        assertEquals(0, tail.hidden)
    }

    @Test
    fun longLogShownByItsLastLines() {
        val lines = List(10) { "line $it" }
        val byLines = LogTail.of(lines, maxLines = 3, maxChars = 1_000)
        assertEquals("line 7\nline 8\nline 9", byLines.text)
        assertEquals(7, byLines.hidden)
        // Each line takes 7 characters with its line break: two fit in 15.
        val byChars = LogTail.of(lines, maxLines = 100, maxChars = 15)
        assertEquals("line 8\nline 9", byChars.text)
        assertEquals(8, byChars.hidden)
    }

    @Test
    fun overlongLastLineCutAtItsStart() {
        val tail = LogTail.of(listOf("first", "0123456789"), maxLines = 10, maxChars = 4)
        assertEquals("6789", tail.text)
        assertEquals(1, tail.hidden)
    }

    @Test
    fun emptyLog() {
        val tail = LogTail.of(emptyList())
        assertEquals("", tail.text)
        assertEquals(0, tail.hidden)
    }

    @Test
    fun linesDroppedAtTheStartAndAddedAtTheEnd() {
        assertEquals(0, droppedLines("a\nb", "a\nb\nc"))
        assertEquals(2, droppedLines("a\nb\nc", "b\nc\nd"))
        assertEquals(4, droppedLines("a\nb\nc", "c"))
        assertEquals(0, droppedLines("", "x"))
        assertNull(droppedLines("a\nb", "x\ny"))
    }
}
