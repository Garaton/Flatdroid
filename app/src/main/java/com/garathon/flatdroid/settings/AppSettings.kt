package com.garathon.flatdroid.settings

import com.garathon.flatdroid.camera.AndroidCameras
import com.garathon.flatdroid.camera.ScreenStreamer
import com.garathon.flatdroid.flatpak.FlatpakContext
import com.garathon.flatdroid.launcher.LaunchEnvironment
import com.garathon.flatdroid.proot.DevNodes
import com.garathon.flatdroid.util.WHITESPACE
import com.garathon.flatdroid.util.io.writeTextAtomically
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringWriter
import java.util.Properties

/**
 * The size of an app's screen: a share of the viewer's size ([percent]), which it follows as the
 * phone turns, or the user's own fixed size ([CUSTOM]). Smaller shares draw everything larger
 * (the viewer scales the screen up) and cost less to send.
 */
enum class Resolution(val percent: Int?) {
    FULL(100), THREE_QUARTERS(75), HALF(50), QUARTER(25), CUSTOM(null);

    /** The screen's size for a viewer of [viewWidth] x [viewHeight]; even sizes, at least [MIN_FOLLOW]. Not for [CUSTOM]. */
    fun scaled(viewWidth: Int, viewHeight: Int): Pair<Int, Int> {
        val p = requireNotNull(percent) { "a custom size follows nothing" }
        fun side(view: Int) = (view * p / 100 / 2 * 2).coerceIn(MIN_FOLLOW, AppSettings.MAX_SIZE)
        return side(viewWidth) to side(viewHeight)
    }

    companion object {
        /** The smallest side a followed size gets (a quarter of a small phone's width is less). */
        const val MIN_FOLLOW = 200
    }
}

/**
 * How GTK 4 and Qt Quick apps draw. [AUTOMATIC] is software unless the app's camera is on (its
 * preview needs GL to keep up); [SOFTWARE] and [GL] are always that.
 */
enum class Rendering(val key: String) { AUTOMATIC("automatic"), SOFTWARE("software"), GL("gl") }

/** How an app's video (its cameras and the screen) reaches it ([AppSettings.videoFor]). */
enum class VideoMode(val key: String) {
    /** Flatdroid picks [DEVICE], [PORTAL] or none from the metadata and what the app was seen to use. */
    AUTOMATIC("automatic"),
    /** A `/dev/video*` per camera and for the screen, answered by a preloaded library; no helper processes. */
    DEVICE("device"),
    /** Flatpak's camera portal, with PipeWire and the portal among the helpers. */
    PORTAL("portal"),
}

/** What an app gets as its home. None of them isolates the app; they change what it can reach. */
enum class HomeMode {
    /** The shared home (`Documents/Flatdroid` unless the user chose another folder). */
    SHARED,
    /** The app's own folder in Flatdroid's private storage; files come in by import. */
    PRIVATE,
    /** A new home, settings included, at every launch; nothing is kept after the app closes. */
    TEMPORARY,
    /** All of Android's shared storage is the home (needs All files access); hidden config and key files stay private to the app. */
    ANDROID,
}

/**
 * What a Flatpak's own settings start as, from Flatdroid's settings ([SecuritySettings.appDefaults],
 * [UserSettings.appDefaults]): a setting the user hasn't overridden for the app follows these.
 */
data class AppDefaults(
    val homeMode: HomeMode = HomeMode.SHARED,
    /** Network and sound are on when the app's metadata asks for them; otherwise off until the user turns them on. */
    val permissionsFromMetadata: Boolean = true,
    val clipboard: Boolean = true,
    /** The app's notifications show as Android's. */
    val notifications: Boolean = true,
    /** A Wayland app's session also offers X11 through Xwayland. */
    val x11: Boolean = true,
    /** The filter also refuses the system calls apps rarely need (the security level's choice). */
    val blockExtraSyscalls: Boolean = true,
    val cameraResolution: Int = AndroidCameras.DEFAULT_RESOLUTION,
    val cameraFrameRate: Int = AndroidCameras.DEFAULT_FRAME_RATE,
    val screenScale: Int = ScreenStreamer.DEFAULT_SCALE,
    /** The screen's size for apps that don't choose their own (a share; never custom). */
    val resolution: Resolution = DEFAULT_RESOLUTION,
    /** How large Wayland apps draw everything, for apps that don't choose their own ([AppSettings.INTERFACE_SIZES]). */
    val interfaceSize: Int = DEFAULT_INTERFACE_SIZE,
    /** How GTK 4 and Qt Quick apps draw, for apps that don't choose their own. */
    val rendering: Rendering = Rendering.AUTOMATIC,
) {
    companion object {
        val DEFAULT_RESOLUTION = Resolution.THREE_QUARTERS
        const val DEFAULT_INTERFACE_SIZE = 125
        /** The resolutions a default can be: the shares (a custom size is the app's own). */
        val DEFAULT_RESOLUTIONS = Resolution.entries.filter { it.percent != null }
    }
}

