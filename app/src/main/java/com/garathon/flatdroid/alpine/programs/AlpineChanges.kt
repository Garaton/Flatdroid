package com.garathon.flatdroid.alpine.programs

import android.content.Context
import com.garathon.flatdroid.R
import com.garathon.flatdroid.storage.AppData
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.util.io.DirReader
import com.garathon.flatdroid.util.io.readTextUpTo
import com.garathon.flatdroid.util.io.writeAtomically
import com.garathon.flatdroid.util.io.writeTextAtomically
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInput
import java.io.DataInputStream
import java.io.DataOutput
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

/**
 * Alpine safe launch. An Alpine program's root binds Alpine's own folders ([AlpineRoot.DIRS]), and
 * proot has no read-only binds, so the program can change files that Flatdroid's helpers and
 * Flatpak tasks run later in Alpine's wider proot. Before it starts, each entry's change time
 * (ctime, which a process can't set back), inode and size are recorded ([snapshot]); when its
 * session ends, any difference ([changes]) is kept in [changedFile] until the user reinstalls
 * Alpine or keeps it. While it is kept, nothing runs in Alpine ([AlpineEnvironment]).
 *
 * A moved ctime only makes an entry a suspect, as in the Flatpak file check: a file whose content
 * is still what apk installed, and a folder that holds the same entries, are left out ([real]).
 *
 * The record is also written to the work folder ([saveRecord]) until the session's comparison: if
 * Flatdroid is ended while the program runs, the next run compares against it ([checkLeftover]).
 *
 * The same walk finds Alpine's links into link2symlink's store (`.l2s`, Alpine's hard links),
 * which the program's root binds one by one instead of the whole store ([AlpineRoot]).
 */
object AlpineChanges {
    /** An entry's change time (nanoseconds), inode, size and mode (type and permissions). */
    data class Stamp(val ctime: Long, val inode: Long, val size: Long, val mode: Int = 0)

    /**
     * Every entry under [AlpineRoot.DIRS] (relative to the rootfs) and every store entry Alpine's
     * links lead through (host paths); [l2sBinds] are the store's files, each bound at the path
     * Alpine's links name (the store's own entry there is a link to it).
     */
    class Snapshot(val stamps: Map<String, Stamp>, val l2sBinds: List<Pair<String, String>>)

    /** At most this many changed paths are kept and shown. */
    const val MAX_SHOWN = 50

    /** Refused while changes wait for the user ([requireUnchanged]). */
    class ChangedException(message: String) : IOException(message)

    /**
     * Changes waiting for the user: the program that ran, how many paths changed, how many lines
     * their [summary] has, and the first [MAX_SHOWN] of those lines.
     */
    data class Pending(val program: String, val total: Int, val lines: Int, val paths: List<String>)

    private val _pending = MutableStateFlow<Pending?>(null)

    /** [pending] as last read or written, for the screens ([refresh] reads it at start-up). */
    val pendingState: StateFlow<Pending?> = _pending.asStateFlow()

    fun refresh(context: Context) {
        _pending.value = pending(context)
    }

    /** Nothing runs in Alpine while it has changes the user hasn't answered. */
    fun requireUnchanged(context: Context) {
        if (changedFile(context).isFile) throw ChangedException(context.getString(R.string.alpine_changed_refused))
    }

    /**
     * Walks [rootfs]'s [AlpineRoot.DIRS] in C ([NativeSnapshot]): folders in name order, links
     * never followed but into the store, where an entry is followed through a few links to the
     * file it names. Change times are read in nanoseconds on every Android version, so a change
     * right after the walk can't share its time with what was recorded.
     */
    fun snapshot(rootfs: File, l2sDir: File): Snapshot = NativeSnapshot.take(rootfs, l2sDir, AlpineRoot.DIRS)

    /**
     * What an Alpine program changed in [rootfs] since [before] ([changes], then [real], content
     * checked against apk's checksums by path, [installed], read only when needed), and how many
     * entries were suspects.
     */
    fun compare(rootfs: File, l2sDir: File, before: Map<String, Stamp>, installed: () -> Map<String, String>): Pair<Int, List<String>> {
        val after = snapshot(rootfs, l2sDir).stamps
        val suspects = changes(before, after)
        // Read now, after the program: a change to apk's own record is reported too.
        val sums by lazy(installed)
        val real = real(suspects, before, after) { rel ->
            sums[rel]?.let { sum -> runCatching { File(rootfs, rel).inputStream().use { AlpinePackages.matches(sum, it) } }.getOrDefault(false) } == true
        }
        return suspects.size to real
    }

    /** The paths added, removed or changed between [before] and [after], sorted. */
    fun changes(before: Map<String, Stamp>, after: Map<String, Stamp>): List<String> =
        (before.keys + after.keys).filter { before[it] != after[it] }.sorted()

