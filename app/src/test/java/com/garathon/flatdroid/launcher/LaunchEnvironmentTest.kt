package com.garathon.flatdroid.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LaunchEnvironmentTest {
    @Test
    fun defaultsMatchTheTestedSet() {
        val env = LaunchEnvironment.build("org.xfce.mousepad", "aarch64-linux-gnu", emptyMap(), glDefault = null)
        assertEquals("/app/bin:/usr/bin", env["PATH"])
        assertEquals("/bin/sh", env["SHELL"])
        assertEquals("/home/user/.var/app/org.xfce.mousepad/config", env["XDG_CONFIG_HOME"])
        assertEquals("/home/user/.var/app/org.xfce.mousepad/.local/state", env["XDG_STATE_HOME"])
        assertEquals("/app/share:/usr/share:/usr/share/runtime/share:/run/flatdroid/xdg", env["XDG_DATA_DIRS"])
        assertEquals("/app/etc/xdg:/etc/xdg:/run/flatdroid/xdg", env["XDG_CONFIG_DIRS"])
        assertFalse("QT_QPA_PLATFORMTHEME" in env)
        assertEquals("unix:/run/pulse/native", env["PULSE_SERVER"])
        assertEquals("/app/lib:/usr/lib/aarch64-linux-gnu", env["LD_LIBRARY_PATH"])
        assertFalse("LIBGL_ALWAYS_SOFTWARE" in env)
        // Flutter apps draw in software: GTK3 gets no GL context from Xvnc.
        assertEquals("software", env["FLUTTER_LINUX_RENDERER"])
        // Software rendering is the default: Qt Quick gets its backend, GTK 4 cairo, GTK 3 no GL.
        assertEquals("software", env["QT_QUICK_BACKEND"])
        assertEquals("cairo", env["GSK_RENDERER"])
        assertEquals("disable", env["GDK_GL"])
        // Python writes no byte code into the deployment, which safe launch would report.
        assertEquals("1", env["PYTHONDONTWRITEBYTECODE"])
        // QtWebEngine's renderers start without the Flatpak portal, which Flatdroid doesn't serve.
        assertEquals("1", env["QTWEBENGINE_DISABLE_SANDBOX"])
        // No system bus: libdbus warns instead of aborting a program that sends on it anyway.
        assertEquals("0", env["DBUS_FATAL_WARNINGS"])
        assertEquals(35, env.size)
    }

    @Test
    fun theThemesFolderStaysWhenTheRuntimeOrTheUserSetsTheDataFolders() {
        fun dataDirs(metadata: Map<String, String>, overrides: Map<String, String> = emptyMap()) =
            LaunchEnvironment.build("org.xfce.mousepad", "aarch64-linux-gnu", metadata, glDefault = null, overrides = overrides)["XDG_DATA_DIRS"]
        val runtime = mapOf("XDG_DATA_DIRS" to "/app/share:/usr/share:/run/host/share")
        assertEquals("/app/share:/usr/share:/run/host/share:/run/flatdroid/xdg", dataDirs(runtime))
        assertEquals("/app/extra:/run/flatdroid/xdg", dataDirs(runtime, mapOf("XDG_DATA_DIRS" to "/app/extra:")))
        assertEquals("/run/flatdroid/xdg", dataDirs(mapOf("XDG_DATA_DIRS" to "")))
    }

    @Test
    fun aWaylandSessionPointsTheToolkitsAtTheCompositor() {
        val env = LaunchEnvironment.build("page.codeberg.dnkl.foot", "aarch64-linux-gnu", emptyMap(), glDefault = null, wayland = true)
        assertEquals("/run/flatdroid/wayland/wayland-0", env["WAYLAND_DISPLAY"])
        assertEquals("wayland", env["XDG_SESSION_TYPE"])
        assertEquals("wayland", env["GDK_BACKEND"])
        assertEquals("wayland", env["QT_QPA_PLATFORM"])
        assertEquals("wayland", env["SDL_VIDEODRIVER"])
        for (key in listOf("DISPLAY", "QT_X11_NO_MITSHM", "QT_XCB_GL_INTEGRATION", "SDL_VIDEO_X11_FORCE_EGL")) assertFalse(key, key in env)
        // An app's own setting still wins.
        val overridden = LaunchEnvironment.build("page.codeberg.dnkl.foot", "aarch64-linux-gnu", emptyMap(), glDefault = null,
            overrides = mapOf("GDK_BACKEND" to "x11"), wayland = true)
        assertEquals("x11", overridden["GDK_BACKEND"])
    }

    @Test
    fun softwareRenderingSetsGtkAndQtQuickToTheCpuAndAnOverrideStillWins() {
        val gl = LaunchEnvironment.build("org.xfce.mousepad", "aarch64-linux-gnu", emptyMap(), glDefault = null, softwareRendering = false)
        assertEquals("gl", gl["GSK_RENDERER"])
        assertFalse("QT_QUICK_BACKEND" in gl)
        assertFalse("GDK_GL" in gl)
        val software = LaunchEnvironment.build("org.xfce.mousepad", "aarch64-linux-gnu", emptyMap(), glDefault = null, softwareRendering = true)
        assertEquals("cairo", software["GSK_RENDERER"])
        assertEquals("software", software["QT_QUICK_BACKEND"])
        // The metadata's variables and the app's own overrides come after.
        val metadata = LaunchEnvironment.build("org.xfce.mousepad", "aarch64-linux-gnu", mapOf("QT_QUICK_BACKEND" to "x"), glDefault = null, softwareRendering = true)
        assertEquals("x", metadata["QT_QUICK_BACKEND"])
        val overridden = LaunchEnvironment.build(
            "org.xfce.mousepad", "aarch64-linux-gnu", emptyMap(), glDefault = null, softwareRendering = true, overrides = mapOf("GSK_RENDERER" to "ngl"),
        )
        assertEquals("ngl", overridden["GSK_RENDERER"])
    }

    @Test
    fun metadataLdPathComesFirstAndGlAddsItsVariables() {
        val env = LaunchEnvironment.build(
            "org.supertuxproject.SuperTux", "aarch64-linux-gnu",
            mapOf("LD_LIBRARY_PATH" to "/app/lib/audacity", "FOO" to "bar", "bad key" to "x", "-u" to "PATH"),
            glDefault = "lib/aarch64-linux-gnu/GL/default",
            extensionLdPaths = listOf("/usr/lib/aarch64-linux-gnu/GL/default/lib"),
            overrides = mapOf("GSK_RENDERER" to "ngl"),
        )
        assertEquals(
            "/app/lib/audacity:/app/lib:/usr/lib/aarch64-linux-gnu:/usr/lib/aarch64-linux-gnu/GL/default/lib",
            env["LD_LIBRARY_PATH"],
        )
        assertEquals("bar", env["FOO"])
        assertFalse("bad key" in env || "-u" in env)
        assertEquals("/usr/lib/aarch64-linux-gnu/GL/default/lib/dri", env["LIBGL_DRIVERS_PATH"])
        assertEquals("/usr/lib/aarch64-linux-gnu/GL/default/share/glvnd/egl_vendor.d", env["__EGL_VENDOR_LIBRARY_DIRS"])
        assertEquals("ngl", env["GSK_RENDERER"])
    }

    @Test
    fun tripletFollowsTheArchitecture() {
        assertEquals("x86_64-linux-gnu", LaunchEnvironment.triplet("x86_64"))
    }

    @Test
    fun theLocaleFollowsTheDevicesLanguagesAmongTheRuntimes() {
        val available = listOf("C.utf8", "de_DE", "de_DE.utf8", "de_AT.utf8", "en_US.utf8", "es_ES.utf8", "es_MX.utf8", "he_IL.utf8")
        assertEquals("de_AT.UTF-8", LaunchEnvironment.locale(listOf("de-AT", "en-US"), available))
        // A region the runtime lacks: the language's own country, else any of its locales.
        assertEquals("de_DE.UTF-8", LaunchEnvironment.locale(listOf("de-CH"), available))
        assertEquals("es_ES.UTF-8", LaunchEnvironment.locale(listOf("es-419"), available))
        // Android's old code for Hebrew.
        assertEquals("he_IL.UTF-8", LaunchEnvironment.locale(listOf("iw-IL"), available))
        // Nothing fits: the next language, then the generic locale.
        assertEquals("en_US.UTF-8", LaunchEnvironment.locale(listOf("ja-JP", "en-GB"), available))
        assertEquals(LaunchEnvironment.GENERIC_LOCALE, LaunchEnvironment.locale(listOf("ja-JP"), available))
        assertEquals(LaunchEnvironment.GENERIC_LOCALE, LaunchEnvironment.locale(emptyList(), available))
    }

    @Test
    fun pluginFoldersTheRuntimeLacksMoveToTheMultiarchOne() {
        val runtime = setOf("/usr/lib/aarch64-linux-gnu/gstreamer-1.0", "/usr/lib/girepository-1.0", "/usr/lib/aarch64-linux-gnu/girepository-1.0")
        val env = LaunchEnvironment.build(
            "org.kde.kamoso", "aarch64-linux-gnu",
            mapOf(
                "GST_PLUGIN_SYSTEM_PATH" to "/app/lib/gstreamer-1.0/:/usr/lib/gstreamer-1.0/",
                "GST_PLUGIN_PATH" to "/usr/lib/girepository-1.0:/usr/lib/../lib/gstreamer-1.0:/usr/lib/aarch64-linux-gnu/gstreamer-1.0",
                "OTHER_PATH" to "/usr/lib/gstreamer-1.0",
            ),
            glDefault = null, usrHas = { it in runtime },
        )
        assertEquals("/app/lib/gstreamer-1.0/:/usr/lib/aarch64-linux-gnu/gstreamer-1.0", env["GST_PLUGIN_SYSTEM_PATH"])
        // Folders the runtime has, or that leave /usr/lib, stay as they are; other variables aren't touched.
        assertEquals("/usr/lib/girepository-1.0:/usr/lib/../lib/gstreamer-1.0:/usr/lib/aarch64-linux-gnu/gstreamer-1.0", env["GST_PLUGIN_PATH"])
        assertEquals("/usr/lib/gstreamer-1.0", env["OTHER_PATH"])
    }

    @Test
    fun xwaylandAddsADisplayToAWaylandSession() {
        val plain = LaunchEnvironment.build("org.xfce.mousepad", "aarch64-linux-gnu", emptyMap(), glDefault = null, wayland = true)
        assertEquals(null, plain["DISPLAY"])
        val withX = LaunchEnvironment.build("org.xfce.mousepad", "aarch64-linux-gnu", emptyMap(), glDefault = null, wayland = true, xwayland = true)
        assertEquals(LaunchEnvironment.XWAYLAND_DISPLAY, withX["DISPLAY"])
        assertEquals("wayland", withX["GDK_BACKEND"])
        assertEquals("1", withX["QT_X11_NO_MITSHM"])
        assertEquals("1", withX["_JAVA_AWT_WM_NONREPARENTING"])
        assertEquals(null, plain["_JAVA_AWT_WM_NONREPARENTING"])
        assertEquals("/tmp/.X11-unix/Xauthority", withX["XAUTHORITY"])
        assertEquals(null, plain["XAUTHORITY"])
    }
}