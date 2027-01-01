package com.garathon.flatdroid.viewer.profiler

import java.io.File
import java.io.IOException

/** A session's processes as the profiler shows them: the app's, the helpers', and Flatdroid's own. */
data class Profile(val sections: List<ProfileSection>)

data class ProfileSection(val kind: Kind, val groups: List<ProfileGroup>) {
    enum class Kind { APP, HELPERS, FLATDROID }

    /** Percent of one core, summed over what could be read; null when nothing could be yet. */
    val cpu: Float? get() = groups.mapNotNull { it.cpu }.takeIf { it.isNotEmpty() }?.sum()

    /** PSS in kB, summed over what could be read; null when nothing could. */
    val pssKb: Long? get() = groups.mapNotNull { it.pssKb }.takeIf { it.isNotEmpty() }?.sum()
}

/**
 * The processes of one name in a section: [count] of them, their CPU (percent of one core, null
 * before a second reading) and PSS in kB (null when not readable). [unreadable]: none of them could
 * be read at all (a proot Android hides from its own app).
 */
data class ProfileGroup(val name: String, val count: Int, val cpu: Float?, val pssKb: Long?, val unreadable: Boolean = false)

/** What one process's `stat` and memory files hold for the profiler. */
object ProcStats {
    /** The command name in a `stat` line: between the first `(` and the last `)` (a name may hold either). */
    fun name(stat: String): String? {
        val open = stat.indexOf('(')
        val close = stat.lastIndexOf(')')
        return if (open < 0 || close <= open) null else stat.substring(open + 1, close)
    }

    /** User plus system time in clock ticks: fields 14 and 15 of a `stat` line, threads included. */
    fun cpuTicks(stat: String): Long? {
        val fields = stat.substringAfterLast(')', "").trim().split(' ')
        // The state is field 3: field n is at n - 3.
        val user = fields.getOrNull(11)?.toLongOrNull() ?: return null
        val system = fields.getOrNull(12)?.toLongOrNull() ?: return null
        return user + system
    }

    /** The tracer in a `status` file (0 when not traced); null without the line. */
    fun tracer(status: String): Int? =
        status.lineSequence().firstOrNull { it.startsWith("TracerPid:") }?.substringAfter(':')?.trim()?.toIntOrNull()

    /**
     * PSS in kB: the `Pss:` line of `smaps_rollup`, or the sum of `smaps`'s (one a mapping, on
     * kernels before 4.14). `Pss_Anon:` and the like don't count. Null when there is none.
     */
    fun pssKb(lines: Sequence<String>): Long? {
        var total = 0L
        var found = false
        for (line in lines) {
            if (!line.startsWith("Pss:")) continue
            total += line.substring(4).trim().substringBefore(' ').toLongOrNull() ?: continue
            found = true
        }
        return if (found) total else null
    }
}

/**
 * Reads the session's processes for the profiler, sorted by the proot that traces them: the app's
 * ([com.garathon.flatdroid.proot.ProotProcess.runsApp]) or a helper's. CPU comes from each
 * [sample]'s `stat` against the last one. A full sample also looks for new processes (Android
 * lists every process in /proc, about 600 on a phone: [owned] skips other users' without opening
 * them) and reads memory as PSS (about 1 to 4 ms a process on a Cortex-A53, against 0.1 ms for
 * `stat`). Not thread-safe: one caller.
 */
