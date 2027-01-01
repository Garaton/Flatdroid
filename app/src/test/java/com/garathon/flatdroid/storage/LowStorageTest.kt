package com.garathon.flatdroid.storage

import org.junit.Assert.assertEquals
import org.junit.Test

class LowStorageTest {
    @Test
    fun aLargePartitionIsCappedAt500MiBAndClearedUpTo1000MiB() {
        // A 20 GB partition: 5% is over the cap. Android asked for 1,048,576,000 bytes there.
        val low = LowStorage.lowBytes(20_896_736L shl 10, LowStorage.defaultPercent(33), LowStorage.DEFAULT_MAX_BYTES)
        assertEquals(500L shl 20, low)
        assertEquals(1_048_576_000L, LowStorage.clearsUpTo(low, 33))
    }

    @Test
    fun aSmallPartitionUsesItsShare() {
        val low = LowStorage.lowBytes(4_000L shl 20, LowStorage.defaultPercent(33), LowStorage.DEFAULT_MAX_BYTES)
        assertEquals(200L shl 20, low)
    }

    @Test
    fun android7StartsWithATenthAndClearsUpToOneAndAHalf() {
        val low = LowStorage.lowBytes(4_000L shl 20, LowStorage.defaultPercent(24), LowStorage.DEFAULT_MAX_BYTES)
        assertEquals(400L shl 20, low)
        assertEquals(600L shl 20, LowStorage.clearsUpTo(low, 24))
    }
}