    /**
     * Of [changed] ([changes]), those that leave Alpine different. Left out, with the same inode and
     * mode: a regular file of the same size whose content apk recorded ([sameAsInstalled]: a
     * `touch` or a `chmod` to the same mode moves ctime alone), and a folder that holds the same
     * entries (something was made in it and removed again, as proot's stand-ins for binds are; its
     * entries' own changes are reported each). Also left out: new folders that hold nothing but
     * other new empty folders, and a folder's changed entries when those are all such folders
     * (an office suite making its extension cache in its own install at its first start). Nothing in an
     * empty folder can be loaded or run; a file made in one is reported.
     */
    fun real(changed: List<String>, before: Map<String, Stamp>, after: Map<String, Stamp>, sameAsInstalled: (String) -> Boolean): List<String> {
        val entriesBefore by lazy { entries(before.keys) }
        val entriesAfter by lazy { entries(after.keys) }
        val empty = emptyNewFolders(before, after)
        return changed.filterNot { path ->
            if (path in empty) return@filterNot true
            val was = before[path] ?: return@filterNot false
            val now = after[path] ?: return@filterNot false
            if (was.inode != now.inode || was.mode != now.mode) return@filterNot false
            when (now.mode and DirReader.S_IFMT) {
                DirReader.S_IFDIR -> entriesBefore[path].orEmpty() == entriesAfter[path].orEmpty().filterNot { "$path/$it" in empty }.toSet()
                DirReader.S_IFREG -> was.size == now.size && sameAsInstalled(path)
                else -> false
            }
        }
    }

    /**
     * [changed] as the user reads it: a folder whose own entries are listed is left out (they say
     * what changed in it), and a folder with more than [GROUP_LIMIT] changed entries is one line,
     * its path and how many.
     */
    fun summary(changed: List<String>): List<String> {
        val explained = changed.filter { path -> changed.any { it.startsWith("$path/") } }.toSet()
        val shown = changed - explained
        return shown.groupBy { it.substringBeforeLast('/', "") }.toSortedMap().flatMap { (folder, paths) ->
            if (paths.size > GROUP_LIMIT && folder.isNotEmpty()) listOf("$folder/ (${paths.size})") else paths.sorted()
        }
    }

    /** Folders in [after] but not [before] with no new file, link or other entry anywhere under them. */
    private fun emptyNewFolders(before: Map<String, Stamp>, after: Map<String, Stamp>): Set<String> {
        fun isFolder(path: String) = (after.getValue(path).mode and DirReader.S_IFMT) == DirReader.S_IFDIR
        val added = after.keys.filter { it !in before }
        // Every folder above something new that isn't a folder holds something.
        val holding = HashSet<String>()
        for (path in added) {
            if (isFolder(path)) continue
            var slash = path.lastIndexOf('/')
            while (slash > 0) {
                holding += path.substring(0, slash)
                slash = path.lastIndexOf('/', slash - 1)
            }
        }
        return added.filter { isFolder(it) && it !in holding }.toSet()
    }

    /** Each folder's entry names, from every path under the walk. */
    private fun entries(paths: Set<String>): Map<String, Set<String>> {
        val map = HashMap<String, MutableSet<String>>()
        for (path in paths) {
            val slash = path.lastIndexOf('/')
            if (slash > 0) map.getOrPut(path.substring(0, slash)) { HashSet() } += path.substring(slash + 1)
        }
        return map
    }


    /** Changed entries of one folder shown one by one up to this many ([summary]). */
    const val GROUP_LIMIT = 10

    /**
     * Keeps Alpine's world (the packages asked for by name) as it is before an Alpine program runs,
     * where the program can't reach it: a reset after the program changed Alpine adds back the
     * user's packages from it, not ones the program added ([com.garathon.flatdroid.setup.AlpineReset]).
     */
    fun rememberWorld(context: Context, rootfs: File) {
        val world = File(rootfs, AlpinePackages.WORLD).takeIf { it.isFile }?.let { runCatching { it.readTextUpTo() }.getOrNull() }
        if (world != null) worldBeforeProgram(context).writeTextAtomically(world) else worldBeforeProgram(context).delete()
    }

    /** [rememberWorld]'s copy (Flatdroid's files: it must outlive a restart). */
    fun worldBeforeProgram(context: Context) = File(context.filesDir, "alpine/world-before-program")

    /**
     * The record taken before an Alpine program ([snapshot]), kept in the work folder until its
     * session's comparison. Lost, an ended Flatdroid's program would go unchecked with no way to
     * check it again.
     */
    private fun recordFile(context: Context) = File(AppData.workDir(context), "alpine-before")

    /** [recordFile] left by an earlier run, set aside at start ([setAsideRecord]). */
    private fun earlierRecord(context: Context) = File(AppData.workDir(context), "alpine-before-earlier")