class SessionProfiler(
    private val ticksPerSecond: Long,
    private val ownPid: Int,
    private val procDir: File = File("/proc"),
    /** Whether a /proc entry is Flatdroid's user's; null to try every one. */
    private val owned: ((File) -> Boolean)? = null,
    /** Reads a small /proc file whole; null when it can't be read. */
    private val reader: (File) -> String? = { file -> try { file.readText() } catch (_: IOException) { null } },
) {
    private var lastTicks = mapOf<Int, Long>()
    private var lastAt = 0L
    private var pss = mapOf<Int, Long?>()
    private var members = mapOf<Int, ProfileSection.Kind>()
    private var visible = setOf<Int>()
    private var lastProots = mapOf<Int, Boolean>()
    private val rollup: Boolean by lazy { File(procDir, "$ownPid/smaps_rollup").exists() }

    /** The session's processes in /proc by section, and every one of the user's seen there. */
    private fun scan(proots: Map<Int, Boolean>) {
        val found = mutableMapOf(ownPid to ProfileSection.Kind.FLATDROID)
        val seen = mutableSetOf<Int>()
        for (name in procDir.list().orEmpty()) {
            val pid = name.toIntOrNull() ?: continue
            val dir = File(procDir, name)
            if (owned?.invoke(dir) == false) continue
            val tracer = read(dir, "status")?.let(ProcStats::tracer) ?: continue
            seen += pid
            if (pid == ownPid) continue
            val app = proots[pid] ?: proots[tracer] ?: continue
            found[pid] = if (app) ProfileSection.Kind.APP else ProfileSection.Kind.HELPERS
        }
        members = found
        visible = seen
    }

    /**
     * The profile at [nowNanos] for [proots] (pid to whether it runs the app). [full]: look for new
     * processes and read memory again (else the last reading is kept for processes still running).
     */
    fun sample(proots: Map<Int, Boolean>, full: Boolean, nowNanos: Long): Profile {
        if (full || proots != lastProots) scan(proots)
        lastProots = proots
        val members = this.members.entries.groupBy({ it.value }, { it.key })
        val seconds = if (lastAt == 0L) 0.0 else (nowNanos - lastAt) / 1e9
        val ticks = mutableMapOf<Int, Long>()
        val memory = mutableMapOf<Int, Long?>()
        val sections = ProfileSection.Kind.entries.map { kind ->
            val rows = members[kind].orEmpty().mapNotNull { pid ->
                val stat = read(File(procDir, "$pid"), "stat") ?: return@mapNotNull null
                val name = ProcStats.name(stat) ?: return@mapNotNull null
                val now = ProcStats.cpuTicks(stat)
                if (now != null) ticks[pid] = now
                val before = lastTicks[pid]
                val cpu = if (now == null || before == null || seconds <= 0.0) null
                else ((now - before).coerceAtLeast(0) * 100.0 / ticksPerSecond / seconds).toFloat()
                val kb = if (full || pid !in pss) memoryOf(pid) else pss[pid]
                memory[pid] = kb
                Row(name, cpu, kb)
            }
            // A proot Android hides from its own app is missing from the table.
            val hidden = if (kind == ProfileSection.Kind.FLATDROID) 0
            else proots.count { (pid, app) -> pid !in visible && app == (kind == ProfileSection.Kind.APP) }
            ProfileSection(kind, group(rows) + listOfNotNull(if (hidden > 0) ProfileGroup(PROOT, hidden, null, null, unreadable = true) else null))
        }
        lastTicks = ticks
        lastAt = nowNanos
        pss = memory
        return Profile(sections)
    }

    /** One line in `smaps_rollup`, read whole; one a mapping in `smaps` (kernels before 4.14), read as it comes. */
    private fun memoryOf(pid: Int): Long? = try {
        if (rollup) read(File(procDir, "$pid"), "smaps_rollup")?.let { ProcStats.pssKb(it.lineSequence()) }
        else File(procDir, "$pid/smaps").useLines(block = ProcStats::pssKb)
    } catch (_: IOException) {
        null
    }

    private fun read(dir: File, name: String): String? = reader(File(dir, name))

    private class Row(val name: String, val cpu: Float?, val pssKb: Long?)

    private fun group(rows: List<Row>): List<ProfileGroup> = rows.groupBy { it.name }.map { (name, same) ->
        ProfileGroup(
            name, same.size,
            same.mapNotNull { it.cpu }.takeIf { it.isNotEmpty() }?.sum(),
            same.mapNotNull { it.pssKb }.takeIf { it.isNotEmpty() }?.sum(),
        )
    }.sortedWith(compareByDescending<ProfileGroup> { it.cpu ?: -1f }.thenByDescending { it.pssKb ?: -1L }.thenBy { it.name })

    companion object {
        /** The name a hidden proot is shown under. */
        const val PROOT = "proot"
    }
}
