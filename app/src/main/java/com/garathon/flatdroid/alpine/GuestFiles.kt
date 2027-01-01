package com.garathon.flatdroid.alpine

/** Contents of the files Flatdroid generates for the guest. Pure, so they can be unit-tested. */
object GuestFiles {
    /** Used when Android reports no usable DNS server. */
    val FALLBACK_DNS = listOf("1.1.1.1", "9.9.9.9")

    /** musl reads at most three nameserver lines. */
    private const val MAX_NAMESERVERS = 3

    /**
     * resolv.conf for [servers] (textual IPv4/IPv6 addresses, as Android reports them). IPv6
     * scope suffixes are dropped and link-local IPv6 servers skipped, since the guest can't name
     * the interface. [preferred] (the Private DNS provider's addresses, already known to answer)
     * replace the network's servers entirely: musl asks every listed server at once, so any of the
     * network's left in would still see each lookup. Falls back to [FALLBACK_DNS] when nothing
     * usable remains.
     */
    fun resolvConf(servers: List<String>, preferred: List<String> = emptyList()): String {
        fun usable(list: List<String>) = list
            .map { it.substringBefore('%').trim() }
            .filter { it.isNotEmpty() && !it.lowercase().startsWith("fe80:") }
            .distinct()
        val chosen = usable(preferred).ifEmpty { usable(servers) }
        return chosen.take(MAX_NAMESERVERS).ifEmpty { FALLBACK_DNS }.joinToString("") { "nameserver $it\n" }
    }

    /**
     * Flatpak's CLI runs an app's or extension's `/app/bin/apply_extra` through bwrap, which can't
     * run under proot; this answers that call as done, and Flatdroid runs the script itself
     * afterwards ([com.garathon.flatdroid.flatpak.tasks.ExtraData]). Every other call goes to bwrap.
     * Flatpak may pass the arguments in a file descriptor (`--args`).
     */
    val BWRAP_STAND_IN = """
        |#!/bin/sh
        |previous=
        |for arg in "$@"; do
        |  [ "${'$'}arg" = /app/bin/apply_extra ] && exit 0
        |  if [ "${'$'}previous" = --args ] && tr '\0' '\n' < /proc/self/fd/"${'$'}arg" 2>/dev/null | grep -qx /app/bin/apply_extra; then
        |    exit 0
        |  fi
        |  previous=${'$'}arg
        |done
        |exec /usr/bin/bwrap "$@"
        |""".trimMargin()

    /**
     * `/usr/bin/bwrap` in an Alpine program's root: bwrap can't run under proot, so this refuses as
     * bwrap does on a kernel without user namespaces. Programs that try a sandbox first (GTK's image
     * loaders through glycin) know that refusal and go on without one; real bwrap's failure there is
     * one they don't know, and GTK aborts.
     */
    val NO_NAMESPACES_BWRAP = """
        |#!/bin/sh
        |echo "bwrap: No permissions to create new namespace, likely because the kernel does not allow non-privileged user namespaces." >&2
        |exit 1
        |""".trimMargin()

    fun hosts(): String = "127.0.0.1 localhost\n::1 localhost\n"

    /**
     * Alpine's passwd ([base]) with an entry for [uid] if it has none, home /root: processes that
     * run as the app's own IDs look themselves up (Openbox crashes without an entry).
     */
    fun passwdWith(base: String, uid: Int, gid: Int): String =
        withEntry(base, uid, "$APP_USER:x:$uid:$gid:Flatdroid:/root:/bin/sh")

    /** Alpine's group ([base]) with an entry for [gid] if it has none. */
    fun groupWith(base: String, gid: Int): String = withEntry(base, gid, "$APP_USER:x:$gid:")

    private fun withEntry(base: String, id: Int, entry: String): String {
        val lines = base.lines().filter { it.isNotBlank() }
        if (lines.any { it.split(':').getOrNull(2) == id.toString() }) return lines.joinToString("\n", postfix = "\n")
        return (lines + entry).joinToString("\n", postfix = "\n")
    }

