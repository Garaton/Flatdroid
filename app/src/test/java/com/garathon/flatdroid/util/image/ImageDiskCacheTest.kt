package com.garathon.flatdroid.util.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageDiskCacheTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun aFileIsFoundByItsKey() {
        val cache = ImageDiskCache(folder.newFolder("cache"), 1000)
        assertNull(cache.get("a"))
        assertTrue(cache.put("a") { it.write(ByteArray(10)) })
        assertEquals(10L, cache.get("a")!!.length())
        assertNull(cache.get("b"))
    }

    @Test
    fun namesAreTheKeysSha1() {
        assertEquals(40, ImageDiskCache.name("/a/b.svg|10|20|192").length)
        assertEquals(ImageDiskCache.name("x"), ImageDiskCache.name("x"))
        assertNotEquals(ImageDiskCache.name("/a/b.svg|10|20|192"), ImageDiskCache.name("/a/b.svg|11|20|192"))
    }

    @Test
    fun theFilesUsedLongestAgoGoPastTheLimit() {
        val dir = folder.newFolder("cache")
        val cache = ImageDiskCache(dir, 300)
        for ((i, key) in listOf("a", "b", "c").withIndex()) {
            cache.put(key) { it.write(ByteArray(100)) }
            dir.listFiles()!!.forEach { if (it.name == ImageDiskCache.name(key)) it.setLastModified(1_000_000L * (i + 1)) }
        }
        // "a" used again: "b" is now the oldest.
        assertNotNull(cache.get("a"))
        cache.put("d") { it.write(ByteArray(100)) }
        assertNull(cache.get("b"))
        assertNotNull(cache.get("a"))
        assertNotNull(cache.get("d"))
    }

    @Test
    fun aFailedWriteLeavesNothing() {
        val dir = folder.newFolder("cache")
        val cache = ImageDiskCache(dir, 1000)
        assertFalse(cache.put("a") { throw java.io.IOException("full") })
        assertNull(cache.get("a"))
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test
    fun clearEmptiesIt() {
        val cache = ImageDiskCache(folder.newFolder("cache"), 1000)
        cache.put("a") { it.write(ByteArray(10)) }
        cache.clear()
        assertNull(cache.get("a"))
        assertTrue(cache.put("b") { it.write(ByteArray(10)) })
    }
}