/** Flatdroid's choices for one Flatpak. */
data class AppSettings(
    /** The screen's size: a share of the viewer's, or [customWidth] x [customHeight]; null follows [defaults] ([resolution]). */
    val resolutionChoice: Resolution? = null,
    /** Used with [Resolution.CUSTOM] only. */
    val customWidth: Int = CUSTOM_WIDTH,
    val customHeight: Int = CUSTOM_HEIGHT,
    /** Electron needed its fallback flags ("GPU process isn't usable" without them). Managed by the launcher. */
    val fallbackElectronFlags: Boolean = false,
    /** The app asked for the camera portal in a session without it ([VideoMode.AUTOMATIC]). Managed by the launcher. */
    val cameraPortalSeen: Boolean = false,
    /** The app read a camera's or the screen's `/dev/video*`. Managed by the launcher. */
    val cameraDeviceUsed: Boolean = false,
    /**
     * The app's root has no /.flatpak-info: KDE's frameworks reported that they would run
     * processes on the host. Managed by the launcher.
     */
    val withoutFlatpakInfo: Boolean = false,
    /** When the app was last launched, in milliseconds since the epoch; null if never. */
    val lastOpened: Long? = null,
    /** How many times the app was launched. Managed by the launcher. */
    val launches: Int = 0,
    /** How long the app ran in all, in milliseconds: from its window being ready to its exit, so roughly. Managed by the launcher. */
    val usedMillis: Long = 0,
    /**
     * For an app asking for all devices: bind the host's whole /dev, Binder included, instead of
     * the device groups Flatpak names. Shown only with developer options.
     */
    val wholeDev: Boolean = false,
    /** Sound output (the PulseAudio socket); null follows [defaults] ([audioAllowed]). */
    val audio: Boolean? = null,
    /**
     * Internet access: off, the app gets no resolv.conf and can't open Internet sockets. Null
     * follows [defaults] ([networkAllowed]).
     */
    val network: Boolean? = null,
    /**
     * Clipboard text goes both ways between the app and Android, through the viewer. Off, neither
     * way: Xvnc neither takes the viewer's clipboard nor sends its own, and on Wayland the viewer
     * offers the app no text and takes none, so the app can't read what was copied in Android.
     * Null follows [defaults] ([sharesClipboard]).
     */
    val clipboard: Boolean? = null,
    /**
     * The app's notifications (`org.freedesktop.Notifications` and the Notification portal) show
     * as Android's while it runs. Off, neither is served. Null follows [defaults] ([sendsNotifications]).
     */
    val notifications: Boolean? = null,
    /** Developer setting: the filter refuses the rarely used system calls for this app or not; null follows [defaults] ([blocksExtraSyscalls]). */
    val blockExtraSyscalls: Boolean? = null,
    /**
     * Developer setting: the app's hidden config and key files (.ssh, .gnupg, shell start-up,
     * .gitconfig, …) come from a location shared with the other apps that opt in, instead of the
     * app's own, in any home mode. Off by default, so apps don't share keys unless asked.
     */
    val shareHiddenFiles: Boolean = false,
    /**
     * Microphone input, through Android's microphone while the app records. By default on for an
     * app that asks for sound (its metadata can't say more; Grant asked permissions), off
     * otherwise; null follows [defaults] ([microphoneAllowed]). On, the user is asked in a
     * notification the first time the app records in a session, and the answer holds for that
     * session. Android's microphone permission is asked at the first Allow.
     */
    val microphone: Boolean? = null,
    /** With [microphone] on, record whenever the app does, without asking (needs Android's permission, asked when turned on). */
    val alwaysAllowMicrophone: Boolean = false,
    /** How the app's cameras and screen reach it; null is [VideoMode.AUTOMATIC] ([videoMode], [videoFor]). */
    val videoModeChoice: VideoMode? = null,
    /**
     * Android's cameras. By default on with Grant asked permissions, off otherwise; null follows
     * [defaults] ([cameraOn]). On, the user is asked in a notification the first time the app uses
     * a camera in a session, as for the [microphone], and Android's camera runs only while the app
     * takes its picture. Android's camera permission is asked at the first Allow.
     */
    val camera: Boolean? = null,
    /** With [camera] on, use it whenever the app does, without asking (needs Android's permission, asked when turned on). */
    val alwaysAllowCamera: Boolean = false,
    /**
     * Android's screen as one more camera, off by default at every level, and only with
     * [continueWhileHidden] ([screenOn]): a share stops while the app is paused. Each use is asked
     * in a notification, then by Android, and a share ends a few seconds after the app stops using it.
     */
    val screen: Boolean = false,
    /**
     * Developer setting: with [camera] on, the frames' short side, one of [AndroidCameras.RESOLUTIONS]
     * or [AndroidCameras.FULL_RESOLUTION] (each camera's largest size; a camera without it takes
     * its largest size below), instead of Flatdroid's; null follows [defaults] ([cameraResolution]).
     */
    val cameraResolutionOverride: Int? = null,
    /** Developer setting: with [camera] on, frames per second as the device's cameras offer them, instead of Flatdroid's; null follows [defaults] ([cameraFrameRate]). */
    val cameraFrameRateOverride: Int? = null,
    /**
     * Developer setting: with [screen] on, the screen's frames' size in percent of its own
     * ([ScreenStreamer.SCALES]) instead of Flatdroid's; null follows [defaults] ([screenScale]).
     */
    val screenScaleOverride: Int? = null,
    /** Developer setting: variables added to the app's environment, over Flatdroid's own. */
    val environment: Map<String, String> = emptyMap(),
    /** Developer setting: arguments added after the app's command (one argument each; no quoting). */
    val launchArgs: List<String> = emptyList(),
    /**
     * The app keeps running, with its sound, while Flatdroid's viewer isn't on screen. Off (the
     * default, which Flatdroid's settings don't change): it is muted at once and paused after a
     * minute, until the viewer is back ([com.garathon.flatdroid.session.HiddenPause]).
     */
    val continueWhileHidden: Boolean = false,
    /** X11 for an app that takes both (by default such an app gets Wayland). */
    val forceX11: Boolean = false,
    /**
     * A Gecko browser runs without its own sandbox ([com.garathon.flatdroid.launcher.Gecko]), which
     * it needs here to show pages. On by default, ignored for other apps.
     */
    val withoutBrowserSandbox: Boolean = true,
    /**
     * A Wayland session also offers X11 through Xwayland, for programs the app starts that take
     * only X11 (a launcher's games, an AppImage manager's AppImages). A developer setting; null
     * follows [defaults] ([offersX11]; a missing key, as before it had a default, is null). The
     * clipboard reaches X11 programs as it does Wayland ones: Android's is read only when one asks,
     * and the compositor's X11 bridge refuses a program while none of their windows has focus.
     */
    val xwayland: Boolean? = null,
    /**
     * An X11 app (one that takes only X11, or set to Force X11) runs on its own X server (Xvnc and
     * Openbox) instead of Xwayland in a Wayland session. A developer setting. Null, until the user
     * sets it, or set back to what it follows: on while an external VNC viewer is ([standaloneX]),
     * as it is without developer options.
     */
    val standaloneXChoice: Boolean? = null,
    /** On Wayland, how large the app draws everything, in percent ([INTERFACE_SIZES]); X11 apps keep their size. Null follows [defaults] ([interfaceSize]). */
    val interfaceSizeChoice: Int? = null,
    /** How GTK 4 and Qt Quick apps draw; null follows [defaults] ([rendering]). */
    val renderingChoice: Rendering? = null,
    /** The user's choice of home; null follows [defaults] ([homeMode]). */
    val homeModeChoice: HomeMode? = null,
    /**
     * All of shared storage at /sdcard. Shown, and bound, only while Flatdroid has access to all
     * of it (All files access, or the storage permission on Android 10 and older).
     */
    val sdcard: Boolean = false,
    /** What the settings the user hasn't changed follow; not saved (it comes from the security level). */
    val defaults: AppDefaults = AppDefaults(),
) {
    /**
     * These settings with what the launcher manages taken from [old]: the app's use (last opened,
     * launches, time) and what it learned about the app. None of it is a setting the user chose.
     */
    fun withLauncherState(old: AppSettings) = copy(
        lastOpened = old.lastOpened,
        launches = old.launches,
        usedMillis = old.usedMillis,
        fallbackElectronFlags = old.fallbackElectronFlags,
        cameraPortalSeen = old.cameraPortalSeen,
        cameraDeviceUsed = old.cameraDeviceUsed,
        withoutFlatpakInfo = old.withoutFlatpakInfo,
    )

    val homeMode: HomeMode get() = homeModeChoice ?: defaults.homeMode
    val resolution: Resolution get() = resolutionChoice ?: defaults.resolution
    val interfaceSize: Int get() = interfaceSizeChoice ?: defaults.interfaceSize
    /** [standaloneXChoice], or with none, whether an external VNC viewer is on ([externalViewer]): Xwayland would need wayvnc then, which costs more than Xvnc. */
    fun standaloneX(externalViewer: Boolean): Boolean = standaloneXChoice ?: externalViewer
    val rendering: Rendering get() = renderingChoice ?: defaults.rendering
    val offersX11: Boolean get() = xwayland ?: defaults.x11
    val sharesClipboard: Boolean get() = clipboard ?: defaults.clipboard
    val sendsNotifications: Boolean get() = notifications ?: defaults.notifications
    val blocksExtraSyscalls: Boolean get() = blockExtraSyscalls ?: defaults.blockExtraSyscalls
    val cameraResolution: Int get() = cameraResolutionOverride ?: defaults.cameraResolution
    val cameraFrameRate: Int get() = cameraFrameRateOverride ?: defaults.cameraFrameRate
    val screenScale: Int get() = screenScaleOverride ?: defaults.screenScale
    val videoMode: VideoMode get() = videoModeChoice ?: VideoMode.AUTOMATIC
    val cameraOn: Boolean get() = camera ?: defaults.permissionsFromMetadata
    val screenOn: Boolean get() = screen && continueWhileHidden

    /** Whether the app gets sound: its own setting, else [defaults] and whether its metadata asks for PulseAudio. */
    fun audioAllowed(sockets: List<String>): Boolean = audioOn(PULSEAUDIO_SOCKET in sockets)

    /**
     * The three below take what the app's metadata asks for as a flag ([audioOn] and [microphoneOn]:
     * PulseAudio's socket), as [videoFor] does, so the launcher, the overview and the Permissions
     * page can't work out a permission differently.
     */
    fun networkOn(requested: Boolean): Boolean = network ?: defaultOn(requested)

    fun audioOn(requested: Boolean): Boolean = audio ?: defaultOn(requested)

    fun microphoneOn(audioRequested: Boolean): Boolean = audioOn(audioRequested) && (microphone ?: defaultOn(audioRequested))

    /**
     * How the app gets its cameras and screen at its next launch: [VideoMode.DEVICE],
     * [VideoMode.PORTAL], or null for none (also when both are off). [allDevices]: its metadata
     * asks for all devices, which Flatpak itself requires for `/dev/video*`. [hint]:
     * [FlatpakContext.mayUseCamera]. [VideoMode.AUTOMATIC] picks the device for an app known to
     * read one, or that asks for all devices and wasn't seen asking for the portal instead; the
     * portal for an app seen asking for it, or with the hint; none otherwise (Flatdroid then
     * watches for the portal, [watchesCameraPortal]).
     */
    fun videoFor(allDevices: Boolean, hint: Boolean): VideoMode? = if (!cameraOn && !screenOn) null else when (videoMode) {
        VideoMode.DEVICE -> VideoMode.DEVICE
        VideoMode.PORTAL -> VideoMode.PORTAL
        VideoMode.AUTOMATIC -> when {
            cameraDeviceUsed || (allDevices && !cameraPortalSeen) -> VideoMode.DEVICE
            cameraPortalSeen || hint -> VideoMode.PORTAL
            else -> null
        }
    }

    /**
     * Flatdroid answers the camera portal itself, to learn that the app asks for it: in
     * [VideoMode.AUTOMATIC] with the camera or the screen on, when the app doesn't get the portal
     * and isn't known to read a device.
     */
    fun watchesCameraPortal(allDevices: Boolean, hint: Boolean): Boolean =
        (cameraOn || screenOn) && videoMode == VideoMode.AUTOMATIC && !cameraDeviceUsed && videoFor(allDevices, hint) != VideoMode.PORTAL

    /** What a permission the user hasn't set follows: [defaults] and whether the metadata asks for it. */
    fun defaultOn(requested: Boolean): Boolean = defaults.permissionsFromMetadata && requested

    /** Whether the app's microphone is on, whatever Android's permission: its own setting, else [defaults] and whether it asks for sound. */
    fun microphoneAllowed(sockets: List<String>): Boolean = microphoneOn(PULSEAUDIO_SOCKET in sockets)

    /** [videoFor] from the app's metadata (a program that reads `/dev/video*` itself counts as asking for all devices). */
    fun videoFor(context: FlatpakContext): VideoMode? = videoFor(DevNodes.ALL in context.devices || context.readsVideoDevices, context.mayUseCamera)

    /** [watchesCameraPortal] from the app's metadata. */
    fun watchesCameraPortal(context: FlatpakContext): Boolean = watchesCameraPortal(DevNodes.ALL in context.devices || context.readsVideoDevices, context.mayUseCamera)

    /**
     * Whether the app gets a camera at its next launch, whatever Android's permission ([videoFor]).
     * Also when [Rendering.AUTOMATIC] picks GL: a camera preview in GTK 4 or Qt Quick needs it, and
     * some (Qt's video sink) fail without it, so the app never reads a camera.
     */
    fun cameraAllowed(context: FlatpakContext): Boolean = cameraOn && videoFor(context) != null

    /** Whether the app gets the screen as a camera at its next launch ([videoFor]). */
    fun screenAllowed(context: FlatpakContext): Boolean = screenOn && videoFor(context) != null

    /** Whether the app gets the Internet: its own setting, else [defaults] and whether its metadata asks for the network. */
    fun networkAllowed(shared: List<String>): Boolean = networkOn(NETWORK in shared)

    /** The screen's size at launch for a viewer of [viewWidth] x [viewHeight]. */
    fun size(viewWidth: Int, viewHeight: Int): Pair<Int, Int> =
        if (resolution == Resolution.CUSTOM) customWidth to customHeight else resolution.scaled(viewWidth, viewHeight)

    companion object {
        const val CUSTOM_WIDTH = 1000
        const val CUSTOM_HEIGHT = 1400
        /** The interface sizes offered, in percent. */
        val INTERFACE_SIZES = listOf(50, 75, 100, 125, 150, 175, 200)
        const val MIN_SIZE = 320
        const val MAX_SIZE = 4096
        /** Flatpak's `sockets=` name for sound. */
        const val PULSEAUDIO_SOCKET = "pulseaudio"
        /** Flatpak's `shared=` name for the network. */
        const val NETWORK = "network"
    }
}

