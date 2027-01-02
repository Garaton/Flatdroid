package com.garathon.flatdroid.settings

import com.garathon.flatdroid.R

/**
 * The settings a security level sets ([SecurityLevel]). Each can still be changed on its own;
 * values that match no level are "Custom". None of them makes proot a sandbox: they narrow
 * what an app can reach.
 */
data class SecuritySettings(
    /** fdsec also refuses pidfd_open, process_madvise, kcmp, keyctl, add_key and request_key (apps can opt out). */
    val extraSyscallFilter: Boolean = true,
    /**
     * The helpers' /proc entries are hidden from the app's root (an empty directory over each).
     * Slows an app's launch (proot checks every bind on every file lookup), so not in Performant.
     */
    val hideHelperProcesses: Boolean = true,
    /**
     * An app stands still for a moment while each command it runs "on the host" starts, so it can't
     * put a link in a folder's place then and reach other apps' files. The folders are looked at
     * either way. An app that runs many commands feels it, so not in Performant.
     */
    val guardHostCommands: Boolean = true,
    /** Network and sound follow what an app's metadata asks for; otherwise they're off until allowed. */
    val permissionsFromMetadata: Boolean = true,
    /** The home an app gets until the user picks one. */
    val defaultHomeMode: HomeMode = HomeMode.SHARED,
    /** Only CPU and memory information from /sys, and `devices=all` gives no device group. */
    val limitDevices: Boolean = false,
    /** Flatdroid's screens can't be captured. */
    val hideScreen: Boolean = false,
    /** Each app's and its runtime's deployed files are checked against a baseline before launch. */
    val checkFilesBeforeLaunch: Boolean = false,
    /** Apps get Android's fonts (their list tells apps and websites the device's Android version and maker). */
    val androidFonts: Boolean = true,
    /** Apps share the clipboard with Android (through the VNC viewer) until changed per app. */
    val shareClipboard: Boolean = true,
    /** Apps' notifications show as Android's until changed per app. */
    val appNotifications: Boolean = true,
    /**
     * Wayland apps' sessions also offer X11 (Xwayland) until changed per app.
     */
    val offerX11: Boolean = true,
    /**
     * Apps get Android's time zone and its language and region as their locale. Off, they get UTC
     * and the generic C.UTF-8, which hint at no location and no language.
     */
    val shareLocale: Boolean = true,
) {
    /** What an app's own settings start as; [UserSettings.appDefaults] adds the camera's. */
    val appDefaults: AppDefaults get() =
        AppDefaults(homeMode = defaultHomeMode, permissionsFromMetadata = permissionsFromMetadata, clipboard = shareClipboard, notifications = appNotifications, x11 = offerX11, blockExtraSyscalls = extraSyscallFilter)
}

/**
 * Presets for [SecuritySettings], asked for before setup. Performant trusts every installed
 * Flatpak; Default assumes some are malicious without knowing Flatdroid; Hardened assumes one
 * knows exactly how Flatdroid works, and gives up speed and features for it.
 */
enum class SecurityLevel(
    override val settings: SecuritySettings,
    override val labelRes: Int,
    override val hintRes: Int,
) : Preset<SecuritySettings> {
    PERFORMANT(
        SecuritySettings(extraSyscallFilter = false, hideHelperProcesses = false, guardHostCommands = false),
        R.string.security_level_performant, R.string.security_level_performant_hint,
    ),
    DEFAULT(SecuritySettings(), R.string.security_level_default, R.string.security_level_default_hint),
    HARDENED(
        SecuritySettings(
            permissionsFromMetadata = false,
            defaultHomeMode = HomeMode.PRIVATE,
            limitDevices = true,
            hideScreen = true,
            checkFilesBeforeLaunch = true,
            androidFonts = false,
            shareClipboard = false,
            appNotifications = false,
            offerX11 = false,
            shareLocale = false,
        ),
        R.string.security_level_hardened, R.string.security_level_hardened_hint,
    ),
    ;

    companion object {
        /** The level whose settings these are; null for Custom. */
        fun of(settings: SecuritySettings): SecurityLevel? = entries.presetFor(settings)
    }
}
