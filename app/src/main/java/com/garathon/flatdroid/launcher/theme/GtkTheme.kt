package com.garathon.flatdroid.launcher.theme

/**
 * GTK 3's own theme in Android's accent color. GTK 3 has no accent setting: its blue is written out
 * in the stylesheets inside its library, so those are read from the library the app uses
 * ([GResource]), recolored ([AccentTint]) and given to it as a theme of Flatdroid's. A few rules are
 * added for what GTK leaves gray: the menu bar, and pressed or checked buttons.
 */
object GtkTheme {
    const val LIBRARY = "libgtk-3.so.0"
    /** Its stylesheet is used only for the theme named Adwaita, so it is part of Flatdroid's. */
    const val HANDY_LIBRARY = "libhandy-1.so.0"

    /** Where GTK looks for the theme [name] in a data folder: its light and its dark stylesheet. */
    fun lightPath(name: String) = "themes/$name/gtk-3.0/gtk.css"
    fun darkPath(name: String) = "themes/$name/gtk-3.0/gtk-dark.css"

    /**
     * The same for GTK 4, which takes the theme's name from GSettings too in an Alpine program: its
     * own style, as it has an accent color only through libadwaita.
     */
    fun gtk4Files(name: String): Map<String, String> = listOf("gtk.css", "gtk-dark.css").associate { file ->
        "themes/$name/gtk-4.0/$file" to "@import url(\"resource:///org/gtk/libgtk/theme/Default/$file\");\n"
    }

    /** A theme's name; a new accent needs a new one, as GTK loads a theme again only when its name changes. */
    fun name(accent: Int?): String = if (accent == null) "Flatdroid" else "Flatdroid-%06x".format(accent)

    /**
     * The [dark] or light stylesheet in [accent] (null: GTK's blue) from [gtk]'s resources and, for
     * an app that has it, [handy]'s; null when GTK's isn't there or has no accent color.
     */
    fun stylesheet(gtk: GResource, handy: GResource?, accent: Int?, dark: Boolean): String? {
        val sheet = gtk.text(if (dark) "$ADWAITA/gtk-contained-dark.css" else "$ADWAITA/gtk-contained.css") ?: return null
        val base = SELECTED.find(sheet)?.groupValues?.get(1)?.toInt(16) ?: return null
        val handySheet = handy?.text(if (dark) "$HANDY/Adwaita-dark.css" else "$HANDY/Adwaita.css")
        val tint = accent?.let { AccentTint(base, it) }
        return buildString(sheet.length + (handySheet?.length ?: 0) + RULES.length + SPARE) {
            append(recolor(sheet.replace("url(\"assets/", "url(\"resource://$ADWAITA/assets/"), tint)).append('\n')
            if (handySheet != null) append(recolor(handySheet, tint)).append('\n')
            append(RULES)
        }
    }

    /**
     * [css] with every color written out (`#rrggbb`, `rgb()`, `rgba()`) through [tint]. Scanned by
     * hand: a regular expression's search copies the whole text again for each of its 1,500 matches.
     */
    internal fun recolor(css: String, tint: AccentTint?): String {
        if (tint == null) return css
        val out = StringBuilder(css.length + SPARE)
        var done = 0
        var at = 0
        while (at < css.length) {
            val hex = css[at] == '#'
            if (!hex && !(css[at] == 'r' && css.startsWith("rgb", at) && (at == 0 || !css[at - 1].isLetterOrDigit()))) {
                at++
                continue
            }
            val start = if (hex) at + 1 else css.indexOf('(', at) + 1
            // Past the color's red, green and blue, packed in the low bits; 0 when this isn't one.
            val found = if (hex) hexColor(css, start) else if (start - at in 4..5) channels(css, start) else 0L
            if (found == 0L) {
                at++
                continue
            }
            val rgb = (found and 0xFFFFFF).toInt()
            at = (found shr 24).toInt()
            val new = tint.map(rgb)
            if (new == rgb) continue
            out.append(css, done, start)
            if (hex) out.append("%06x".format(new)) else out.append("${new shr 16}, ${new shr 8 and 0xFF}, ${new and 0xFF}")
            done = at
        }
        return out.append(css, done, css.length).toString()
    }

    /** `rrggbb` at [start] in [css]: where it ends and its value, as [recolor] takes them. */
    private fun hexColor(css: String, start: Int): Long {
        val end = start + 6
        if (end > css.length || end < css.length && css[end].isLetterOrDigit()) return 0
        var rgb = 0
        for (i in start until end) rgb = (rgb shl 4) or Character.digit(css[i], 16).also { if (it < 0) return 0 }
        return (end.toLong() shl 24) or rgb.toLong()
    }

    /** `r, g, b` at [start] in [css], the same way. */
    private fun channels(css: String, start: Int): Long {
        var at = start
        var rgb = 0
        for (channel in 0..2) {
            if (channel > 0) {
                if (at >= css.length || css[at] != ',') return 0
                at++
                while (at < css.length && css[at] == ' ') at++
            }
            val first = at
            var value = 0
            while (at < css.length && at - first < 3 && css[at] in '0'..'9') value = value * 10 + (css[at++] - '0')
            if (at == first || value > 255) return 0
            rgb = (rgb shl 8) or value
        }
        return (at.toLong() shl 24) or rgb.toLong()
    }

    private const val ADWAITA = "/org/gtk/libgtk/theme/Adwaita"
    private const val HANDY = "/sm/puri/handy/themes"
    private const val SPARE = 4096
    private val SELECTED = Regex("@define-color theme_selected_bg_color #([0-9a-fA-F]{6});")

    /** Not for buttons with a color of their own, or a title bar's. */
    private const val BUTTON = "button:not(:disabled):not(:backdrop):not(.suggested-action):not(.destructive-action):not(.titlebutton):not(.osd):not(:link)"

    private val RULES = """
        |menubar > menuitem:hover, .menubar > menuitem:hover { background-color: @theme_selected_bg_color; color: @theme_selected_fg_color; box-shadow: none; }
        |$BUTTON:checked, $BUTTON:active { background-image: image(alpha(@theme_selected_bg_color, 0.3)); border-color: alpha(@theme_selected_bg_color, 0.7); }
        |""".trimMargin()
}