    private const val APP_USER = "flatdroid"

    /** An empty Fontconfig file for [com.garathon.flatdroid.proot.GuestPaths.FONT_DIRS]: no host font directories. */
    fun fontDirs(): String =
        "<?xml version=\"1.0\"?>\n<!DOCTYPE fontconfig SYSTEM \"urn:fontconfig:fonts.dtd\">\n<fontconfig>\n</fontconfig>\n"

    /**
     * The terminal's configuration (foot's `foot.ini`) for a terminal app: nothing the app writes
     * makes it start a program or open anything. URLs, desktop notifications and the bell run no
     * command, no utmp helper runs, and no key opens another terminal (it would be a shell among the
     * helpers). The app may set the clipboard by escape sequence only when it shares the
     * [clipboard], and never read it. Android's monospace font with Android's others as fallbacks
     * ([terminalFonts]); [title] is the window's until the app sets its own. The keys an Android keyboard's Copy
     * and Paste press ([com.garathon.flatdroid.viewer.input.Keysyms.PASTE]) work on the clipboard: foot's own Shift+Insert pastes the primary selection, which is off here.
     */
    fun footIni(title: String, clipboard: Boolean, fontSize: Int = TERMINAL_FONT_SIZE): String = """
        |[main]
        |font=monospace:size=$fontSize
        |title=${title.filter { it >= ' ' && it != '\u007f' }.take(200)}
        |utmp-helper=none
        |
        |[security]
        |osc52=${if (clipboard) "copy-enabled" else "disabled"}
        |
        |[url]
        |launch=/bin/true
        |
        |[desktop-notifications]
        |command=/bin/true
        |
        |[bell]
        |system=no
        |
        |[key-bindings]
        |spawn-terminal=none
        |show-urls-launch=none
        |clipboard-copy=Control+Shift+c Control+Insert XF86Copy
        |clipboard-paste=Control+Shift+v Shift+Insert XF86Paste
        |primary-paste=none
        |""".trimMargin()

    /** The terminal's font size in points, scaled by the output's scale (the app's Interface size). */
    const val TERMINAL_FONT_SIZE = 10

    /**
     * Fontconfig for the terminal: Alpine's own, Android's fonts at [androidFonts], and monospace
     * as Android's (DejaVu on a device without it, [com.garathon.flatdroid.setup.PackageGroup.TERMINAL]).
     */
    fun terminalFonts(androidFonts: String): String = """
        |<?xml version="1.0"?>
        |<!DOCTYPE fontconfig SYSTEM "urn:fontconfig:fonts.dtd">
        |<fontconfig>
        |  <include ignore_missing="yes">/etc/fonts/fonts.conf</include>
        |  <dir>$androidFonts</dir>
        |  <alias binding="strong"><family>monospace</family><prefer><family>Droid Sans Mono</family><family>DejaVu Sans Mono</family></prefer></alias>
        |</fontconfig>
        |""".trimMargin()

    /** A new random machine-id: 32 lowercase hex digits. */
    fun machineId(random: java.util.Random = java.security.SecureRandom()): String =
        (1..16).joinToString("", postfix = "\n") { "%02x".format(random.nextInt(256)) }

    /** passwd for a Flatpak root: root, and "user" with the app's Android UID, at /home/user. */
    fun passwd(uid: Int, gid: Int): String =
        "root:x:0:0:root:/root:/bin/sh\nuser:x:$uid:$gid:user:/home/user:/bin/sh\n"

    fun group(gid: Int): String = "root:x:0:\nuser:x:$gid:\n"

    /** A runtime's `/etc/shells`: what an IDE's wrapper would write there (a terminal checks it), by both paths. */
    fun shells(): String = "/bin/sh\n/bin/bash\n/usr/bin/sh\n/usr/bin/bash\n"

