package com.garathon.flatdroid.util.image

import java.io.File
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Files by key in [dir] (each named by its key's SHA-1), at most about [maxBytes] in all: past
 * that, the files used longest ago go first. A file is written under a temporary name and renamed,
 * so a half-written one is never read. The cache can vanish at any time: a missing file is simply
 * made again.
 */
class ImageDiskCache(val dir: File, private val maxBytes: Long) {
    private val lock = Any()
    /** What the folder holds, counted when first needed; null until then. */
    private var total: Long? = null

    /** The file for [key], or null when there is none. Marked as used. */
    fun get(key: String): File? {
        val file = fileFor(key)
        if (!file.isFile) return null
        file.setLastModified(System.currentTimeMillis())
        return file
    }

    /** Writes [key]'s file with [write]; false if it couldn't be (the cache then just doesn't have it). */
    fun put(key: String, write: (OutputStream) -> Unit): Boolean {
        val file = fileFor(key)
        val temporary = File(dir, file.name + ".tmp-" + Thread.currentThread().id)
        try {
            dir.mkdirs()
            temporary.outputStream().use(write)
            val size = temporary.length()
            val replaced = file.length()
            if (!temporary.renameTo(file)) return false
            synchronized(lock) {
                total = total?.let { it + size - replaced }
                if ((total ?: count()) > maxBytes) trim()
            }
            return true
        } catch (_: Exception) {
            return false
        } finally {
            temporary.delete()
        }
    }

    fun clear() = synchronized(lock) {
        dir.deleteRecursively()
        total = 0
    }

    /** Oldest first until under [maxBytes] (to 90%, so the next few writes don't each trim again). */
    private fun trim() {
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        var size = files.sumOf { it.length() }
        val target = maxBytes / 10 * 9
        for (file in files) {
            if (size <= target) break
            val length = file.length()
            if (file.delete()) size -= length
        }
        total = size
    }

    private fun count(): Long = (dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L).also { total = it }

    private fun fileFor(key: String) = File(dir, name(key))

    companion object {
        /** A key's file name: its SHA-1 in hex. */
        fun name(key: String): String =
            MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
