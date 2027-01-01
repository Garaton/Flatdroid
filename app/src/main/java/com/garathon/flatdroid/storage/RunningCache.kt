package com.garathon.flatdroid.storage

import com.garathon.flatdroid.setup.rootfs.TarFs
import com.garathon.flatdroid.setup.rootfs.deleteTree
import java.io.File

/**
 * An app's cache while it runs: moved from the cache ([cache], `cache/appcache`) into the work
 * folder ([running], `work/appcache`), where Android doesn't clear it when storage runs low, and
 * moved back when the session ends. A rename within one partition, so nothing is copied, and the
 * files keep the cache group, which Android counts as cache.
 */
class RunningCache(private val cache: File, private val running: File, private val fs: TarFs) {
    /**
     * Moves [appId]'s cache into the work folder: false when it stays in the cache for this launch
     * (the rename failed, as it can where storage is counted by project quota).
     */
    fun take(appId: String): Boolean {
        val from = File(cache, appId)
        val to = File(running, appId)
        if (exists(to)) putBack(appId)
        running.mkdirs()
        // Made in the cache, whose folders pass their group on, so Android counts it as cache once it is back.
        if (!exists(from)) from.mkdirs()
        return from.renameTo(to)
    }

    /** Moves [appId]'s cache back into the cache; one that can't be moved is deleted, as the work folder holds only running sessions. */
    fun putBack(appId: String) {
        val from = File(running, appId)
        val to = File(cache, appId)
        if (!exists(from)) return
        cache.mkdirs()
        // Nothing writes there while the app runs: an earlier one (a failed move back) is older.
        if (exists(to)) fs.deleteTree(to)
        if (!from.renameTo(to)) fs.deleteTree(from)
    }

    /** Every cache an ended run left in the work folder, moved back (at Flatdroid's start, before any session). */
    fun putBackAll() {
        for (name in running.list().orEmpty()) putBack(name)
        running.delete()
    }

    private fun exists(file: File) = file.exists() || fs.isSymlink(file)
}