    /**
     * A runtime's FLTK options, with no option set: what FLTK writes when it finds none. With its
     * options group there, FLTK has nothing to write back.
     */
    fun fltkPrefs(): String = "; FLTK preferences file format 1.0\n; vendor: fltk.org\n; application: fltk\n\n[.]\n\n\n[./options]\n\n"

    /**
     * labwc's configuration, as [openboxRc]'s: normal windows maximised, the same keys, no minimise
     * button. Without [titleBars] a maximised window has none, and one that isn't keeps them so it can be
     * moved and maximised again; apps are asked not to draw their own either way. Only
     * these key bindings. A tap on the empty desktop brings back minimised windows (apps can still
     * minimise themselves) and does nothing else: labwc's defaults open a menu
     * that starts a terminal and offers to exit, and its window list always shows a desktop and
     * "Go there...", which a tap before the app's window is up would open. Primary selection off:
     * only copies are a clipboard here, as with X11.
     */
    fun labwcRc(titleBars: Boolean = true): String {
        // An X11 window may name several types, the one it means first (Qt: a dialog, or else normal), or none (old games):
        // "normal" would match the first kind and miss the second, so what isn't maximised is named.
        val small = SMALL_WINDOWS.joinToString("") { "<query type=\"$it\"/>" }
        fun none(button: String) = "<mousebind button=\"$button\" action=\"Press\"><action name=\"None\"/></mousebind>"
        // Focus brings a minimised window back.
        val restore = "<mousebind button=\"Left\" action=\"Press\"><action name=\"ForEach\"><query iconified=\"yes\"/>" +
            "<then><action name=\"Focus\"/></then></action></mousebind>"
        return """
            |<?xml version="1.0" encoding="UTF-8"?>
            |<labwc_config>
            |<core><decoration>server</decoration><primarySelection>no</primarySelection></core>
            |<focus><followMouse>no</followMouse></focus>
            |<snapping><range inner="$SNAP_RANGE" outer="$SNAP_RANGE"/><cornerRange>0</cornerRange></snapping>
            |<theme><titlebar><layout>:max,close</layout></titlebar>${if (titleBars) "" else "<maximizedDecoration>none</maximizedDecoration>"}</theme>
            |<keyboard>
            |<keybind key="A-F4"><action name="Close"/></keybind>
            |<keybind key="A-Tab"><action name="NextWindow"/></keybind>
            |</keyboard>
            |<mouse><default/><context name="Root">$restore${none("Right")}${none("Middle")}</context></mouse>
            |<windowRules>
            |<windowRule identifier="*"><action name="If">$small<else><action name="Maximize"/></else></action></windowRule>
            |</windowRules>
            |</labwc_config>
            |""".trimMargin()
    }

    /** The window types that Openbox, too, leaves at their size. A Wayland window is a dialog to labwc when it has a parent or a fixed size. */
    private val SMALL_WINDOWS = listOf("dialog", "splash", "utility", "toolbar", "menu", "dock", "desktop", "notification")

    /**
     * How near an output's edge (pixels) a dragged window is let go to snap, the top one
     * maximizing it: labwc's 10 needs a finger on Flatdroid's top bar, 32 still felt tight, 64 too wide.
     * The sides snap to halves from as far. No corner snaps (a quarter of a phone's screen).
     */
    const val SNAP_RANGE = 48

    /** The name of [themerc] among Openbox's themes. */
    const val OPENBOX_THEME = "Flatdroid"

    /** labwc's own file over its built-in theme, in its configuration directory. */
    const val LABWC_THEME_OVERRIDE = "themerc-override"