/**
 * [AppSettings.environment] as the user edits it: one `NAME=value` per line; blank lines and lines
 * starting with `#` are skipped.
 */
object EnvironmentText {
    /** The variables in [text], in order; null if a line isn't `NAME=value` with a usable name. */
    fun parse(text: String): Map<String, String>? {
        val variables = linkedMapOf<String, String>()
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val name = line.substringBefore('=', missingDelimiterValue = "")
            if (!LaunchEnvironment.isName(name)) return null
            variables[name] = line.substringAfter('=')
        }
        return variables
    }

    fun format(variables: Map<String, String>): String = variables.entries.joinToString("\n") { "${it.key}=${it.value}" }
}

/**
 * Keeps [AppSettings] in a properties file. Only a custom size is stored as numbers, so the
 * portrait and landscape choices follow Flatdroid's defaults; settings left at [appDefaults]
 * aren't stored, so they follow the security level.
 */
class AppSettingsStore(private val file: File, private val appDefaults: AppDefaults = AppDefaults()) {
    fun load(): AppSettings {
        if (!file.isFile) return AppSettings(defaults = appDefaults)
        val props = try {
            Properties().apply { file.inputStream().use { load(it) } }
        } catch (_: Exception) {
            return AppSettings(defaults = appDefaults)
        }
        val defaults = AppSettings()
        fun size(key: String, default: Int) =
            props.getProperty(key)?.toIntOrNull()?.takeIf { it in AppSettings.MIN_SIZE..AppSettings.MAX_SIZE } ?: default
        return AppSettings(
            resolutionChoice = Resolution.entries.firstOrNull { (it.percent?.toString() ?: "custom") == props.getProperty(KEY_RESOLUTION) }
                ?.takeIf { it != appDefaults.resolution },
            customWidth = size(KEY_WIDTH, defaults.customWidth),
            customHeight = size(KEY_HEIGHT, defaults.customHeight),
            fallbackElectronFlags = props.getProperty(KEY_ELECTRON_FALLBACK) == "true",
            cameraPortalSeen = props.getProperty(KEY_CAMERA_PORTAL_SEEN) == "true",
            cameraDeviceUsed = props.getProperty(KEY_CAMERA_DEVICE_USED) == "true",
            withoutFlatpakInfo = props.getProperty(KEY_NO_FLATPAK_INFO) == "true",
            lastOpened = props.getProperty(KEY_LAST_OPENED)?.toLongOrNull(),
            launches = props.getProperty(KEY_LAUNCHES)?.toIntOrNull()?.takeIf { it > 0 } ?: 0,
            usedMillis = props.getProperty(KEY_USED)?.toLongOrNull()?.takeIf { it > 0 } ?: 0,
            wholeDev = props.getProperty(KEY_WHOLE_DEV) == "true",
            audio = props.getProperty(KEY_AUDIO)?.toBooleanStrictOrNull(),
            network = props.getProperty(KEY_NETWORK)?.toBooleanStrictOrNull(),
            clipboard = props.getProperty(KEY_CLIPBOARD)?.toBooleanStrictOrNull(),
            notifications = props.getProperty(KEY_NOTIFICATIONS)?.toBooleanStrictOrNull(),
            blockExtraSyscalls = props.getProperty(KEY_EXTRA_SYSCALLS)?.toBooleanStrictOrNull(),
            shareHiddenFiles = props.getProperty(KEY_SHARE_HIDDEN_FILES) == "true",
            microphone = props.getProperty(KEY_MICROPHONE)?.toBooleanStrictOrNull(),
            videoModeChoice = VideoMode.entries.firstOrNull { it.key == props.getProperty(KEY_VIDEO) },
            camera = props.getProperty(KEY_CAMERA)?.toBooleanStrictOrNull(),
            screen = props.getProperty(KEY_SCREEN) == "true",
            // A saved value equal to the default is no override (older files saved these always).
            cameraResolutionOverride = props.getProperty(KEY_CAMERA_RESOLUTION)?.toIntOrNull()
                ?.takeIf { (it in AndroidCameras.RESOLUTIONS || it == AndroidCameras.FULL_RESOLUTION) && it != appDefaults.cameraResolution },
            cameraFrameRateOverride = props.getProperty(KEY_CAMERA_FRAME_RATE)?.toIntOrNull()
                ?.takeIf { it in 1..AndroidCameras.MAX_FRAME_RATE && it != appDefaults.cameraFrameRate },
            screenScaleOverride = props.getProperty(KEY_SCREEN_SCALE)?.toIntOrNull()
                ?.takeIf { it in ScreenStreamer.SCALES && it != appDefaults.screenScale },
            alwaysAllowMicrophone = props.getProperty(KEY_MICROPHONE_ALWAYS) == "true",
            alwaysAllowCamera = props.getProperty(KEY_CAMERA_ALWAYS) == "true",
            environment = props.stringPropertyNames()
                .filter { it.startsWith(KEY_ENV_PREFIX) }
                .map { it.removePrefix(KEY_ENV_PREFIX) }
                .filter(LaunchEnvironment::isName)
                .sorted()
                .associateWith { props.getProperty(KEY_ENV_PREFIX + it) },
            launchArgs = LaunchArgs.parse(props.getProperty(KEY_LAUNCH_ARGS).orEmpty()),
            forceX11 = props.getProperty(KEY_FORCE_X11) == "true",
            withoutBrowserSandbox = props.getProperty(KEY_WITHOUT_BROWSER_SANDBOX) != "false",
            xwayland = props.getProperty(KEY_XWAYLAND)?.toBooleanStrictOrNull(),
            standaloneXChoice = props.getProperty(KEY_STANDALONE_X)?.toBooleanStrictOrNull(),
            continueWhileHidden = props.getProperty(KEY_CONTINUE_HIDDEN) == "true",
            interfaceSizeChoice = props.getProperty(KEY_INTERFACE_SIZE)?.toIntOrNull()?.takeIf { it in AppSettings.INTERFACE_SIZES && it != appDefaults.interfaceSize },
            renderingChoice = Rendering.entries.firstOrNull { it.key == props.getProperty(KEY_RENDERING) }?.takeIf { it != appDefaults.rendering },
            homeModeChoice = HomeMode.entries.firstOrNull { it.name.lowercase() == props.getProperty(KEY_HOME_MODE) },
            sdcard = props.getProperty(KEY_SDCARD) == "true",
            defaults = appDefaults,
        )
    }

