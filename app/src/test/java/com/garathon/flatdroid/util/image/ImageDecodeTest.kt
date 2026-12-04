package com.garathon.flatdroid.util.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImageDecodeTest {
    @Test
    fun aPictureFitsTheBoxKeepingItsShape() {
        // A 1248x702 screenshot in a 960x480 row slot: the height decides, too little to halve.
        assertEquals(ImageDecode.Plan(sample = 1, width = 853, height = 480), ImageDecode.plan(1248, 702, 960, 480))
        assertEquals(ImageDecode.Plan(sample = 2, width = 853, height = 480), ImageDecode.plan(2496, 1404, 960, 480))
        // A square icon of 512 to 192: halved once (256 is still at least 192), then scaled.
        assertEquals(ImageDecode.Plan(sample = 2, width = 192, height = 192), ImageDecode.plan(512, 512, 192, 192))
        assertEquals(ImageDecode.Plan(sample = 4, width = 192, height = 192), ImageDecode.plan(1024, 1024, 192, 192))
    }

    @Test
    fun aSmallPictureIsNotEnlarged() {
        assertEquals(ImageDecode.Plan(sample = 1, width = 624, height = 351), ImageDecode.plan(624, 351, 960, 480))
    }

    @Test
    fun aPictureWithoutASizeOrTooManyPixelsIsRefused() {
        assertNull(ImageDecode.plan(0, 10, 100, 100))
        assertNull(ImageDecode.plan(10, -1, 100, 100))
        assertNull(ImageDecode.plan(10, 10, 0, 100))
        assertNull(ImageDecode.plan(5000, 5000, 100, 100))
        // Exactly the limit is allowed.
        assertEquals(100, ImageDecode.plan(4096, 4096, 100, 100)!!.width)
    }
}
