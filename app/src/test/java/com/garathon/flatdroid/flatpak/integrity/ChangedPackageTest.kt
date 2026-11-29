package com.garathon.flatdroid.flatpak.integrity

import com.garathon.flatdroid.flatpak.Deployment
import com.garathon.flatdroid.flatpak.FlatpakMetadata
import com.garathon.flatdroid.flatpak.FlatpakRef
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class ChangedPackageTest {
    private fun deployment(name: String, kind: String) =
        Deployment(FlatpakRef(name, "aarch64", "stable"), File("/x/$kind/$name/aarch64/stable/abc"), FlatpakMetadata.parse(""), kind)

    @Test
    fun listsTheFirstPathsWithTheirCountsAndKind() {
        val many = (1..30).map { "lib/f$it" }
        val packages = ChangedPackage.of(
            listOf(
                IntegrityGuard.Problem(deployment("org.xfce.mousepad", "app"), listOf("bin/mousepad"), emptyList()),
                IntegrityGuard.Problem(deployment("org.gnome.Platform", "runtime"), many, listOf("share/a\nb")),
            ),
        )
        assertEquals(ChangedPackage("org.xfce.mousepad", true, listOf("bin/mousepad"), emptyList(), 1, 0), packages[0])
        val runtime = packages[1]
        assertEquals(false, runtime.app)
        assertEquals(many.take(ChangedPackage.MAX_SHOWN), runtime.changed)
        assertEquals(30 to 1, runtime.changedCount to runtime.removedCount)
        // Escaped, as the task's log shows them.
        assertEquals(listOf("share/a\\nb"), runtime.removed)
    }
}
