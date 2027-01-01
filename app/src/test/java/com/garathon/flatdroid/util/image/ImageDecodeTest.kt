package com.garathon.flatdroid.util.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun scalingGoesByTheSideThatLimitsTheSize() {
        // A tall thumbnail in a row slot: the height limits it, so the height is scaled exactly.
        val plan = ImageDecode.plan(624, 649, 960, 480)!!
        assertEquals(ImageDecode.Plan(sample = 1, width = 462, height = 480), plan)
        assertEquals(649 to 480, ImageDecode.scaling(plan, 624, 649))
        // A wide one: the width.
        assertEquals(1248 to 853, ImageDecode.scaling(ImageDecode.plan(1248, 702, 960, 480)!!, 1248, 702))
        // Already the size: no scaling.
        assertNull(ImageDecode.scaling(ImageDecode.plan(624, 351, 960, 480)!!, 624, 351))
    }

    @Test
    fun scaledAsAndroidDoesNoSideGoesOverItsBox() {
        // Android's own rounding: (int) (side * (target / density) + 0.5f), on each side.
        fun scaled(side: Int, density: Int, target: Int) = (side * (target.toFloat() / density) + 0.5f).toInt()
        for ((maxWidth, maxHeight) in listOf(720 to 360, 960 to 480, 1260 to 630, 1440 to 720, 192 to 192)) {
            for (width in 300..2800 step 13) for (height in 300..2800 step 7) {
                val plan = ImageDecode.plan(width, height, maxWidth, maxHeight)!!
                val sampledWidth = width / plan.sample
                val sampledHeight = height / plan.sample
                val (density, target) = ImageDecode.scaling(plan, sampledWidth, sampledHeight) ?: (1 to 1)
                val message = "${width}x$height in ${maxWidth}x$maxHeight"
                assertTrue(message, scaled(sampledWidth, density, target) <= maxWidth)
                assertTrue(message, scaled(sampledHeight, density, target) <= maxHeight)
            }
        }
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
