package com.garathon.flatdroid.viewer.clipboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImageTypesTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun imagesAreToldByTheirFirstBytes() {
        assertEquals(ImageTypes.PNG, ImageTypes.sniff(bytes(0x89, 'P'.code, 'N'.code, 'G'.code, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 13)))
        assertEquals(ImageTypes.JPEG, ImageTypes.sniff(bytes(0xff, 0xd8, 0xff, 0xe0)))
        assertEquals(ImageTypes.GIF, ImageTypes.sniff("GIF89a".toByteArray()))
        assertEquals(ImageTypes.GIF, ImageTypes.sniff("GIF87a".toByteArray()))
        assertEquals(ImageTypes.WEBP, ImageTypes.sniff("RIFF\u0000\u0001\u0000\u0000WEBPVP8 ".toByteArray()))
    }

    @Test
    fun otherBytesAreNoImage() {
        assertNull(ImageTypes.sniff("<html><body>".toByteArray()))
        assertNull(ImageTypes.sniff("RIFF\u0000\u0001\u0000\u0000WAVE".toByteArray()))
        assertNull(ImageTypes.sniff("BM".toByteArray()))
        assertNull(ImageTypes.sniff(ByteArray(0)))
    }

    @Test
    fun aShortHeadIsNoImage() {
        val png = bytes(0x89, 'P'.code, 'N'.code, 'G'.code, 0x0d, 0x0a, 0x1a, 0x0a)
        assertNull(ImageTypes.sniff(png, 7))
        assertNull(ImageTypes.sniff("RIFF\u0000\u0001\u0000\u0000WEB".toByteArray()))
    }

    @Test
    fun androidImagesAreOfferedInTheirTypeAndPng() {
        assertEquals(listOf(ImageTypes.JPEG, ImageTypes.PNG), ImageTypes.offered(listOf("image/jpeg")))
        assertEquals(listOf(ImageTypes.PNG), ImageTypes.offered(listOf("image/png")))
        assertEquals(listOf(ImageTypes.PNG), ImageTypes.offered(listOf("image/heic")))
        assertEquals(listOf(ImageTypes.PNG), ImageTypes.offered(listOf("image/*")))
        assertEquals(listOf(ImageTypes.WEBP, ImageTypes.PNG), ImageTypes.offered(listOf("IMAGE/WEBP; q=1")))
    }

    @Test
    fun clipsWithoutImagesAreNotOffered() {
        assertNull(ImageTypes.offered(listOf("text/plain")))
        assertNull(ImageTypes.offered(listOf("application/pdf", "text/uri-list")))
        assertNull(ImageTypes.offered(emptyList()))
    }

    @Test
    fun anAppsCopyIsReadInTheBestTypeOffered() {
        assertEquals(ImageTypes.PNG, ImageTypes.copyType(setOf("image/bmp", "image/jpeg", "image/png")))
        assertEquals(ImageTypes.JPEG, ImageTypes.copyType(setOf("image/jpeg", "image/gif")))
        assertNull(ImageTypes.copyType(setOf("image/bmp", "image/tiff", "text/html")))
    }

    @Test
    fun extensionsGoBothWays() {
        for (type in ImageTypes.ALL) assertEquals(type, ImageTypes.ofExtension(ImageTypes.extension(type)!!))
        assertNull(ImageTypes.extension("image/bmp"))
        assertNull(ImageTypes.ofExtension("html"))
    }
}
