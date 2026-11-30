package com.garathon.flatdroid.flatpak.tasks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ReinstallPassesTest {
    private val app = "app/org.xfce.mousepad/aarch64/stable"
    private val runtime = "runtime/org.gnome.Platform/aarch64/48"

    /** [differing] is what the check finds; each pass takes out of it what [fixes] says it restores. */
    private inner class Fake(vararg differing: String) : ReinstallPasses.Steps<String> {
        val differing = differing.toMutableSet()
        val calls = mutableListOf<String>()
        var fixesFirst: Set<String> = emptySet()
        var fixesSecond: Set<String> = emptySet()
        var failFirst: IOException? = null
        var failSecond: IOException? = null
        var network = mutableListOf<Boolean>()
        var notOffered: Set<String> = emptySet()

        override fun online() = network.removeFirstOrNull() ?: true
        override fun offered(ref: String) = ref !in notOffered
        override fun check(refs: Collection<String>) = differing.toList()
        override fun ref(item: String) = item
        override fun begin(items: List<String>) {
            if (items.isNotEmpty()) calls += "begin $items"
        }

        override fun reinstall(refs: List<String>, items: List<String>) {
            calls += "reinstall $refs"
            failFirst?.let { throw it }
            differing -= fixesFirst
        }

        override fun installAfresh(items: List<String>) {
            calls += "afresh $items"
            failSecond?.let { throw it }
            differing -= fixesSecond
        }

        override fun connectionLost(e: IOException) = e.message == "offline"

        fun run(vararg refs: String) = ReinstallPasses(this).run(refs.toList(), this.differing.toList())
    }

    @Test
    fun theFirstPassIsEnoughWhenNothingDiffersAfterIt() {
        val fake = Fake(app).apply { fixesFirst = setOf(app) }
        val result = fake.run(app)
        assertTrue(result.succeeded)
        assertEquals(setOf(app), result.handled)
        assertEquals(listOf("begin [$app]", "reinstall [$app]"), fake.calls)
    }

    @Test
    fun whatStillDiffersIsInstalledAfresh() {
        val fake = Fake(app, runtime).apply { fixesFirst = setOf(app); fixesSecond = setOf(runtime) }
        assertTrue(fake.run(app, runtime).succeeded)
        assertEquals(listOf("begin [$app, $runtime]", "reinstall [$app, $runtime]", "begin [$runtime]", "afresh [$runtime]"), fake.calls)
    }

    @Test
    fun whatDiffersAfterBothPassesIsLeftOver() {
        val fake = Fake(app)
        val result = fake.run(app)
        assertFalse(result.succeeded)
        assertFalse(result.offline)
        assertEquals(listOf(app), result.left)
    }

    @Test
    fun aPackageTheCheckFindsDuringTheReinstallIsHandledToo() {
        // The runtime differs only after the first pass (an extra-data script's doing, say).
        val fake = Fake(app).apply { fixesFirst = setOf(app) }
        val passes = ReinstallPasses(object : ReinstallPasses.Steps<String> by fake {
            override fun reinstall(refs: List<String>, items: List<String>) {
                fake.reinstall(refs, items)
                fake.differing += runtime
            }
        })
        fake.fixesSecond = setOf(runtime)
        val result = passes.run(listOf(app), listOf(app))
        assertTrue(result.succeeded)
        assertEquals(setOf(app, runtime), result.handled)
    }

    @Test
    fun aFailedCommandGoesOnToTheSecondPass() {
        val fake = Fake(app).apply { failFirst = IOException("refused"); fixesSecond = setOf(app) }
        assertTrue(fake.run(app).succeeded)
        assertEquals("afresh [$app]", fake.calls.last())
    }

    @Test
    fun aLostConnectionStopsWithoutUninstalling() {
        val fake = Fake(app).apply { failFirst = IOException("offline") }
        val result = fake.run(app)
        assertTrue(result.offline)
        assertEquals(listOf(app), result.left)
        assertTrue(fake.calls.none { it.startsWith("afresh") })
    }

    @Test
    fun noNetworkChangesNothing() {
        val before = Fake(app).apply { network = mutableListOf(false) }
        assertTrue(before.run(app).offline)
        assertEquals(emptyList<String>(), before.calls)
        // Gone between the passes: nothing is uninstalled.
        val between = Fake(app).apply { network = mutableListOf(true, false) }
        assertTrue(between.run(app).offline)
        assertTrue(between.calls.none { it.startsWith("afresh") })
    }

    @Test
    fun aPackageNoLongerOfferedIsNeitherReinstalledNorUninstalled() {
        val fake = Fake(app, runtime).apply { notOffered = setOf(app); fixesFirst = setOf(runtime) }
        val result = fake.run(app, runtime)
        assertEquals(listOf(app), result.left)
        assertFalse(result.offline)
        assertEquals(listOf("begin [$app, $runtime]", "reinstall [$runtime]"), fake.calls)
    }

    @Test
    fun aFailureIsToldEvenWhenNothingDiffers() {
        // Reinstalling everything to record baselines: nothing differs, before or after.
        val fake = Fake().apply { failFirst = IOException("refused") }
        val result = fake.run(app)
        assertFalse(result.succeeded)
        assertEquals("refused", result.error?.message)
        assertTrue(fake.calls.none { it.startsWith("afresh") })
    }

    @Test
    fun aSecondPassThatFailsOnTheNetworkIsOffline() {
        val fake = Fake(app).apply { failSecond = IOException("offline") }
        val result = fake.run(app)
        assertTrue(result.offline)
        assertEquals(listOf(app), result.left)
    }
}