    /**
     * The window decorations' theme, for Openbox and labwc alike so windows look the same on X11
     * as on Wayland: labwc's built-in look (its default colours), or with [dark] the same in the
     * dark colours GTK's Adwaita uses, following the apps' theme. Keys left out keep the window
     * manager's defaults.
     */
    fun themerc(dark: Boolean): String {
        val c = if (dark) DARK_DECORATIONS else LIGHT_DECORATIONS
        return """
            |border.width: 1
            |padding.width: 4
            |padding.height: 3
            |window.handle.width: 0
            |window.client.padding.width: 0
            |window.client.padding.height: 0
            |window.active.border.color: ${c.border}
            |window.inactive.border.color: ${c.border}
            |window.active.title.bg: flat solid
            |window.active.title.bg.color: ${c.title}
            |window.inactive.title.bg: flat solid
            |window.inactive.title.bg.color: ${c.inactiveTitle}
            |window.active.label.bg: parentrelative
            |window.active.label.text.color: ${c.text}
            |window.inactive.label.bg: parentrelative
            |window.inactive.label.text.color: ${c.inactiveText}
            |window.label.text.justify: center
            |window.active.button.unpressed.bg: parentrelative
            |window.active.button.unpressed.image.color: ${c.text}
            |window.active.button.hover.bg: flat solid
            |window.active.button.hover.bg.color: ${c.hover}
            |window.active.button.pressed.bg: flat solid
            |window.active.button.pressed.bg.color: ${c.pressed}
            |window.inactive.button.unpressed.bg: parentrelative
            |window.inactive.button.unpressed.image.color: ${c.inactiveText}
            |window.active.handle.bg: flat solid
            |window.active.handle.bg.color: ${c.title}
            |window.inactive.handle.bg: flat solid
            |window.inactive.handle.bg.color: ${c.inactiveTitle}
            |window.active.grip.bg: parentrelative
            |window.inactive.grip.bg: parentrelative
            |menu.border.width: 1
            |menu.border.color: ${c.border}
            |menu.items.bg: flat solid
            |menu.items.bg.color: ${c.menu}
            |menu.items.text.color: ${c.text}
            |menu.items.active.bg: flat solid
            |menu.items.active.bg.color: ${c.title}
            |menu.items.active.text.color: ${c.text}
            |menu.title.bg: flat solid
            |menu.title.bg.color: ${c.title}
            |menu.title.text.color: ${c.text}
            |osd.border.width: 1
            |osd.border.color: ${c.border}
            |osd.bg: flat solid
            |osd.bg.color: ${c.menu}
            |osd.label.text.color: ${c.text}
            |""".trimMargin()
    }

    private class Decorations(
        val title: String, val inactiveTitle: String, val text: String, val inactiveText: String,
        val border: String, val hover: String, val pressed: String, val menu: String,
    )

    /** labwc's built-in colours. */
    private val LIGHT_DECORATIONS = Decorations(
        title = "#e1dedb", inactiveTitle = "#f6f5f4", text = "#000000", inactiveText = "#000000",
        border = "#aaaaaa", hover = "#d2cfcb", pressed = "#c6c2bd", menu = "#fcfbfa",
    )

    /** Adwaita's dark header bar and popover colours. */
    private val DARK_DECORATIONS = Decorations(
        title = "#303030", inactiveTitle = "#242424", text = "#ffffff", inactiveText = "#9a9996",
        border = "#1b1b1b", hover = "#3d3d3d", pressed = "#4a4a4a", menu = "#383838",
    )

