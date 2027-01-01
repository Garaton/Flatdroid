package com.garathon.flatdroid.settings

import com.garathon.flatdroid.flatpak.FlatpakContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppSettingsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun defaultsUntilSavedThenRoundTrips() {
        val store = AppSettingsStore(File(tmp.root, "appsettings/a.App.properties"))
        assertEquals(AppSettings(), store.load())
        assertEquals(540 to 990, store.load().size(720, 1320))
        val saved = AppSettings(
            Resolution.CUSTOM, 960, 640, fallbackElectronFlags = true, lastOpened = 1234L, wholeDev = true,
            audio = false, microphone = true, alwaysAllowMicrophone = true, withoutFlatpakInfo = true,
            environment = mapOf("VLC_DATA_PATH" to "/app/share/vlc", "VLC_PLUGIN_PATH" to "/app/lib/vlc/plugins"),
            homeModeChoice = HomeMode.TEMPORARY, sdcard = true, videoModeChoice = VideoMode.PORTAL, camera = false, alwaysAllowCamera = true, screen = true,
            cameraPortalSeen = true, cameraDeviceUsed = true, cameraResolutionOverride = 1080, cameraFrameRateOverride = 15, screenScaleOverride = 75,
            network = false, blockExtraSyscalls = false, shareHiddenFiles = true, launches = 3, usedMillis = 90_000L,
        )
        store.save(saved)
        assertEquals(saved, store.load())
        assertEquals(960 to 640, store.load().size(720, 1320))
        store.update { it.copy(lastOpened = 99L) }
        assertEquals(saved.copy(lastOpened = 99L), store.load())
        store.delete()
        assertEquals(AppSettings(), store.load())
    }

    @Test
    fun resetKeepsTheAppsUseAndWhatTheLauncherLearned() {
        val store = AppSettingsStore(File(tmp.root, "r.properties"))
        store.save(AppSettings(Resolution.HALF, lastOpened = 5L, launches = 3, usedMillis = 7L, fallbackElectronFlags = true, withoutFlatpakInfo = true, forceX11 = true))
        store.reset()
        assertEquals(AppSettings(lastOpened = 5L, launches = 3, usedMillis = 7L, fallbackElectronFlags = true, withoutFlatpakInfo = true), store.load())
    }

    @Test
    fun browserSandboxIsOffUntilTheUserTurnsItOn() {
        val file = File(tmp.root, "b.properties")
        // Installs from before the setting have no key: without the sandbox, as the browser needs.
        assertTrue(AppSettingsStore(file).load().withoutBrowserSandbox)
        AppSettingsStore(file).save(AppSettings(withoutBrowserSandbox = false))
        assertFalse(AppSettingsStore(file).load().withoutBrowserSandbox)
        // An imported file can't turn the sandbox off on this device.
        val imported = AppSettingsStore.imported("browser.withoutSandbox=true\n".toByteArray(), file.readBytes())
        file.writeBytes(imported)
        assertFalse(AppSettingsStore(file).load().withoutBrowserSandbox)
    }

    @Test
    fun x11OnWaylandFollowsTheLevelUntilSet() {
        val file = File(tmp.root, "w.properties")
        val hardened = SecurityLevel.HARDENED.settings.appDefaults
        // Never set (also the old files, which kept only "true"): on, but off where permissions wait for the user.
        assertTrue(AppSettingsStore(file).load().offersX11)
        assertFalse(AppSettingsStore(file, hardened).load().offersX11)
        file.writeText("display.xwayland=true\n")
        assertTrue(AppSettingsStore(file, hardened).load().offersX11)
        AppSettingsStore(file).save(AppSettings(xwayland = false))
        assertEquals(false, AppSettingsStore(file).load().xwayland)
        assertFalse(AppSettingsStore(file).load().offersX11)
    }

    @Test
    fun x11FollowsTheDefaultUntilSet() {
        val file = File(tmp.root, "xw.properties")
        val hardened = SecurityLevel.HARDENED.settings.appDefaults
        // Never set, as on installs from before it had a default: the security level's default decides.
        assertTrue(AppSettingsStore(file).load().offersX11)
        assertFalse(AppSettingsStore(file, hardened).load().offersX11)
        // Set either way, it stays so whatever the level.
        for (choice in listOf(true, false)) {
            AppSettingsStore(file).save(AppSettings(xwayland = choice))
            assertEquals(choice, AppSettingsStore(file).load().offersX11)
            assertEquals(choice, AppSettingsStore(file, hardened).load().offersX11)
        }
    }

    @Test
    fun standaloneXFollowsTheExternalViewerUntilSet() {
        val store = AppSettingsStore(File(tmp.root, "x.properties"))
        val unset = store.load()
        assertFalse(unset.standaloneX(externalViewer = false))
        assertTrue(unset.standaloneX(externalViewer = true))
        // Set either way, it stays so whatever the viewer.
        for (choice in listOf(true, false)) {
            store.save(AppSettings(standaloneXChoice = choice))
            val loaded = store.load()
            assertEquals(choice, loaded.standaloneXChoice)
            assertEquals(choice, loaded.standaloneX(externalViewer = false))
            assertEquals(choice, loaded.standaloneX(externalViewer = true))
        }
    }

    @Test
    fun aCustomSizeIsKeptWhileAShareIsChosen() {
        val file = File(tmp.root, "b.properties")
        AppSettingsStore(file).save(AppSettings(Resolution.HALF, customWidth = 480, customHeight = 720, lastOpened = 5L))
        val loaded = AppSettingsStore(file).load()
        assertEquals(360 to 660, loaded.size(720, 1320))
        assertEquals(480 to 720, loaded.copy(resolutionChoice = Resolution.CUSTOM).size(720, 1320))
    }

    @Test
    fun sharesOfTheViewerAreEvenAndNotTiny() {
        assertEquals(720 to 1320, Resolution.FULL.scaled(720, 1320))
        assertEquals(540 to 990, Resolution.THREE_QUARTERS.scaled(720, 1320))
        // Landscape follows the viewer turned; odd sizes round down to even.
        assertEquals(1168 to 540, Resolution.HALF.scaled(2337, 1081))
        assertEquals(Resolution.MIN_FOLLOW to 330, Resolution.QUARTER.scaled(720, 1320))
    }

    @Test
    fun unsetSoundFollowsTheMetadataAndTheMicrophoneStartsOff() {
        val unset = AppSettings()
        assertTrue(unset.audioAllowed(listOf("x11", "pulseaudio")))
        assertFalse(unset.audioAllowed(listOf("x11")))
        assertFalse(unset.copy(audio = false).audioAllowed(listOf("pulseaudio")))
        assertTrue(unset.copy(audio = true).audioAllowed(emptyList()))
        assertNull(unset.microphone)
        assertNull(unset.videoModeChoice)
        assertNull(unset.camera)
        // Unset stays unset in the file, so a later default applies.
        val file = File(tmp.root, "p.properties")
        AppSettingsStore(file).save(unset)
        assertFalse("permission." in file.readText())
        assertFalse("home.mode" in file.readText())
    }

    @Test
    fun unchangedSettingsFollowTheSecurityLevelsDefaults() {
        val hardened = AppDefaults(homeMode = HomeMode.PRIVATE, permissionsFromMetadata = false)
        val unset = AppSettings(defaults = hardened)
        assertEquals(HomeMode.PRIVATE, unset.homeMode)
        assertFalse(unset.audioAllowed(listOf("pulseaudio")))
        assertFalse(unset.networkAllowed(listOf("network", "ipc")))
        // What the user chose stays.
        val chosen = unset.copy(homeModeChoice = HomeMode.SHARED, audio = true, network = true)
        assertEquals(HomeMode.SHARED, chosen.homeMode)
        assertTrue(chosen.audioAllowed(emptyList()) && chosen.networkAllowed(emptyList()))
        // At the default level the metadata decides.
        assertTrue(AppSettings().networkAllowed(listOf("network")))
        assertFalse(AppSettings().networkAllowed(listOf("ipc")))
        assertEquals(HomeMode.SHARED, AppSettings().homeMode)
        // The clipboard: shared unless the level or the user says otherwise.
        assertTrue(AppSettings().sharesClipboard)
        val private = AppSettings(defaults = AppDefaults(clipboard = false))
        assertFalse(private.sharesClipboard)
        assertTrue(private.copy(clipboard = true).sharesClipboard)
        // The system call filter and the camera follow the defaults until the app overrides them.
        assertTrue(AppSettings().blocksExtraSyscalls)
        assertFalse(AppSettings(defaults = AppDefaults(blockExtraSyscalls = false)).blocksExtraSyscalls)
        assertFalse(AppSettings(blockExtraSyscalls = false).blocksExtraSyscalls)
        val cameraDefaults = AppDefaults(cameraResolution = 480, cameraFrameRate = 15)
        assertEquals(480 to 15, AppSettings(defaults = cameraDefaults).let { it.cameraResolution to it.cameraFrameRate })
        assertEquals(1080 to 30, AppSettings(defaults = cameraDefaults, cameraResolutionOverride = 1080, cameraFrameRateOverride = 30).let { it.cameraResolution to it.cameraFrameRate })
        // The store hands the defaults to what it loads, saved or not.
        val file = File(tmp.root, "d.properties")
        assertEquals(HomeMode.PRIVATE, AppSettingsStore(file, hardened).load().homeMode)
        AppSettingsStore(file, hardened).save(AppSettings(defaults = hardened, resolutionChoice = Resolution.HALF))
        assertEquals(hardened, AppSettingsStore(file, hardened).load().defaults)
        assertEquals(HomeMode.SHARED, AppSettingsStore(file).load().homeMode)
    }

    @Test
    fun resolutionAndInterfaceSizeFollowTheDefaultsUntilChosen() {
        // Flatdroid's own defaults: 75% and 125%.
        assertEquals(Resolution.THREE_QUARTERS to 125, AppSettings().let { it.resolution to it.interfaceSize })
        val defaults = AppDefaults(resolution = Resolution.HALF, interfaceSize = 100)
        val file = File(tmp.root, "r.properties")
        AppSettingsStore(file, defaults).save(AppSettings(defaults = defaults))
        assertEquals(Resolution.HALF to 100, AppSettingsStore(file, defaults).load().let { it.resolution to it.interfaceSize })
        // An app's own choice stays; one equal to the default is read as following it, so it follows a new default.
        AppSettingsStore(file, defaults).save(AppSettings(defaults = defaults, resolutionChoice = Resolution.FULL, interfaceSizeChoice = 100))
        val reread = AppSettingsStore(file, defaults).load()
        assertEquals(Resolution.FULL to null, reread.resolutionChoice to reread.interfaceSizeChoice)
        AppSettingsStore(file, defaults).save(reread)
        val loaded = AppSettingsStore(file, AppDefaults(resolution = Resolution.QUARTER, interfaceSize = 200)).load()
        assertEquals(Resolution.FULL to 200, loaded.resolution to loaded.interfaceSize)
    }

    @Test
    fun renderingFollowsTheDefaultUntilChosen() {
        assertEquals(Rendering.AUTOMATIC, AppSettings().rendering)
        val defaults = AppDefaults(rendering = Rendering.SOFTWARE)
        val file = File(tmp.root, "rendering.properties")
        val store = AppSettingsStore(file, defaults)
        store.save(AppSettings(defaults = defaults))
        assertEquals(Rendering.SOFTWARE, store.load().rendering)
        store.save(AppSettings(defaults = defaults, renderingChoice = Rendering.GL))
        assertEquals(Rendering.GL, store.load().rendering)
        // An own choice that equals a new default is read as following it.
        assertEquals(Rendering.GL, AppSettingsStore(file, AppDefaults(rendering = Rendering.AUTOMATIC)).load().rendering)
        assertEquals(null, AppSettingsStore(file, AppDefaults(rendering = Rendering.GL)).load().renderingChoice)
    }

    @Test
    fun environmentTextIsOneNameValuePerLine() {
        assertEquals(
            mapOf("VLC_PLUGIN_PATH" to "/app/lib/vlc/plugins", "A" to "x=y z", "EMPTY" to ""),
            EnvironmentText.parse("VLC_PLUGIN_PATH=/app/lib/vlc/plugins\n\n# comment\n  A=x=y z  \nEMPTY="),
        )
        assertEquals(emptyMap<String, String>(), EnvironmentText.parse(""))
        assertEquals(null, EnvironmentText.parse("no equals sign"))
        assertEquals(null, EnvironmentText.parse("1BAD=x"))
        assertEquals(null, EnvironmentText.parse("-u=PATH"))
        assertEquals("A=1\nB=2", EnvironmentText.format(linkedMapOf("A" to "1", "B" to "2")))
    }

    @Test
    fun brokenValuesFallBackToDefaults() {
        val broken = File(tmp.root, "x.properties").apply {
            writeText("display.resolution=custom\ndisplay.width=99999\ndisplay.height=abc\nlastOpened=x\npermission.audio=maybe\npermission.microphone=always\n")
        }
        assertEquals(AppSettings(Resolution.CUSTOM), AppSettingsStore(broken).load())
    }

    @Test
    fun anImportLeavesWhatWidensReachAsItIsHere() {
        fun file(text: String) = File(tmp.root, "a.App.properties").apply { writeText(text) }
        val imported = file(
            "home.mode=shared\ndev.whole=true\nstorage.sdcard=true\npermission.microphone=true\npermission.video=portal\npermission.camera=true\npermission.screen=true\n" +
                "permission.microphone.always=true\npermission.camera.always=true\nenv.LD_PRELOAD=/home/user/x.so\npermission.network=true\n" +
                "filter.blockExtraSyscalls=false\npermission.audio=false\nhome.shareHiddenFiles=true\n" +
                "permission.clipboard=true\n",
        ).readBytes()
        val local = file(
            "home.mode=private\ndev.whole=false\nenv.LANG=de_DE.UTF-8\npermission.network=false\n" +
                "permission.clipboard=false\n",
        ).readBytes()
        val loaded = AppSettingsStore(file(AppSettingsStore.imported(imported, local).decodeToString())).load()
        assertEquals(
            AppSettings(
                homeModeChoice = HomeMode.PRIVATE, microphone = true, videoModeChoice = VideoMode.PORTAL, camera = true, screen = true, network = false, audio = false,
                clipboard = false, environment = mapOf("LANG" to "de_DE.UTF-8"),
            ),
            loaded,
        )
        val alone = AppSettingsStore(file(AppSettingsStore.imported(imported, null).decodeToString())).load()
        // The camera and the screen ask at use, as the microphone does: they come in, "Always allow" doesn't.
        assertEquals(AppSettings(microphone = true, videoModeChoice = VideoMode.PORTAL, camera = true, screen = true, audio = false), alone)
    }

    @Test
    fun theFlagVersionsAgreeWithTheListVersions() {
        // The overview, the Permissions page and the launcher ask the same question in different shapes.
        val hardened = AppSettings(defaults = AppDefaults(permissionsFromMetadata = false))
        for (settings in listOf(AppSettings(), hardened, AppSettings(audio = false, network = true, microphone = true, videoModeChoice = VideoMode.DEVICE),
            hardened.copy(screen = true, continueWhileHidden = true))) {
            for (asks in listOf(true, false)) {
                assertEquals(settings.audioAllowed(if (asks) listOf("pulseaudio") else emptyList()), settings.audioOn(asks))
                assertEquals(settings.networkAllowed(if (asks) listOf("network") else emptyList()), settings.networkOn(asks))
                assertEquals(settings.microphoneAllowed(if (asks) listOf("pulseaudio") else emptyList()), settings.microphoneOn(asks))
                for (all in listOf(true, false)) {
                    val context = FlatpakContext(devices = if (all) listOf("all") else emptyList(), filesystems = if (asks) listOf("xdg-pictures/Camera:create") else emptyList())
                    assertEquals(settings.videoFor(context), settings.videoFor(all, asks))
                    assertEquals(settings.watchesCameraPortal(context), settings.watchesCameraPortal(all, asks))
                }
            }
        }
        assertTrue(AppSettings().defaultOn(true))
        assertFalse(AppSettings().defaultOn(false))
        assertFalse(hardened.defaultOn(true))
    }

    @Test
    fun launchArgsSplitOnAnyWhitespace() {
        assertEquals(listOf("--a", "b", "c"), LaunchArgs.parse("  --a \t b\n c "))
        assertEquals(emptyList<String>(), LaunchArgs.parse("  "))
    }

    @Test
    fun microphoneAndCameraFollowTheMetadataUntilOverridden() {
        val sound = listOf("x11", "pulseaudio")
        val allDevices = FlatpakContext(devices = listOf("all"))
        val camera = FlatpakContext(filesystems = listOf("xdg-pictures/Camera:create"))
        val plain = FlatpakContext(sockets = sound, devices = listOf("dri"))
        // By default: the microphone for an app that asks for sound; the camera's device for one
        // that asks for all devices, its portal for a hint that it uses one, none for the rest.
        val unset = AppSettings()
        assertTrue(unset.microphoneAllowed(sound))
        assertFalse(unset.microphoneAllowed(listOf("x11")))
        assertEquals(VideoMode.PORTAL, unset.videoFor(camera))
        assertEquals(VideoMode.DEVICE, unset.videoFor(allDevices))
        assertEquals(null, unset.videoFor(plain))
        // Sound off turns the microphone off with it.
        assertFalse(unset.copy(audio = false).microphoneAllowed(sound))
        // An override wins either way.
        assertFalse(unset.copy(microphone = false).microphoneAllowed(sound))
        assertTrue(unset.copy(microphone = true).microphoneAllowed(sound))
        assertEquals(VideoMode.PORTAL, unset.copy(videoModeChoice = VideoMode.PORTAL).videoFor(allDevices))
        assertEquals(VideoMode.DEVICE, unset.copy(videoModeChoice = VideoMode.DEVICE).videoFor(plain))
        assertFalse(unset.copy(camera = false).cameraAllowed(camera))
        // Hardened's level doesn't grant what apps ask for: both are off until turned on.
        val hardened = AppSettings(defaults = AppDefaults(permissionsFromMetadata = false))
        assertFalse(hardened.microphoneAllowed(sound))
        assertFalse(hardened.cameraAllowed(allDevices))
        assertFalse(hardened.cameraAllowed(camera))
        assertTrue(hardened.copy(microphone = true, audio = true).microphoneAllowed(sound))
        // Not saved unless overridden; an override is saved either way.
        val file = File(tmp.root, "m.properties")
        AppSettingsStore(file).save(unset)
        assertFalse("permission.microphone" in file.readText() || "permission.camera" in file.readText())
        AppSettingsStore(file).save(unset.copy(microphone = false, camera = false))
        assertEquals(false to false, AppSettingsStore(file).load().let { it.microphone to it.camera })
        // A camera mode from before the switch follows the default.
        file.writeText("permission.camera=off\n")
        assertEquals(null, AppSettingsStore(file).load().camera)
    }

    @Test
    fun automaticCameraLearnsFromWhatTheAppUsed() {
        val unset = AppSettings()
        // Asks for all devices: the device, until seen asking for the portal instead.
        assertEquals(VideoMode.DEVICE, unset.videoFor(allDevices = true, hint = false))
        assertTrue(unset.watchesCameraPortal(allDevices = true, hint = false))
        assertEquals(VideoMode.PORTAL, unset.copy(cameraPortalSeen = true).videoFor(allDevices = true, hint = false))
        // An app known to read the device stays there, and isn't watched.
        val both = unset.copy(cameraPortalSeen = true, cameraDeviceUsed = true)
        assertEquals(VideoMode.DEVICE, both.videoFor(allDevices = true, hint = true))
        assertFalse(both.watchesCameraPortal(allDevices = true, hint = true))
        // Neither: no camera, watched; seen asking: the portal, no longer watched.
        assertEquals(null, unset.videoFor(allDevices = false, hint = false))
        assertTrue(unset.watchesCameraPortal(allDevices = false, hint = false))
        assertEquals(VideoMode.PORTAL, unset.copy(cameraPortalSeen = true).videoFor(allDevices = false, hint = false))
        assertFalse(unset.copy(cameraPortalSeen = true).watchesCameraPortal(allDevices = false, hint = false))
        // Only Automatic is watched; the hardened level's default is off.
        assertFalse(unset.copy(videoModeChoice = VideoMode.DEVICE).watchesCameraPortal(allDevices = true, hint = false))
        val hardened = AppSettings(defaults = AppDefaults(permissionsFromMetadata = false))
        assertFalse(hardened.cameraOn)
        assertEquals(null, hardened.videoFor(allDevices = true, hint = true))
        assertFalse(hardened.watchesCameraPortal(allDevices = true, hint = true))
        // GL by default for every app that gets a camera, also one only asking for all devices
        // (a camera app not seen reading one yet); not for the screen alone, nor with the camera off.
        val allDevices = FlatpakContext(devices = listOf("all"))
        assertTrue(unset.cameraAllowed(allDevices))
        assertTrue(unset.cameraAllowed(FlatpakContext(filesystems = listOf("xdg-pictures/Camera"))))
        assertFalse(unset.cameraAllowed(FlatpakContext()))
        assertFalse(hardened.copy(screen = true, continueWhileHidden = true).cameraAllowed(allDevices))
        assertFalse(unset.copy(camera = false).cameraAllowed(allDevices))
    }

    @Test
    fun usageStaysLocalOnImport() {
        val file = File(tmp.root, "u.properties")
        val imported = "usage.launches=99\nusage.millis=5000000\nresolution=50\n".toByteArray()
        val local = "usage.launches=2\nusage.millis=60000\n".toByteArray()
        file.writeBytes(AppSettingsStore.imported(imported, local))
        assertEquals(2 to 60_000L, AppSettingsStore(file).load().let { it.launches to it.usedMillis })
        file.writeBytes(AppSettingsStore.imported(imported, null))
        assertEquals(0 to 0L, AppSettingsStore(file).load().let { it.launches to it.usedMillis })
    }

    @Test
    fun aCameraValueEqualToTheDefaultIsNoOverride() {
        val file = File(tmp.root, "c.properties")
        file.writeText("camera.resolution=720\ncamera.frameRate=30\n")
        val loaded = AppSettingsStore(file).load()
        assertNull(loaded.cameraResolutionOverride)
        assertNull(loaded.cameraFrameRateOverride)
        file.writeText("camera.resolution=1080\ncamera.frameRate=15\n")
        assertEquals(1080 to 15, AppSettingsStore(file).load().let { it.cameraResolutionOverride to it.cameraFrameRateOverride })
    }

    @Test
    fun launchArgumentsRoundTripAndAreKeptLocalOnImport() {
        assertEquals(listOf("--hold", "-e", "x"), LaunchArgs.parse("  --hold  -e\tx "))
        assertEquals(emptyList<String>(), LaunchArgs.parse(" "))
        val f = File(tmp.root, "appsettings/b.App.properties")
        val store = AppSettingsStore(f)
        store.save(AppSettings(launchArgs = listOf("--hold", "--x=1")))
        assertEquals(listOf("--hold", "--x=1"), store.load().launchArgs)
        val imported = File(tmp.root, "appsettings/c.App.properties").apply { writeBytes(AppSettingsStore.imported(f.readBytes(), null)) }
        assertEquals(emptyList<String>(), AppSettingsStore(imported).load().launchArgs)
    }

    @Test
    fun theScreenIsOffByDefaultAndNeedsTheAppToRunHidden() {
        val callApp = FlatpakContext(devices = listOf("all"))
        // Off at every level until turned on.
        assertFalse(AppSettings().screenAllowed(callApp))
        assertFalse(AppSettings(defaults = AppDefaults(permissionsFromMetadata = false)).screenAllowed(callApp))
        // On, it works only while the app keeps running hidden; the choice stays meanwhile.
        val on = AppSettings(screen = true)
        assertFalse(on.screenOn)
        assertFalse(on.screenAllowed(callApp))
        assertTrue(on.copy(continueWhileHidden = true).screenAllowed(callApp))
        // The screen alone brings video, and the watch for the portal, at a level where the camera is off.
        val hardenedScreen = AppSettings(screen = true, continueWhileHidden = true, defaults = AppDefaults(permissionsFromMetadata = false))
        assertEquals(VideoMode.DEVICE, hardenedScreen.videoFor(allDevices = true, hint = false))
        assertTrue(hardenedScreen.watchesCameraPortal(allDevices = false, hint = false))
        assertFalse(hardenedScreen.cameraAllowed(callApp))
        // Both off: no video, no watch.
        val neither = AppSettings(camera = false)
        assertEquals(null, neither.videoFor(allDevices = true, hint = true))
        assertFalse(neither.watchesCameraPortal(allDevices = false, hint = false))
    }
}
