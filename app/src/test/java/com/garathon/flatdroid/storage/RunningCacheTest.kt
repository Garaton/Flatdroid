package com.garathon.flatdroid.storage

import com.garathon.flatdroid.setup.rootfs.JvmTarFs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RunningCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    private val id = "org.xfce.mousepad"
    private val cache by lazy { tmp.newFolder("cache", "appcache") }
    private val running by lazy { File(tmp.root, "work/appcache") }
    private val runningCache by lazy { RunningCache(cache, running, JvmTarFs) }

    @Test
    fun theCacheMovesToTheWorkFolderAndBack() {
        File(cache, "$id/fontconfig").mkdirs()
        File(cache, "$id/fontconfig/cache-1").writeText("fonts")
        assertTrue(runningCache.take(id))
        assertFalse(File(cache, id).exists())
        assertEquals("fonts", File(running, "$id/fontconfig/cache-1").readText())
        File(running, "$id/new").writeText("written while running")
        runningCache.putBack(id)
        assertFalse(File(running, id).exists())
        assertEquals("fonts", File(cache, "$id/fontconfig/cache-1").readText())
        assertEquals("written while running", File(cache, "$id/new").readText())
    }

    @Test
    fun aClearedCacheStartsEmptyInTheWorkFolder() {
        assertTrue(runningCache.take(id))
        assertTrue(File(running, id).isDirectory)
        runningCache.putBack(id)
        assertTrue(File(cache, id).isDirectory)
    }

    @Test
    fun theWorkFolderOneIsNewerThanOneInTheCache() {
        File(running, id).mkdirs()
        File(running, "$id/newer").writeText("1")
        File(cache, "$id/older").apply { parentFile!!.mkdirs() }.writeText("0")
        runningCache.putBack(id)
        assertEquals(listOf("newer"), File(cache, id).list()!!.toList())
    }

    @Test
    fun aStartMovesEveryLeftoverBackAndLeavesNoFolder() {
        File(running, "$id/a").mkdirs()
        File(running, "org.gnome.Logs/b").mkdirs()
        runningCache.putBackAll()
        assertTrue(File(cache, "$id/a").isDirectory)
        assertTrue(File(cache, "org.gnome.Logs/b").isDirectory)
        assertFalse(running.exists())
    }

    @Test
    fun aLinkTheAppLeftMovesAsALink() {
        val outside = tmp.newFolder("outside")
        File(outside, "keep").writeText("x")
        running.mkdirs()
        JvmTarFs.symlink(outside.path, File(running, id))
        runningCache.putBack(id)
        assertTrue(JvmTarFs.isSymlink(File(cache, id)))
        assertEquals("x", File(outside, "keep").readText())
    }
}