    /**
     * Openbox's whole configuration (a user rc.xml replaces Openbox's defaults, it isn't merged):
     * normal windows maximised with their title bars kept (GTK3/Qt windows need them to close);
     * no minimise button, since there is no taskbar to bring a window back; tapping the empty
     * desktop brings back minimised windows (apps can still minimise themselves) and does nothing
     * else (Openbox's window list also shows its desktops); close and maximise buttons, moving and resizing. Without [titleBars] windows have no
     * decorations at all (apps then close through their own menus). Written for every session and
     * bound into Alpine when Openbox starts.
     */
    fun openboxRc(titleBars: Boolean = true): String {
        fun bind(button: String, event: String, actions: String) =
            "<mousebind button=\"$button\" action=\"$event\">$actions</mousebind>"
        val focus = "<action name=\"Focus\"/><action name=\"Raise\"/>"
        // Focus brings a minimised window back.
        val restore = "<action name=\"ForEach\"><iconified>yes</iconified><then><action name=\"Focus\"/></then></action>"
        val resize = listOf("Top", "Bottom", "Left", "Right", "TLCorner", "TRCorner", "BLCorner", "BRCorner")
            .joinToString("") { "<context name=\"$it\">${bind("Left", "Drag", "<action name=\"Resize\"/>")}</context>" }
        return """
            |<?xml version="1.0" encoding="UTF-8"?>
            |<openbox_config xmlns="http://openbox.org/3.4/rc">
            |<focus><focusNew>yes</focusNew><followMouse>no</followMouse></focus>
            |<placement><policy>Smart</policy><center>yes</center></placement>
            |<theme><name>$OPENBOX_THEME</name><titleLayout>NLMC</titleLayout><keepBorder>yes</keepBorder><animateIconify>no</animateIconify></theme>
            |<desktops><number>1</number></desktops>
            |<keyboard>
            |<keybind key="A-F4"><action name="Close"/></keybind>
            |<keybind key="A-Tab"><action name="NextWindow"/></keybind>
            |</keyboard>
            |<mouse>
            |<dragThreshold>8</dragThreshold>
            |<doubleClickTime>500</doubleClickTime>
            |<context name="Frame">${bind("A-Left", "Drag", "<action name=\"Move\"/>")}</context>
            |$resize
            |<context name="Titlebar">${bind("Left", "Press", focus)}${bind("Left", "Drag", "<action name=\"Move\"/>")}${bind("Left", "DoubleClick", "<action name=\"ToggleMaximize\"/>")}</context>
            |<context name="Client">${bind("Left", "Press", focus)}${bind("Middle", "Press", focus)}${bind("Right", "Press", focus)}</context>
            |<context name="Close">${bind("Left", "Click", "<action name=\"Close\"/>")}</context>
            |<context name="Maximize">${bind("Left", "Click", "<action name=\"ToggleMaximize\"/>")}</context>
            |<context name="Root">${bind("Left", "Press", restore)}</context>
            |</mouse>
            |<applications><application class="*" type="normal"><maximized>yes</maximized>${if (titleBars) "" else "<decor>no</decor>"}</application></applications>
            |</openbox_config>
            |""".trimMargin()
    }

    /**
     * Flatpak's `languages` value: the device's languages (BCP 47 tags, most preferred first)
     * reduced to language codes, plus English, e.g. "de;en".
     */
    fun flatpakLanguages(languageTags: List<String>): String =
        (languageTags.map { it.substringBefore('-').substringBefore('_').lowercase() } + "en")
            .filter { it.isNotEmpty() && it != "und" }
            .distinct()
            .joinToString(";")

    /** Flatpak's value for "download every translation". */
    const val ALL_LANGUAGES = "*"

    /**
     * Stand-ins for /proc and /proc/sys entries that Android doesn't let apps read, keyed by guest
     * path. Most values are plausible rather than real (tools only need them to parse); the ones in
     * [REAL_PROC] are the kernel's own.
     */
    fun fakeProc(
        cpuCount: Int,
        kernelRelease: String,
        kernelVersion: String,
        uptimeSeconds: Long,
        bootEpochSeconds: Long,
        capLastCap: Int,
    ): Map<String, String> {
        val cpus = cpuCount.coerceAtLeast(1)
        val idle = uptimeSeconds.coerceAtLeast(1) * 100 // USER_HZ ticks
        val perCpu = "100 0 100 $idle 0 0 0 0 0 0"
        val stat = buildString {
            append("cpu  ${100L * cpus} 0 ${100L * cpus} ${idle * cpus} 0 0 0 0 0 0\n")
            for (i in 0 until cpus) append("cpu$i $perCpu\n")
            append("intr 0\nctxt 0\nbtime $bootEpochSeconds\nprocesses 1\nprocs_running 1\nprocs_blocked 0\nsoftirq 0\n")
        }
        return linkedMapOf(
            "/proc/loadavg" to "0.00 0.00 0.00 1/1 1\n",
            "/proc/stat" to stat,
            "/proc/uptime" to "$uptimeSeconds.00 ${idle * cpus / 100}.00\n",
            "/proc/version" to "Linux version $kernelRelease (android) $kernelVersion\n",
            "/proc/vmstat" to "pgpgin 0\npgpgout 0\npswpin 0\npswpout 0\npgfault 0\npgmajfault 0\n",
            "/proc/sys/kernel/cap_last_cap" to "$capLastCap\n",
            "/proc/sys/fs/inotify/max_user_watches" to "8192\n",
            "/proc/sys/kernel/overflowuid" to "65534\n",
            "/proc/sys/kernel/overflowgid" to "65534\n",
            PCI_DEVICES to "",
        )
    }

    /**
     * The PCI devices' list, which Android lets apps see but not read (10 and later; 7.0 lets them).
     * libpci exits the program when it can't (older Chromium-based programs read the GPU through
     * it: an Electron 9 app's GPU process died at start, and the app with it). Phones have no PCI
     * bus, so an empty list is what most would show anyway.
     */
    const val PCI_DEVICES = "/proc/bus/pci/devices"

    /**
     * The stand-ins ([fakeProc]) that hold the real values: the kernel's version (from uname), its
     * last capability, Linux's fixed overflow IDs, and no PCI devices ([PCI_DEVICES]). Flatpaks get
     * these too; the others (frozen counters, a load of 0) would only mislead an app that reads them.
     */
    val REAL_PROC = setOf("/proc/version", "/proc/sys/kernel/cap_last_cap", "/proc/sys/kernel/overflowuid", "/proc/sys/kernel/overflowgid", PCI_DEVICES)

    /**
     * The kernel's ID of this boot, which OSTree needs to create Flatpak's repository. Android 8.0
     * and 8.1 don't let apps read it (7 and 9 to 16 do).
     */
    const val BOOT_ID = "/proc/sys/kernel/random/boot_id"

    /**
     * The boot ID stored as `<boot time> <ID> [<boot count>]` ([bootIdRecord]) if it belongs to
     * this boot, else null. Android's boot count ([bootCount], when both have one) decides: it
     * changes only with a boot. Otherwise the boot time, [bootEpochSeconds]: the wall clock less
     * the uptime, known only to the second, so it may move by a few seconds within one boot, and
     * a change of the clock by more than a minute takes it for another boot.
     */
    fun storedBootId(stored: String?, bootEpochSeconds: Long, bootCount: Int? = null): String? {
        val parts = stored?.trim()?.split(' ') ?: return null
        val time = parts.firstOrNull()?.toLongOrNull() ?: return null
        val id = parts.getOrNull(1)?.takeIf { BOOT_ID_FORMAT.matches(it) } ?: return null
        val count = parts.getOrNull(2)?.toIntOrNull()
        if (count != null && bootCount != null) return id.takeIf { count == bootCount }
        return id.takeIf { kotlin.math.abs(time - bootEpochSeconds) <= BOOT_TIME_SLACK_SECONDS }
    }

    fun bootIdRecord(bootEpochSeconds: Long, id: String, bootCount: Int? = null) =
        "$bootEpochSeconds $id" + (bootCount?.let { " $it" } ?: "") + "\n"

    private const val BOOT_TIME_SLACK_SECONDS = 60
    private val BOOT_ID_FORMAT = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    /** cap_last_cap when the kernel's can't be found: Linux 5.9's. */
    const val DEFAULT_CAP_LAST_CAP = 40
}
