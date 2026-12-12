package com.garathon.flatdroid.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmTest {
    @Test
    fun bytesAreWholeFrames() {
        assertEquals(1920, Pcm.bytesFor(48_000, 1, 20))
        assertEquals(11_520, Pcm.bytesFor(48_000, 2, 60))
        assertEquals(1764, Pcm.bytesFor(44_100, 2, 10))
        assertEquals(4, Pcm.bytesFor(48_000, 2, 0))
    }

    @Test
    fun aChunkLastsAsLongAsItWasMadeFor() {
        assertEquals(100_000_000L, Pcm.nanosFor(48000, 2, Pcm.bytesFor(48000, 2, 100)))
        assertEquals(10_000_000L, Pcm.nanosFor(44100, 2, Pcm.bytesFor(44100, 2, 10)))
    }

    @Test
    fun silenceIsAllZeroWithinTheLength() {
        assertTrue(Pcm.isSilent(ByteArray(8), 8))
        val buffer = ByteArray(8).also { it[6] = 1 }
        assertFalse(Pcm.isSilent(buffer, 8))
        assertTrue(Pcm.isSilent(buffer, 6))
    }

    @Test
    fun aLookFindsSoundAtTheSamplesItChecks() {
        val buffer = ByteArray(Pcm.LOOK_STRIDE * 2 * 4)
        assertTrue(Pcm.looksSilent(buffer, buffer.size))
        buffer[Pcm.LOOK_STRIDE * 2 * 2 + 1] = 1 // the high byte of a sample it checks
        assertFalse(Pcm.looksSilent(buffer, buffer.size))
        buffer.fill(0)
        buffer[3] = 1 // a sample between two it checks
        assertTrue(Pcm.looksSilent(buffer, buffer.size))
        assertFalse(Pcm.isSilent(buffer, buffer.size))
    }
}