    fun save(settings: AppSettings) {
        val props = Properties()
        settings.resolutionChoice?.let { props.setProperty(KEY_RESOLUTION, it.percent?.toString() ?: "custom") }
        // Kept while another size is chosen, so switching back finds them.
        props.setProperty(KEY_WIDTH, settings.customWidth.toString())
        props.setProperty(KEY_HEIGHT, settings.customHeight.toString())
        props.setProperty(KEY_ELECTRON_FALLBACK, settings.fallbackElectronFlags.toString())
        if (settings.withoutFlatpakInfo) props.setProperty(KEY_NO_FLATPAK_INFO, "true")
        settings.lastOpened?.let { props.setProperty(KEY_LAST_OPENED, it.toString()) }
        if (settings.launches > 0) props.setProperty(KEY_LAUNCHES, settings.launches.toString())
        if (settings.usedMillis > 0) props.setProperty(KEY_USED, settings.usedMillis.toString())
        props.setProperty(KEY_WHOLE_DEV, settings.wholeDev.toString())
        settings.audio?.let { props.setProperty(KEY_AUDIO, it.toString()) }
        settings.network?.let { props.setProperty(KEY_NETWORK, it.toString()) }
        settings.clipboard?.let { props.setProperty(KEY_CLIPBOARD, it.toString()) }
        settings.notifications?.let { props.setProperty(KEY_NOTIFICATIONS, it.toString()) }
        settings.blockExtraSyscalls?.let { props.setProperty(KEY_EXTRA_SYSCALLS, it.toString()) }
        if (settings.shareHiddenFiles) props.setProperty(KEY_SHARE_HIDDEN_FILES, "true")
        settings.microphone?.let { props.setProperty(KEY_MICROPHONE, it.toString()) }
        if (settings.alwaysAllowMicrophone) props.setProperty(KEY_MICROPHONE_ALWAYS, "true")
        settings.videoModeChoice?.let { props.setProperty(KEY_VIDEO, it.key) }
        settings.camera?.let { props.setProperty(KEY_CAMERA, it.toString()) }
        if (settings.screen) props.setProperty(KEY_SCREEN, "true")
        if (settings.cameraPortalSeen) props.setProperty(KEY_CAMERA_PORTAL_SEEN, "true")
        if (settings.cameraDeviceUsed) props.setProperty(KEY_CAMERA_DEVICE_USED, "true")
        if (settings.alwaysAllowCamera) props.setProperty(KEY_CAMERA_ALWAYS, "true")
        settings.cameraResolutionOverride?.let { props.setProperty(KEY_CAMERA_RESOLUTION, it.toString()) }
        settings.cameraFrameRateOverride?.let { props.setProperty(KEY_CAMERA_FRAME_RATE, it.toString()) }
        settings.screenScaleOverride?.let { props.setProperty(KEY_SCREEN_SCALE, it.toString()) }
        for ((name, value) in settings.environment) props.setProperty(KEY_ENV_PREFIX + name, value)
        if (settings.launchArgs.isNotEmpty()) props.setProperty(KEY_LAUNCH_ARGS, LaunchArgs.format(settings.launchArgs))
        if (settings.forceX11) props.setProperty(KEY_FORCE_X11, "true")
        if (!settings.withoutBrowserSandbox) props.setProperty(KEY_WITHOUT_BROWSER_SANDBOX, "false")
        settings.xwayland?.let { props.setProperty(KEY_XWAYLAND, it.toString()) }
        settings.standaloneXChoice?.let { props.setProperty(KEY_STANDALONE_X, it.toString()) }
        settings.interfaceSizeChoice?.let { props.setProperty(KEY_INTERFACE_SIZE, it.toString()) }
        settings.renderingChoice?.let { props.setProperty(KEY_RENDERING, it.key) }
        if (settings.continueWhileHidden) props.setProperty(KEY_CONTINUE_HIDDEN, "true")
        settings.homeModeChoice?.let { props.setProperty(KEY_HOME_MODE, it.name.lowercase()) }
        if (settings.sdcard) props.setProperty(KEY_SDCARD, "true")
        file.writeTextAtomically(StringWriter().also { props.store(it, null) }.toString())
    }

