package com.garathon.flatdroid.session.helpers

import com.garathon.flatdroid.launcher.LaunchEnvironment
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class XDisplaysTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun aNumberAnotherAppHasIsLeftOut() {
        assertEquals(1, XDisplays.free { false })
        assertEquals(3, XDisplays.free { it == "/tmp/.X11-unix/X1" || it == "/tmp/.X11-unix/X2" })
    }

    @Test
    fun theAppGetsTheNumberTheDisplayGot() {
        val dir = tmp.newFolder()
        assertEquals(null, XDisplays.offered(dir))
        File(dir, "Xauthority").writeText("")
        File(dir, "X2").writeText("")
        assertEquals(2, XDisplays.offered(dir))
        assertEquals(":2", LaunchEnvironment.onDisplay(mapOf("DISPLAY" to LaunchEnvironment.XWAYLAND_DISPLAY), 2)["DISPLAY"])
        assertEquals(":2", LaunchEnvironment.onDisplay(mapOf("DISPLAY" to LaunchEnvironment.DISPLAY), 2)["DISPLAY"])
        // An app without X, and one whose display the user chose.
        assertEquals(emptyMap<String, String>(), LaunchEnvironment.onDisplay(emptyMap(), 2))
        assertEquals("host:5", LaunchEnvironment.onDisplay(mapOf("DISPLAY" to "host:5"), 2)["DISPLAY"])
    }

    @Test
    fun theXServerTakesTheNumberItIsGiven() {
        assertEquals("4", SessionScript.command("1000x1400", 30, sound = false, com.garathon.flatdroid.settings.Resampler.FAST, sessionBus = false, xDisplay = 4).last())
        assertTrue("/usr/bin/Xvnc :${'$'}x -geometry" in SessionScript.TEXT)
    }
}
