package com.garathon.flatdroid.settings

import com.garathon.flatdroid.session.AlpineShellUser
import com.garathon.flatdroid.flatpak.tasks.FlatpakCommands
import com.garathon.flatdroid.alpine.GuestFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UserSettingsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun nothingSavedMeansNotChosenYet() {
        assertNull(UserSettingsStore(File(tmp.root, "settings.properties")).load())
    }

    @Test
    fun theLiveCopyFollowsTheFile() {
        val store = UserSettingsStore(File(tmp.root, "settings.properties"))
        // Nothing saved: not chosen yet.
        store.loadLive()
        assertNull(LiveSettings.user.value)
        store.save(UserSettings("de;en", mobileData = MobileData.NEVER))
        assertEquals(MobileData.NEVER, LiveSettings.user.value?.mobileData)
        // The file deleted (a reset) and read again.
        File(tmp.root, "settings.properties").delete()
        store.loadLive()
        assertNull(LiveSettings.user.value)
    }

    @Test
    fun roundTrips() {
        val store = UserSettingsStore(File(tmp.root, "settings.properties"))
        store.save(UserSettings("de;en"))
        assertEquals(UserSettings("de;en"), store.load())
        store.save(UserSettings(GuestFiles.ALL_LANGUAGES))
        assertEquals(UserSettings(GuestFiles.ALL_LANGUAGES), store.load())
        val all = UserSettings(
            "de;en", developerOptions = true, vncViewer = "com.gaurav.avnc", chosenFrameRate = 90, customFrameRate = 45,
            installGpuRuntimes = true, customAudioLatencyMs = 30,
            lowLatencyAudio = true, highQualityAudio = true, sharedHome = "/storage/emulated/0/Download/Home", theme = InterfaceTheme.AMOLED,
            externalViewer = true, mobileData = MobileData.NEVER, appTime = AppTime.LAST_OPENED, cameraResolution = 480, cameraFrameRate = 15, screenScale = 25,
            appRendering = Rendering.GL, reduceMotion = true, alpineShellUser = AlpineShellUser.APP_USER,
            profiler = true, profilerView = com.garathon.flatdroid.viewer.profiler.ProfilerView.GROUPS,
        )
        store.save(all)
        assertEquals(all, store.load())
    }

    @Test
    fun defaultsUseTheDeviceLanguages() {
        val defaults = UserSettings.defaults("fr;en")
        assertTrue(defaults.onlyMyLanguages)
        assertFalse(UserSettings(GuestFiles.ALL_LANGUAGES).onlyMyLanguages)
    }

    @Test
    fun commandsSetFlatpakLanguagesAndMaskGpuRuntimes() {
        val f = listOf("/usr/bin/flatpak", "--user")
        val masks = FlatpakCommands.GPU_RUNTIME_PATTERNS.map { f + listOf("mask", it) }
        val remove = FlatpakCommands.uninstallMatching(FlatpakCommands.GPU_RUNTIME_PATTERNS)
        assertEquals(listOf(f + listOf("config", "--set", "languages", "fr;en")) + masks + listOf(remove), UserSettings("fr;en").commands())
        // Allowed only with developer options on: each mask is added (harmless if present), then removed.
        assertEquals(masks + listOf(remove), UserSettings("fr;en", installGpuRuntimes = true).commands().drop(1))
        val allowed = UserSettings("fr;en", developerOptions = true, installGpuRuntimes = true).commands().drop(1)
        assertEquals(FlatpakCommands.GPU_RUNTIME_PATTERNS.flatMap { listOf(f + listOf("mask", it), f + listOf("mask", "--remove", it)) }, allowed)
        assertTrue(FlatpakCommands.GPU_RUNTIME_PATTERNS.none { it.startsWith("org.freedesktop.Platform.GL.default") })
    }

    @Test
    fun titleBarsFollowTheViewer() {
        // Flatdroid decides: off in its own viewer (its bar closes windows), on with an external one.
        assertFalse(UserSettings("en").windowTitleBars)
        assertTrue(UserSettings("en", externalViewer = true).windowTitleBars)
    }

    @Test
    fun theThemeFollowsAndroidOnlyWhenItIsTheSystemOne() {
        assertTrue(InterfaceTheme.SYSTEM.isDark(true))
        assertFalse(InterfaceTheme.SYSTEM.isDark(false))
        assertFalse(InterfaceTheme.LIGHT.isDark(true))
        assertTrue(InterfaceTheme.DARK.isDark(false) && InterfaceTheme.AMOLED.isDark(false))
    }

    @Test
    fun appsStartFromFlatdroidsCameraAndTheLevelsChoices() {
        val defaults = UserSettings("en", cameraResolution = 480, cameraFrameRate = 15, security = SecurityLevel.PERFORMANT.settings).appDefaults
        assertEquals(480 to 15, defaults.cameraResolution to defaults.cameraFrameRate)
        // Performant doesn't filter the rarely used system calls, so an app starts without blocking them.
        assertFalse(defaults.blockExtraSyscalls)
        assertTrue(UserSettings("en").appDefaults.blockExtraSyscalls)
        assertEquals(Rendering.AUTOMATIC, UserSettings("en").appDefaults.rendering)
        assertEquals(Rendering.SOFTWARE, UserSettings("en", appRendering = Rendering.SOFTWARE).appDefaults.rendering)
    }

    @Test
    fun reduceMotionIsOffAndNotPartOfASecurityLevel() {
        assertFalse(UserSettings("en").reduceMotion)
        val store = UserSettingsStore(File(tmp.root, "motion.properties"))
        store.save(UserSettings("en", reduceMotion = true, security = SecurityLevel.HARDENED.settings))
        assertTrue(store.load()!!.reduceMotion)
        assertEquals(SecurityLevel.HARDENED, store.load()!!.securityLevel)
    }

    @Test
    fun audioLatencyIs40UnlessTheDeveloperSettingIsOn() {
        assertEquals(40, UserSettings("en").audioLatencyMs)
        assertEquals(40, UserSettings("en", customAudioLatencyMs = 20).audioLatencyMs)
        assertEquals(20, UserSettings("en", developerOptions = true, customAudioLatencyMs = 20).audioLatencyMs)
    }

    @Test
    fun audioIsPowerSavingAndFastUnlessTurnedOn() {
        val base = UserSettings("en")
        assertEquals(AudioOutputMode.POWER_SAVING, base.audioOutputMode)
        assertEquals("speex-float-0", base.resampler.pulseName)
        assertEquals(AudioOutputMode.LOW_LATENCY, base.copy(lowLatencyAudio = true).audioOutputMode)
        assertEquals("speex-float-1", base.copy(highQualityAudio = true).resampler.pulseName)
    }

    @Test
    fun frameRateIsTheChosenOneUpToTheDisplaysUnlessTheDeveloperOneIsSet() {
        val base = UserSettings("en")
        assertEquals(30, base.frameRateFor(60))
        assertEquals(120, base.copy(chosenFrameRate = 120).frameRateFor(120))
        // Settings from a faster display: no faster than this one shows.
        assertEquals(60, base.copy(chosenFrameRate = 120).frameRateFor(60))
        // The developer rate counts only while developer options are on, and isn't limited.
        assertEquals(60, base.copy(chosenFrameRate = 60, customFrameRate = 500).frameRateFor(60))
        assertEquals(500, base.copy(chosenFrameRate = 60, customFrameRate = 500, developerOptions = true).frameRateFor(60))
    }

    @Test
    fun theOld60FrameSwitchBecomesTheChosenRateAndUncappedIsDropped() {
        val file = File(tmp.root, "settings.properties")
        val store = UserSettingsStore(file)
        file.writeText("flatpak.languages=en\nperformance.level=custom\nvnc.frameRate60=true\nvnc.frameRateUncapped=true\n")
        val loaded = store.load()!!
        assertEquals(60, loaded.chosenFrameRate)
        store.save(loaded)
        assertTrue("display.frameRate=60" in file.readText())
        assertTrue("vnc.frameRate60" !in file.readText() && "Uncapped" !in file.readText())
        file.writeText("flatpak.languages=en\nperformance.level=custom\n")
        assertEquals(30, store.load()!!.chosenFrameRate)
        file.writeText("flatpak.languages=en\nperformance.level=custom\ndisplay.frameRate=120\nvnc.frameRate60=true\n")
        assertEquals(120, store.load()!!.chosenFrameRate)
    }

    @Test
    fun aSecurityLevelIsSavedByNameAndCustomBySetting() {
        val file = File(tmp.root, "settings.properties")
        val store = UserSettingsStore(file)
        // Older files without a level, and the defaults, are Default.
        assertEquals(SecurityLevel.DEFAULT, UserSettings("en").securityLevel)
        file.writeText("flatpak.languages=en\n")
        assertEquals(SecurityLevel.DEFAULT.settings, store.load()!!.security)
        for (level in SecurityLevel.entries) {
            store.save(UserSettings("en", security = level.settings))
            assertEquals(level, store.load()!!.securityLevel)
            assertTrue("security.level=${level.name.lowercase()}" in file.readText())
            assertFalse("security.limitDevices" in file.readText())
        }
        val custom = SecurityLevel.HARDENED.settings.copy(defaultHomeMode = HomeMode.SHARED, shareLocale = true, shareClipboard = true, offerX11 = true)
        store.save(UserSettings("en", security = custom))
        assertNull(store.load()!!.securityLevel)
        assertEquals(custom, store.load()!!.security)
        assertTrue("security.level=custom" in file.readText())
    }

    @Test
    fun aPerformanceLevelIsSavedByNameAndCustomBySetting() {
        val file = File(tmp.root, "performance.properties")
        val store = UserSettingsStore(file)
        // Flatdroid's defaults, and older files without a level, are Balanced.
        assertEquals(PerformanceLevel.BALANCED, UserSettings("en").performanceLevel)
        file.writeText("flatpak.languages=en\n")
        assertEquals(PerformanceLevel.BALANCED, store.load()!!.performanceLevel)
        for (level in PerformanceLevel.entries) {
            store.save(UserSettings("en").withPerformance(level.settings))
            assertEquals(level, store.load()!!.performanceLevel)
            assertEquals(level.settings, store.load()!!.performance)
            assertTrue("performance.level=${level.name.lowercase()}" in file.readText())
        }
        // A level's settings follow its definition, not what was saved beside it.
        file.writeText("flatpak.languages=en\nperformance.level=battery\napps.interfaceSize=200\n")
        assertEquals(PerformanceLevel.BATTERY.settings, store.load()!!.performance)
        // One setting changed is Custom, kept as it is.
        val custom = PerformanceLevel.QUALITY.settings.copy(frameRate = 30)
        store.save(UserSettings("en").withPerformance(custom))
        assertNull(store.load()!!.performanceLevel)
        assertEquals(custom, store.load()!!.performance)
        assertTrue("performance.level=custom" in file.readText())
    }

    @Test
    fun aPerformanceLevelLeavesSecurityAndAppChoicesAlone() {
        val hardened = UserSettings("en", security = SecurityLevel.HARDENED.settings)
        for (level in PerformanceLevel.entries) {
            val changed = hardened.withPerformance(level.settings)
            assertEquals(SecurityLevel.HARDENED, changed.securityLevel)
            assertEquals(level.settings, changed.performance)
            // An app's own size stays; one following Flatdroid's gets the level's.
            val defaults = changed.appDefaults
            assertEquals(Resolution.QUARTER, AppSettings(defaults = defaults, resolutionChoice = Resolution.QUARTER).resolution)
            assertEquals(level.settings.appResolution, AppSettings(defaults = defaults).resolution)
            assertEquals(level.settings.appInterfaceSize, AppSettings(defaults = defaults).interfaceSize)
        }
        // The interface grows with the screen, so apps look about the same size at every level.
        val ratios = PerformanceLevel.entries.map { it.settings.appInterfaceSize.toDouble() / it.settings.appResolution.percent!! }
        assertTrue(ratios.all { it in 1.5..1.7 })
    }

    @Test
    fun theLevelsSortTheirSettings() {
        val performant = SecurityLevel.PERFORMANT.settings
        val default = SecurityLevel.DEFAULT.settings
        val hardened = SecurityLevel.HARDENED.settings
        assertFalse(performant.extraSyscallFilter || performant.hideHelperProcesses)
        assertTrue(default.extraSyscallFilter && hardened.extraSyscallFilter)
        assertTrue(default.hideHelperProcesses && hardened.hideHelperProcesses)
        assertEquals(HomeMode.PRIVATE, hardened.appDefaults.homeMode)
        assertFalse(hardened.appDefaults.permissionsFromMetadata)
        assertTrue(hardened.limitDevices && hardened.hideScreen && hardened.hideHelperProcesses)
        assertFalse(hardened.androidFonts || hardened.shareLocale || hardened.appDefaults.clipboard)
        assertEquals(AppDefaults(), default.appDefaults)
        assertEquals(AppDefaults(blockExtraSyscalls = false), performant.appDefaults)
    }

    @Test
    fun theShellIsFilteredUnlessTheDeveloperSettingSaysOtherwise() {
        assertTrue(UserSettings("en").filterShell)
        assertTrue(UserSettings("en", shellFilter = false).filterShell)
        assertFalse(UserSettings("en", developerOptions = true, shellFilter = false).filterShell)
        val store = UserSettingsStore(File(tmp.root, "t.properties"))
        store.save(UserSettings("en", shellFilter = false))
        assertFalse(store.load()!!.shellFilter)
    }

    @Test
    fun alpineIsCheckedUnlessTheDeveloperSettingSaysOtherwise() {
        assertTrue(UserSettings("en").checkAlpine)
        assertTrue(UserSettings("en", alpineSafeLaunch = false).checkAlpine)
        assertFalse(UserSettings("en", developerOptions = true, alpineSafeLaunch = false).checkAlpine)
        val store = UserSettingsStore(File(tmp.root, "s.properties"))
        store.save(UserSettings("en", alpineSafeLaunch = false))
        assertFalse(store.load()!!.alpineSafeLaunch)
        store.save(UserSettings("en"))
        assertTrue(store.load()!!.alpineSafeLaunch)
    }
}