    fun update(change: (AppSettings) -> AppSettings) = save(change(load()))

    /** Back to the defaults, keeping what the launcher manages ([AppSettings.withLauncherState]). */
    fun reset() {
        if (file.isFile) save(AppSettings(defaults = appDefaults).withLauncherState(load()))
    }

    fun delete() {
        file.delete()
    }

    companion object {
        /**
         * An app's settings file from an import, [imported], with the settings that widen what the
         * app can reach left as they are on this device ([local], its current file, or null for
         * none): whole /dev (with Binder), all of shared storage, the microphone and camera without
         * asking, the network, the clipboard, the system call filter, its home, its environment, its
         * launch arguments and a browser's own sandbox. A shared settings file can't turn them on.
         * The usage statistics stay as they are too.
         */
        fun imported(imported: ByteArray, local: ByteArray?): ByteArray {
            fun widensReach(key: String) =
                key in WIDENING_KEYS || key in USAGE_KEYS || key.startsWith(KEY_ENV_PREFIX)
            val props = Properties().apply { load(imported.inputStream()) }
            props.stringPropertyNames().filter(::widensReach).forEach { props.remove(it) }
            // Nothing asks when an app uses these, and Hardened has them off: an import may turn them off, not on.
            for (key in UNASKED_KEYS) if (props.getProperty(key) == "true") props.remove(key)
            if (local != null) {
                val current = Properties().apply { load(local.inputStream()) }
                current.stringPropertyNames().filter(::widensReach).forEach { props.setProperty(it, current.getProperty(it)) }
                for (key in UNASKED_KEYS) if (current.getProperty(key) == "true" && props.getProperty(key) == null) props.setProperty(key, "true")
            }
            return ByteArrayOutputStream().also { props.store(it, null) }.toByteArray()
        }

        private const val KEY_RESOLUTION = "display.resolution"
        private const val KEY_WIDTH = "display.width"
        private const val KEY_HEIGHT = "display.height"
        // The fallback flags' key keeps its first name, so existing installs keep their value.
        private const val KEY_ELECTRON_FALLBACK = "electron.newerFlags"
        private const val KEY_NO_FLATPAK_INFO = "flatpakInfo.none"
        private const val KEY_LAST_OPENED = "lastOpened"
        private const val KEY_LAUNCHES = "usage.launches"
        private const val KEY_USED = "usage.millis"
        private const val KEY_WHOLE_DEV = "dev.whole"
        private const val KEY_AUDIO = "permission.audio"
        private const val KEY_MICROPHONE = "permission.microphone"
        private const val KEY_MICROPHONE_ALWAYS = "permission.microphone.always"
        private const val KEY_VIDEO = "permission.video"
        private const val KEY_CAMERA = "permission.camera"
        private const val KEY_SCREEN = "permission.screen"
        private const val KEY_CAMERA_PORTAL_SEEN = "camera.portalSeen"
        private const val KEY_CAMERA_DEVICE_USED = "camera.deviceUsed"
        private const val KEY_CAMERA_ALWAYS = "permission.camera.always"
        private const val KEY_CAMERA_RESOLUTION = "camera.resolution"
        private const val KEY_CAMERA_FRAME_RATE = "camera.frameRate"
        private const val KEY_SCREEN_SCALE = "screen.scale"
        private const val KEY_ENV_PREFIX = "env."
        private const val KEY_LAUNCH_ARGS = "launch.args"
        private const val KEY_FORCE_X11 = "display.x11"
        private const val KEY_WITHOUT_BROWSER_SANDBOX = "browser.withoutSandbox"
        private const val KEY_XWAYLAND = "display.xwayland"
        private const val KEY_STANDALONE_X = "display.xvnc"
        private const val KEY_INTERFACE_SIZE = "display.interfaceSize"
        private const val KEY_RENDERING = "display.rendering"
        private const val KEY_CONTINUE_HIDDEN = "session.continueWhileHidden"
        private const val KEY_HOME_MODE = "home.mode"
        private const val KEY_SDCARD = "storage.sdcard"
        private const val KEY_NETWORK = "permission.network"
        private const val KEY_CLIPBOARD = "permission.clipboard"
        private const val KEY_NOTIFICATIONS = "permission.notifications"
        private const val KEY_EXTRA_SYSCALLS = "filter.blockExtraSyscalls"
        private const val KEY_SHARE_HIDDEN_FILES = "home.shareHiddenFiles"
        /** Statistics of this device: an import doesn't bring or replace them. */
        private val USAGE_KEYS = setOf(KEY_LAUNCHES, KEY_USED)
        private val WIDENING_KEYS = setOf(
            KEY_WHOLE_DEV, KEY_SDCARD, KEY_MICROPHONE_ALWAYS, KEY_CAMERA_ALWAYS, KEY_NETWORK, KEY_EXTRA_SYSCALLS, KEY_HOME_MODE,
            KEY_SHARE_HIDDEN_FILES, KEY_CLIPBOARD, KEY_LAUNCH_ARGS, KEY_WITHOUT_BROWSER_SANDBOX,
        )
        private val UNASKED_KEYS = setOf(KEY_NOTIFICATIONS, KEY_XWAYLAND, KEY_AUDIO)
    }
}

/** [AppSettings.launchArgs] as the user edits it: arguments separated by whitespace, each taken as it is (no quoting). */
object LaunchArgs {
    fun parse(text: String): List<String> = text.split(WHITESPACE).filter { it.isNotEmpty() }

    fun format(args: List<String>): String = args.joinToString(" ")
}
