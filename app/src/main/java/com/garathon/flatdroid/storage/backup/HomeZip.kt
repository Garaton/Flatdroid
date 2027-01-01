package com.garathon.flatdroid.storage.backup

import com.garathon.flatdroid.storage.Names
import com.garathon.flatdroid.util.io.Confined
import com.garathon.flatdroid.util.io.copySparse
import com.garathon.flatdroid.util.io.copyWithProgress
import com.garathon.flatdroid.util.io.writeAtomically
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Zips folders (a home, an app's settings) with java.util.zip, and extracts such zips. Links are
 * left out (a zip can't hold them as such, and following one could export files outside the
 * folder); file modes aren't kept.
 */
object HomeZip {
    /** Folders Flatdroid binds from elsewhere over a home: an app's settings and cache, not its files. */
    val SETTINGS_DIRS = setOf(".config", ".local", ".pki", ".var", ".cache")

    /** A folder to zip: its contents go under [prefix] (empty or ending in "/"), without the paths in [exclude] (relative to [dir]). */
    data class Part(val dir: File, val prefix: String = "", val exclude: Set<String> = emptySet())

    /** A home's files: everything but the settings directories bound over it. */
    fun write(dir: File, out: OutputStream, isLink: (File) -> Boolean, onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }) =
        write(listOf(Part(dir, exclude = SETTINGS_DIRS)), out, isLink, onProgress)

    /** Writes [parts] to [out]; [onProgress] gets bytes written so far and the total. */
    fun write(parts: List<Part>, out: OutputStream, isLink: (File) -> Boolean, onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }) {
        val entries = mutableListOf<Pair<String, File>>()
        fun collect(file: File, relative: String, part: Part) {
            // A folder the app closed (mode 000) is opened first, as when deleting; one that still can't be listed must not pass for empty.
            if (!file.canRead() || !file.canExecute()) {
                file.setReadable(true, true)
                file.setExecutable(true, true)
            }
            val children = file.listFiles() ?: throw IOException("Could not read the folder $relative")
            for (child in children.sortedBy { it.name }) {
                val path = relative + child.name
                if (path in part.exclude || isLink(child)) continue
                if (child.isDirectory) {
                    entries += "${part.prefix}$path/" to child
                    collect(child, "$path/", part)
                } else if (child.isFile) {
                    if (!child.canRead()) child.setReadable(true, true)
                    entries += part.prefix + path to child
                }
            }
        }
        for (part in parts) {
            // An app can put a link where its folder was: followed, it would export another folder.
            if (isLink(part.dir) || !part.dir.isDirectory) continue
            if (part.prefix.isNotEmpty()) entries += part.prefix to part.dir
            collect(part.dir, "", part)
        }
        val total = entries.sumOf { (name, file) -> if (name.endsWith("/")) 0L else file.length() }
        var done = 0L
        val zip = ZipOutputStream(out)
        // Homes are mostly pictures, video and archives already compressed; deflating them hard
        // on a phone costs time for nearly nothing.
        zip.setLevel(Deflater.BEST_SPEED)
        for ((name, file) in entries) {
            zip.putNextEntry(ZipEntry(name).apply { time = file.lastModified() })
            if (!name.endsWith("/")) {
                val before = done
                file.inputStream().use { input -> input.copyWithProgress(zip) { copied -> done = before + copied; onProgress(done, total) } }
            }
            zip.closeEntry()
        }
        zip.finish()
        zip.flush()
    }

    /** What to do with a file the zip holds when the destination already has one by that name. */
    enum class Clash {
        /** Keep both: the zip's gets "name (1)" and so on. */
        RENAME,
        /** The zip's replaces it. */
        REPLACE,
        /** The one there stays; the zip's isn't extracted. */
        SKIP,
    }

    /**
     * [skipped]: entries that would have left the destination; [kept]: files already there that
     * [Clash.SKIP] kept; [complete]: the zip ends as a zip does. One that was cut off, or a file that
     * never was a zip, reads as a shorter or empty one without an error.
     */
    data class Extracted(val files: Int, val skipped: Int, val kept: Int = 0, val complete: Boolean = true)

    /**
     * A zip entry's name as a safe relative path ("a/b.txt"), or null for one that could leave
     * the destination: absolute, with "..", "." or empty parts.
     */
    fun relative(name: String): String? {
        val path = name.replace('\\', '/').trimEnd('/')
        if (path.isEmpty() || path.startsWith("/")) return null
        if (path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        return path
    }

    /**
     * Extracts [input] (a zip). [destination] maps each entry's safe relative path to where it
     * goes, or null to skip it; every destination must stay inside [base] once links are
     * resolved, or the entry is skipped. Each file is written beside its destination and then
     * renamed into place, so one that fails half-way leaves nothing, and a replaced file stays as
     * it was. Stops with an error when less than [minFreeBytes] would be left on [base]'s storage.
     *
     * To continue an extraction that stopped, [skipEntries] entries (counted as [onEntry] reports
     * them, each once it is fully handled) are passed over, and [onResume] gets the destination of
     * the first one handled (where a write cut off by the stop was); the result counts only the
     * rest.
     */
    fun extract(
        input: InputStream,
        base: File,
        destination: (String) -> File?,
        clash: Clash,
        minFreeBytes: Long = MIN_FREE_BYTES,
        skipEntries: Int = 0,
        onEntry: (done: Int) -> Unit = {},
        onResume: (File) -> Unit = {},
    ): Extracted {
        val basePath = base.canonicalPath
        var files = 0
        var skipped = 0
        var kept = 0
        var written = 0L
        var index = 0
        var complete = false
        val tail = ZipTail(input)
        ZipInputStream(tail).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (Thread.interrupted()) throw InterruptedException()
                index++
                if (index <= skipEntries) continue
                val dest = relative(entry.name)?.let(destination)
                if (index == skipEntries + 1 && skipEntries > 0 && dest != null) onResume(dest)
                when {
                    dest == null || !inside(dest.parentFile ?: dest, basePath) || (dest.exists() && !inside(dest, basePath)) -> skipped++
                    entry.isDirectory -> if (!dest.isDirectory && !dest.mkdirs()) skipped++
                    dest.exists() && clash == Clash.SKIP -> kept++
                    else -> {
                        dest.parentFile?.mkdirs()
                        val target = when {
                            !dest.exists() -> dest
                            clash == Clash.REPLACE && dest.isFile -> dest
                            else -> Names.unique(dest.parentFile!!, dest.name)
                        }
                        target.writeAtomically(durable = false) { out ->
                            var checked = written
                            val before = written
                            // Holes the zip couldn't keep are made again ([copySparse]).
                            zip.copySparse(out) { copied ->
                                written = before + copied
                                if (written - checked >= CHECK_SPACE_EVERY) {
                                    checked = written
                                    if (base.usableSpace < minFreeBytes) throw IOException("Not enough free storage")
                                }
                            }
                        }
                        if (runnable(target)) target.setExecutable(true, true)
                        files++
                    }
                }
                onEntry(index)
            }
            complete = tail.endsAsZip()
        }
        return Extracted(files, skipped, kept, complete)
    }

    /**
     * Keeps the last bytes read of a zip, for the record every zip ends with (the "end of central
     * directory"), which ZipInputStream never looks at.
     */
    private class ZipTail(input: InputStream) : FilterInputStream(input) {
        private val ring = ByteArray(END_RECORD + MAX_COMMENT)
        private var total = 0L

        override fun read(): Int = super.read().also { if (it >= 0) keep(byteArrayOf(it.toByte()), 0, 1) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) keep(b, off, it) }

        private fun keep(from: ByteArray, off: Int, len: Int) {
            var at = off + maxOf(0, len - ring.size)
            total += at - off
            while (at < off + len) {
                val to = (total % ring.size).toInt()
                val n = minOf(off + len - at, ring.size - to)
                System.arraycopy(from, at, ring, to, n)
                at += n
                total += n
            }
        }

        /** Reads what is left and says whether a whole end record is in it. */
        fun endsAsZip(): Boolean {
            val rest = ByteArray(8192)
            while (read(rest, 0, rest.size) >= 0) if (Thread.interrupted()) throw InterruptedException()
            val held = minOf(total, ring.size.toLong()).toInt()
            fun at(i: Int): Int = ring[((total - held + i) % ring.size).toInt()].toInt() and 0xff
            for (i in held - END_RECORD downTo 0) {
                if (at(i) != 'P'.code || at(i + 1) != 'K'.code || at(i + 2) != 5 || at(i + 3) != 6) continue
                if (i + END_RECORD + (at(i + 20) or (at(i + 21) shl 8)) <= held) return true
            }
            return false
        }

        private companion object {
            const val END_RECORD = 22
            const val MAX_COMMENT = 65535
        }
    }

    private fun inside(file: File, basePath: String): Boolean = Confined.within(file, basePath)

    /**
     * A program by its first bytes (an ELF file, or a script's `#!`): the zip doesn't keep modes
     * (Java's zip writes none, and a zip from elsewhere may not either), so everything is made
     * without them, and a program has to be executable again to run (a Java runtime in app data).
     */
    internal fun runnable(file: File): Boolean {
        val head = ByteArray(4)
        val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(-1)
        return (n >= 4 && head[0] == 0x7f.toByte() && head[1] == 'E'.code.toByte() && head[2] == 'L'.code.toByte() && head[3] == 'F'.code.toByte()) ||
            (n >= 2 && head[0] == '#'.code.toByte() && head[1] == '!'.code.toByte())
    }

    private const val MIN_FREE_BYTES = 200L shl 20
    private const val CHECK_SPACE_EVERY = 16L shl 20
}
