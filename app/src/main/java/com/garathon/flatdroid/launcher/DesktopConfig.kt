package com.garathon.flatdroid.launcher

import com.garathon.flatdroid.launcher.theme.AccentTint

/**
 * Desktop settings every app gets from a directory at the end of `XDG_CONFIG_DIRS`, so an app's
 * own settings (in its config directory) still win: no minimise button in title bars that apps
 * draw themselves (there is no taskbar to bring a window back), and Android's dark mode and accent
 * color.
 */
object DesktopConfig {
    /**
     * GTK 3 and 4 read it from `gtk-3.0/settings.ini` and `gtk-4.0/settings.ini`. [theme] is for
     * GTK 3 on X11 ([com.garathon.flatdroid.launcher.theme.GtkTheme]); on Wayland the settings portal
     * names it, or [gsettingsDefaults].
     */
    fun gtkSettings(dark: Boolean, reduceMotion: Boolean = false, theme: String? = null): String =
        "[Settings]\n" +
            "gtk-decoration-layout=menu:maximize,close\n" +
            // A blinking cursor keeps the toolkit drawing; it stops after 3 seconds, as on a desktop that is left alone.
            "gtk-cursor-blink-timeout=3\n" +
            (if (reduceMotion) "gtk-enable-animations=0\n" else "") +
            (if (theme != null) "gtk-theme-name=$theme\n" else "") +
            "gtk-application-prefer-dark-theme=${if (dark) 1 else 0}\n"

    /** GNOME's settings as GLib's keyfile has them, for an Alpine program's GTK, which doesn't ask the portal: [theme]. */
    fun gsettingsDefaults(theme: String?): String =
        if (theme == null) "" else "[org/gnome/desktop/interface]\ngtk-theme='$theme'\n"

    /**
     * KDE's colors: the runtime's Breeze [scheme] ([breeze]) is what a desktop's kdeglobals holds
     * for it, its blue (selections, focus, links) in [accent]. Null without a scheme, and for the
     * light one without an accent, which is KDE's default.
     */
    fun kdeglobals(dark: Boolean, scheme: String?, accent: Int? = null): String? {
        if (scheme.isNullOrBlank()) return null
        if (accent == null) return scheme.takeIf { dark }
        val base = SELECTION.find(scheme)?.let(::color) ?: return scheme.takeIf { dark }
        val tint = AccentTint(base, accent, BREEZE_HUES)
        return COLOR.replace(scheme) { match ->
            val new = tint.map(color(match))
            "${match.groupValues[1]}=${new shr 16},${new shr 8 and 0xFF},${new and 0xFF}"
        }
    }

    private fun color(match: MatchResult): Int =
        match.groupValues.takeLast(3).fold(0) { rgb, channel -> (rgb shl 8) or channel.toInt().coerceAtMost(255) }

    /** The runtime's Breeze colors, relative to its files. */
    fun breeze(dark: Boolean) = "share/color-schemes/${if (dark) "BreezeDark" else "BreezeLight"}.colors"

    private val COLOR = Regex("^(\\w+)=(\\d{1,3}),(\\d{1,3}),(\\d{1,3})$", RegexOption.MULTILINE)
    /** The scheme's accent color: what a selection is filled with. */
    private val SELECTION = Regex("^\\[Colors:Selection]\\n(?:[^\\[\\n].*\\n)*?BackgroundNormal=(\\d{1,3}),(\\d{1,3}),(\\d{1,3})$", RegexOption.MULTILINE)
    /** How far the hues of Breeze's blues lie apart (selections and links), in degrees. */
    private const val BREEZE_HUES = 8f

    /** KDE's Qt platform theme, which applies kdeglobals; relative to the runtime's files. */
    val KDE_PLATFORM_THEMES = listOf(
        "lib/plugins/platformthemes/KDEPlasmaPlatformTheme6.so",
        "lib/plugins/platformthemes/KDEPlasmaPlatformTheme.so",
    )
}