    /** Keeps [stamps], taken before [program] starts, until [dropRecord]. Not synced: it has to outlive Flatdroid, not the phone. */
    fun saveRecord(context: Context, program: String, stamps: Map<String, Stamp>) {
        recordFile(context).writeAtomically(durable = false) { out ->
            DataOutputStream(BufferedOutputStream(out)).run {
                writeRecord(this, program, stamps)
                flush()
            }
        }
    }

    /** The program's session compared Alpine itself, or never started it. */
    fun dropRecord(context: Context) {
        recordFile(context).delete()
    }

    /**
     * At start, before anything of this run can write a record: one there now was left by a run
     * that ended while an Alpine program ran. Set aside for [checkLeftover]; true if there was one.
     */
    fun setAsideRecord(context: Context): Boolean {
        val record = recordFile(context)
        return record.isFile && record.renameTo(earlierRecord(context))
    }

    private val leftoverLock = Any()

    /**
     * Compares Alpine with the record of a program whose session never ended here ([setAsideRecord]),
     * once its processes are gone, and keeps the changes as after any session. Done at start and
     * before anything runs in Alpine, whichever comes first; the other waits for it. Throws, and
     * leaves the record, when the comparison or writing its result fails, so nothing runs in
     * Alpine unchecked; a record that can't be read counts as changes.
     */
    fun checkLeftover(context: Context, rootfs: File, l2sDir: File, installed: () -> Map<String, String>) {
        synchronized(leftoverLock) {
            val file = earlierRecord(context).takeIf { it.isFile } ?: return
            val record = try {
                DataInputStream(BufferedInputStream(file.inputStream())).use(::readRecord)
            } catch (e: IOException) {
                DebugLog.w { "The record before an Alpine program couldn't be read: $e" }
                null
            }
            if (record == null) {
                keep(context, context.getString(R.string.alpine_changes_program_unknown), listOf(context.getString(R.string.alpine_changes_unknown)))
            } else {
                val (program, before) = record
                val (suspects, changes) = compare(rootfs, l2sDir, before, installed)
                DebugLog.i { "Alpine compared after $program, whose session an ended run left: $suspects suspects, ${changes.size} changes" }
                if (changes.isNotEmpty()) keep(context, program, changes)
            }
            file.delete()
        }
    }

    /** Where the changes wait for the user (Flatdroid's files: it must survive a restart, not a cache clear). */
    fun changedFile(context: Context) = File(context.filesDir, "alpine-changed")

    /** The kept changes; null when there are none. The file holds the program's name, the two counts, then the lines. */
    fun pending(context: Context): Pending? {
        val file = changedFile(context).takeIf { it.isFile } ?: return null
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        val shown = lines.drop(3).take(MAX_SHOWN)
        return Pending(lines.getOrNull(0) ?: "?", lines.getOrNull(1)?.toIntOrNull() ?: 0, lines.getOrNull(2)?.toIntOrNull() ?: shown.size, shown)
    }

    fun keep(context: Context, program: String, changes: List<String>) {
        val summary = summary(changes)
        val lines = listOf(program.replace('\n', ' '), changes.size.toString(), summary.size.toString()) + summary.take(MAX_SHOWN).map { it.replace('\n', ' ') }
        changedFile(context).writeTextAtomically(lines.joinToString("\n", postfix = "\n"))
        refresh(context)
    }

    /** The user keeps Alpine as it is now, or it is being reinstalled. */
    fun clear(context: Context) {
        changedFile(context).delete()
        earlierRecord(context).delete()
        refresh(context)
    }
}

/** [AlpineChanges.saveRecord]'s format: its version, the program, the entry count, then each entry. */
private const val RECORD_VERSION = 1

internal fun writeRecord(out: DataOutput, program: String, stamps: Map<String, AlpineChanges.Stamp>) {
    out.writeInt(RECORD_VERSION)
    out.writeUTF(program)
    out.writeInt(stamps.size)
    for ((path, stamp) in stamps) {
        out.writeUTF(path)
        out.writeLong(stamp.ctime)
        out.writeLong(stamp.inode)
        out.writeLong(stamp.size)
        out.writeInt(stamp.mode)
    }
}

/** [writeRecord]'s program and entries; an [IOException] for another version or a cut file. */
internal fun readRecord(input: DataInput): Pair<String, Map<String, AlpineChanges.Stamp>> {
    val version = input.readInt()
    if (version != RECORD_VERSION) throw IOException("Record version $version")
    val program = input.readUTF()
    val count = input.readInt()
    if (count < 0) throw IOException("Record of $count entries")
    val stamps = HashMap<String, AlpineChanges.Stamp>(count)
    repeat(count) {
        stamps[input.readUTF()] = AlpineChanges.Stamp(input.readLong(), input.readLong(), input.readLong(), input.readInt())
    }
    return program to stamps
}
