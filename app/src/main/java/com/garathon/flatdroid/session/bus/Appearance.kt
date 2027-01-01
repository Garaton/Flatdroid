package com.garathon.flatdroid.session.bus

/**
 * What the settings portal tells apps about the look Android asks for: dark or light,
 * the accent color ([accent], `0xRRGGBB`, null for none), high contrast and reduced motion, and
 * GTK 3's theme in that color ([gtkTheme], null for GTK's own).
 */
data class Appearance(
    val dark: Boolean,
    val accent: Int? = null,
    val highContrast: Boolean = false,
    val reducedMotion: Boolean = false,
    val gtkTheme: String? = null,
) {
    /** The `org.freedesktop.appearance` namespace's keys and values. */
    fun values(): Map<String, Variant> = buildMap {
        put(Portal.COLOR_SCHEME, Variant("u", if (dark) Portal.PREFER_DARK else Portal.PREFER_LIGHT))
        accent?.let { put(Portal.ACCENT_COLOR, Variant("(ddd)", Struct(channel(it, 16), channel(it, 8), channel(it, 0)))) }
        put(Portal.CONTRAST, Variant("u", if (highContrast) 1u else 0u))
        put(Portal.REDUCED_MOTION, Variant("u", if (reducedMotion) 1u else 0u))
    }

    /** Every namespace served, for [Portal]'s settings. */
    fun settings(): Map<String, Map<String, Variant>> = buildMap {
        put(Portal.APPEARANCE, values())
        // Where GTK 3 takes its theme's name from on Wayland.
        gtkTheme?.let { put(Portal.GNOME_INTERFACE, mapOf(Portal.GTK_THEME to Variant("s", it))) }
    }

    /** A setting's new value. */
    data class Change(val namespace: String, val key: String, val value: Variant)

    /** The settings whose value differs in [next]: one `SettingChanged` each. */
    fun changes(next: Appearance): List<Change> {
        val before = settings()
        return next.settings().flatMap { (namespace, values) ->
            values.filter { (key, value) -> before[namespace]?.get(key) != value }.map { (key, value) -> Change(namespace, key, value) }
        }
    }

    private fun channel(rgb: Int, shift: Int): Double = ((rgb shr shift) and 0xFF) / 255.0
}
