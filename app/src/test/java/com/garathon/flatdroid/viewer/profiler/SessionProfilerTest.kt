package com.garathon.flatdroid.viewer.profiler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SessionProfilerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun stat(pid: Int, name: String, user: Long, system: Long) =
        "$pid ($name) S 1 $pid $pid 0 -1 4194560 100 0 0 0 $user $system 0 0 20 0 3 0 1234 1000 200\n"

    private fun proc(dir: File, pid: Int, tracer: Int, name: String, ticks: Long, pssKb: Long? = null) {
        File(dir, "$pid").mkdirs()
        File(dir, "$pid/status").writeText("Name:\t$name\nPPid:\t1\nTracerPid:\t$tracer\n")
        File(dir, "$pid/stat").writeText(stat(pid, name, ticks, 0))
        if (pssKb != null) File(dir, "$pid/smaps_rollup").writeText("Rss:  ${pssKb * 2} kB\nPss:  $pssKb kB\nPss_Anon:  1 kB\n")
    }

    @Test
    fun theButtonStepsThroughTheViewsAndUnknownKeysAreOff() {
        assertEquals(listOf(ProfilerView.UPDATES, ProfilerView.GROUPS, ProfilerView.OFF), ProfilerView.entries.map { it.next })
        assertEquals(ProfilerView.OFF, ProfilerView.of("totals"))
        assertEquals(ProfilerView.UPDATES, ProfilerView.of("updates"))
    }

    @Test
    fun statNamesMayHoldSpacesAndParentheses() {
        val line = stat(7, "Web (Content) x", 120, 30)
        assertEquals("Web (Content) x", ProcStats.name(line))
        assertEquals(150L, ProcStats.cpuTicks(line))
        assertNull(ProcStats.cpuTicks("7 (x) S 1"))
    }

    @Test
    fun pssIsTheRollupsLineOrSmapsLinesSummed() {
        assertEquals(500L, ProcStats.pssKb(sequenceOf("Rss: 900 kB", "Pss:   500 kB", "Pss_Anon: 300 kB", "Pss_File: 200 kB")))
        assertEquals(30L, ProcStats.pssKb(sequenceOf("00400000-00452000 r-xp", "Pss: 10 kB", "Pss_Dirty: 4 kB", "7f00-7f10 rw-p", "Pss: 20 kB")))
        assertNull(ProcStats.pssKb(sequenceOf("Rss: 900 kB")))
    }

    @Test
    fun processesAreSortedByTheirProotGroupedByNameWithCpuFromTheLastSample() {
        val dir = tmp.newFolder("proc")
        // proot 50 runs the app, 60 the helpers; neither is listed (Android hides them). 10 is Flatdroid.
        proc(dir, 10, 0, "athon.flatdroid", 1000, 120_000)
        proc(dir, 100, 50, "firefox-bin", 500, 300_000)
        proc(dir, 101, 50, "Web Content", 100, 20_000)
        proc(dir, 102, 50, "Web Content", 100, 19_000)
        proc(dir, 200, 60, "labwc", 50, 24_000)
        proc(dir, 300, 0, "other", 50, 1_000) // not the session's
        val profiler = SessionProfiler(ticksPerSecond = 100, ownPid = 10, procDir = dir)
        val proots = mapOf(50 to true, 60 to false)
        val first = profiler.sample(proots, full = true, nowNanos = 1_000_000_000)
        val app = first.sections.first { it.kind == ProfileSection.Kind.APP }
        assertNull("no CPU before a second sample", app.cpu)
        assertEquals(339_000L, app.pssKb)
        assertEquals(ProfileGroup("Web Content", 2, null, 39_000), app.groups.first { it.name == "Web Content" })
        assertEquals(ProfileGroup(SessionProfiler.PROOT, 1, null, null, unreadable = true), app.groups.last())

        // One second later: firefox-bin used 60 ticks (60% of a core), a content process 10.
        File(dir, "100/stat").writeText(stat(100, "firefox-bin", 560, 0))
        File(dir, "101/stat").writeText(stat(101, "Web Content", 110, 0))
        File(dir, "100/smaps_rollup").writeText("Pss: 1 kB\n")
        val second = profiler.sample(proots, full = false, nowNanos = 2_000_000_000)
        val app2 = second.sections.first { it.kind == ProfileSection.Kind.APP }
        assertEquals(listOf("firefox-bin", "Web Content", SessionProfiler.PROOT), app2.groups.map { it.name })
        assertEquals(60f, app2.groups[0].cpu!!, 0.01f)
        assertEquals(10f, app2.groups[1].cpu!!, 0.01f)
        assertEquals("memory kept from the last reading", 300_000L, app2.groups[0].pssKb)
        val helpers = second.sections.first { it.kind == ProfileSection.Kind.HELPERS }
        assertEquals(listOf("labwc", SessionProfiler.PROOT), helpers.groups.map { it.name })
        val own = second.sections.first { it.kind == ProfileSection.Kind.FLATDROID }
        assertEquals(listOf("athon.flatdroid"), own.groups.map { it.name })
        assertTrue(second.sections.flatMap { it.groups }.none { it.name == "other" })
    }

    @Test
    fun newProcessesShowAtTheNextFullSampleAndOtherUsersAreSkipped() {
        val dir = tmp.newFolder("proc")
        proc(dir, 10, 0, "athon.flatdroid", 0)
        proc(dir, 100, 50, "mousepad", 0)
        proc(dir, 900, 50, "theirs", 0) // traced by a number that is the session's proot, but another user's
        val profiler = SessionProfiler(100, 10, dir, owned = { it.name != "900" })
        fun app(full: Boolean) = profiler.sample(mapOf(50 to true), full, 1).sections.first { it.kind == ProfileSection.Kind.APP }.groups.map { it.name }
        assertEquals(listOf("mousepad", SessionProfiler.PROOT), app(full = true))
        proc(dir, 101, 50, "gvfsd", 0)
        assertEquals(listOf("mousepad", SessionProfiler.PROOT), app(full = false))
        assertEquals(listOf("gvfsd", "mousepad", SessionProfiler.PROOT), app(full = true).sortedBy { it == SessionProfiler.PROOT })
    }

    @Test
    fun aProotAndroidShowsIsReadLikeItsProcesses() {
        val dir = tmp.newFolder("proc")
        proc(dir, 10, 0, "athon.flatdroid", 0)
        proc(dir, 50, 0, "libproot.so", 0)
        proc(dir, 100, 50, "kate", 0)
        val profile = SessionProfiler(100, 10, dir).sample(mapOf(50 to true), full = true, nowNanos = 1)
        assertEquals(listOf("libproot.so", "kate"), profile.sections.first { it.kind == ProfileSection.Kind.APP }.groups.map { it.name }.sorted().reversed())
    }
}
