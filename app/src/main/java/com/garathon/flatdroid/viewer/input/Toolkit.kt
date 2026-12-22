package com.garathon.flatdroid.viewer.input

import android.system.Os
import com.garathon.flatdroid.proot.ProotRunner
import com.garathon.flatdroid.viewer.profiler.ProcStats
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * The interface toolkit an app draws with, from the libraries its processes have loaded (by
 * their own names: Flatpak's files are mapped under the names of the copies they were linked to,
 * [ElfName]) and how its processes were started (Chromium's and Electron's helpers are told their
 * `--type=`), and FLTK linked into an app's own executable ([FltkInside]). Apps of one toolkit scroll alike, so an app without a speed of its own starts from
 * its toolkit's ([start]).
 */
enum class Toolkit(val key: String) {
    GECKO("gecko"),
    CHROMIUM("chromium"),
    QT("qt"),
    /** Flutter's own engine, in a GTK 3 window: it draws and scrolls itself. */
    FLUTTER("flutter"),
    GTK4("gtk4"),
    GTK3("gtk3"),
    /** Java's AWT and Swing, on X11 only. */
    JAVA("java"),
    GTK2("gtk2"),
    /** wxWidgets on GTK: its own views step as it sets them, not as GTK's do. */
    WX("wx"),
    /** Enlightenment's EFL (its Elementary widgets). */
    EFL("efl"),
    FLTK("fltk"),
    /** Tk (Tcl's, Python's tkinter). */
    TK("tk"),
    /** SDL, whose apps (games mostly) draw everything themselves. */
    SDL("sdl");

    companion object {
        /**
         * Whether the app's scroll unit moves a share of its window's height, so a speed learnt for
         * one height doesn't hold for another, and each orientation keeps its own
         * ([ScrollSpeed.setup]): GTK 3 (as measured: about 7 pixels a step in a 1000 pixel tall
         * window, growing with it), GTK 4 except for Wayland's steps (a wheel notch moves a share of
         * the page: across a 540 pixel wide window two thirds of what it moves down a 1020 pixel
         * tall one, on Xwayland too), Qt (its own views step by a line, an item or about a column,
         * whatever the size, but an app's own view may step by a share of it: a tenth of its width
         * sideways in a file manager's), GTK 2 (the same rule as GTK 3's), toolkits not measured yet,
         * and an app whose toolkit isn't known. Gecko and Chromium
         * move the same at any height, and Flutter by a fixed amount a step (its engine's 53 pixels
         * times the step, down and across alike, whatever the window's size).
         */
        fun scrollsByHeight(toolkit: Toolkit?, waylandSteps: Boolean): Boolean = when (toolkit) {
            null, GTK3, GTK2, QT, JAVA, WX, EFL, FLTK, TK, SDL -> true
            GTK4 -> !waylandSteps
            GECKO, CHROMIUM, FLUTTER -> false
        }

        /**
         * How the step grows with the window's height where [scrollsByHeight]: GTK's (2 to 4) is the
         * scrolled page's size to the power of 2/3 (as measured: across a 540 pixel wide window
         * 0.62 to 0.67 of down a 1020 pixel tall one, 0.65 by the power). Null: not known (learnt
         * again from the same speed).
         */
        fun heightPower(toolkit: Toolkit?, waylandSteps: Boolean): Float? = when (toolkit) {
            GTK3, GTK2 -> GTK_POWER
            GTK4 -> if (waylandSteps) null else GTK_POWER
            else -> null
        }

        private const val GTK_POWER = 2f / 3

        /**
         * Whether the app's step follows the size of the view scrolled, not the window's (Qt: a pane
         * of a split view scrolls a different distance), so its speed is kept per layout ([ScrollSpeed.switchesLayouts]).
         */
        fun scrollsByView(toolkit: Toolkit?): Boolean = toolkit == QT

        /**
         * Whether the app scrolls sideways only by Shift and its vertical wheel, on X11 ([display]
         * one of [DISPLAYS]): Java's AWT takes X's sideways wheel buttons (6 and 7) for extra mouse
         * buttons, and its scroll panes turn a Shift+wheel sideways.
         */
        fun sidewaysByShift(toolkit: Toolkit?, display: String): Boolean = toolkit == JAVA && display != "wayland"

        fun of(key: String?): Toolkit? = entries.firstOrNull { it.key == key }

        /**
         * The toolkit from [names]: the loaded libraries' names (`libgtk-3.so.0`), and
         * [CHROMIUM_PROCESS] for a Chromium helper process. Gecko and Chromium (Electron too)
         * load GTK for their dialogs, and Chromium may load Qt, so they come first; Qt's web engine
         * is Chromium inside a Qt app, which is Qt. Flutter's window is GTK 3's, so it comes before
         * GTK; so do Java's (its GTK look loads GTK 3), wxWidgets', EFL's, FLTK's and Tk's, which
         * may load GTK for dialogs or their GTK port. SDL comes last: other toolkits' apps load it
         * for game controllers. [fltkInside] is asked only where FLTK would win: FLTK linked into the
         * app's executable counts as its library. Null: none of these.
         */
        fun detect(names: Sequence<String>, fltkInside: () -> Boolean = { false }): Toolkit? {
            val found = mutableSetOf<String>()
            for (name in names) for (marker in MARKERS) if (marker !in found && name.startsWith(marker)) found += marker
            fun any(vararg markers: String) = markers.any { it in found }
            return when {
                any(GECKO_LIB) -> GECKO
                any(*QT_WEB_ENGINE) -> QT
                any(CHROMIUM_PROCESS, CEF_LIB) -> CHROMIUM
                any(*QT_GUI) -> QT
                any(JAVA_LIB) -> JAVA
                any(FLUTTER_LIB) -> FLUTTER
                any(WX_LIB) -> WX
                any(EFL_LIB) -> EFL
                any(FLTK_LIB) || fltkInside() -> FLTK
                any(*TK_LIBS) -> TK
                any(GTK4_LIB) -> GTK4
                any(GTK3_LIB) -> GTK3
                any(GTK2_LIB) -> GTK2
                any(SDL_LIB) -> SDL
                else -> null
            }
        }

        /** The running app's toolkit: its processes are those its proot traces (verify on Xvnc). Worker thread. */
        fun ofRunningApp(): Toolkit? {
            val tracers = ProotRunner.running().filter { it.runsApp }.mapNotNull { it.pid }.toSet()
            if (tracers.isEmpty()) return null
            val uid = Os.getuid()
            val processes = File("/proc").listFiles { file -> file.name.all(Char::isDigit) }.orEmpty().filter { dir ->
                runCatching { Os.stat(dir.path).st_uid == uid }.getOrDefault(false) &&
                    runCatching { ProcStats.tracer(File(dir, "status").readText()) in tracers }.getOrDefault(false)
            }
            val names = mutableSetOf<String>()
            val paths = mutableSetOf<String>()
            val executables = mutableSetOf<String>()
            for (dir in processes) {
                val args = runCatching { File(dir, "cmdline").readText() }.getOrDefault("")
                if (args.contains(CHROMIUM_PROCESS)) names += CHROMIUM_PROCESS
                runCatching { File(dir, "maps").forEachLine { line -> line.indexOf('/').takeIf { it >= 0 }?.let { paths += line.substring(it) } } }
            }
            for (path in paths) {
                val name = path.substringAfterLast('/')
                if (name.startsWith(".l2s.") || ".so" !in name) {
                    val elf = ElfName.read(File(path)) ?: continue
                    if (elf.soname != null) names += elf.soname else {
                        executables += path
                        names += elf.needs
                    }
                } else names += name
            }
            return detect(names.asSequence()) { executables.any { FltkInside.found(File(it)) } }
        }

        /**
         * Where an app of [toolkit] without a speed of its own starts on [display] (one of [DISPLAYS]),
         * down or [across]: the interquartile mean of the apps measured in a frame
         * [START_COLUMNS] wide and [START_ROWS] tall ([startLines]), rounded to 0.05. Null: not measured.
         */
        fun start(toolkit: Toolkit, display: String, across: Boolean = false): Float? =
            STARTS["${toolkit.key}.$display${if (across) ".across" else ""}"]

        /**
         * The speeds apps of [toolkit] move by in their layouts on [display], down or [across], for
         * one that switches layouts ([ScrollSpeed.knowLayouts]): Qt's text views (a line a step), its
         * item views, and a file manager's view, as measured in the same frame as [start]'s, in
         * portrait (landscape is guessed from them, then learnt).
         */
        fun layouts(toolkit: Toolkit?, display: String, across: Boolean): List<Float> =
            if (toolkit != QT) emptyList() else QT_LAYOUTS["$display${if (across) ".across" else ""}"].orEmpty()

        /**
         * Across on Wayland also a text editor's own view (0.62) and a web browser's (1.5); across on
         * X11 a web browser's (0.4). Each steps by a line, an item or a column, the same at any
         * screen size. A file manager's view that steps by a share of its width sideways is left
         * out: its speed fits only a screen the size it was measured on, and one drag learns it.
         */
        private val QT_LAYOUTS = mapOf(
            "wayland" to listOf(1.25f, 1.49f, 2.54f), "wayland.across" to listOf(0.51f, 0.62f, 1.37f, 1.5f, 1.62f),
            "xwayland" to listOf(1.13f, 1.4f, 2.36f), "xwayland.across" to listOf(0.49f, 1.04f, 1.39f),
            "x11" to listOf(0.48f, 0.6f, 1.02f), "x11.across" to listOf(0.21f, 0.4f, 0.87f),
        )

        /**
         * What an app of [toolkit]'s speed on display [from] is times on [to] (down or [across]),
         * where that holds for the toolkit: Qt's displays differ by a steady factor (its layouts
         * on Xwayland 0.9 to 0.94 times Wayland's, on X11 0.38 to 0.47 times), so its starts give
         * it. Null for the others: Gecko's differ by direction (Xwayland 3.1 times Wayland down,
         * 0.45 across), GTK 4 follows another rule on Wayland's steps.
         */
        fun displayFactor(toolkit: Toolkit?, from: String, to: String, across: Boolean): Float? {
            if (toolkit != QT || from == to) return null
            val a = start(QT, from, across) ?: return null
            val b = start(QT, to, across) ?: return null
            return b / a
        }

        /** The displays an app's speeds are kept for, apart ([ScrollFile]). */
        val DISPLAYS = listOf("wayland", "xwayland", "x11")

        /**
         * The lines (in the app's own pixels, [ScrollSpeed.setup]) of the frame [STARTS] and
         * [QT_LAYOUTS] were measured in on [display], down or [across]: 540 by 1020 framebuffer
         * pixels, at the default Interface size (125%) on Wayland, where it applies.
         */
        fun startLines(display: String, across: Boolean): Int =
            ((if (across) START_COLUMNS else START_ROWS) / (if (display == "wayland") MEASURED_SCALE else 1f)).roundToInt()

        private const val START_ROWS = 1020
        private const val START_COLUMNS = 540
        private const val MEASURED_SCALE = 1.25f

        /**
         * Chromium's across is its down: each of its apps measured the same both ways. Qt's are
         * between its text views (a line a step) and its item views (more): either is within about
         * twice of them, which one drag corrects ([ScrollSpeed]). Flutter's are one app's, and its
         * across is its down: its engine turns a step into the same pixels both ways (measured
         * down only, verify across). Java, GTK 2, wxWidgets, EFL, FLTK, Tk and SDL aren't measured
         * yet: 1 everywhere until they are.
         */
        private val STARTS = listOf(JAVA, GTK2, WX, EFL, FLTK, TK, SDL).flatMap { toolkit ->
            DISPLAYS.flatMap { display -> listOf("${toolkit.key}.$display" to 1f, "${toolkit.key}.$display.across" to 1f) }
        }.toMap() + mapOf(
            "gecko.wayland" to 1f, "gecko.wayland.across" to 1f,
            "gecko.xwayland" to 3.1f, "gecko.xwayland.across" to 0.45f,
            "gecko.x11" to 1.15f, "gecko.x11.across" to 0.2f,
            "chromium.wayland" to 3f, "chromium.wayland.across" to 3f,
            "chromium.xwayland" to 2.65f, "chromium.xwayland.across" to 2.65f,
            "chromium.x11" to 1.15f, "chromium.x11.across" to 1.15f,
            "qt.wayland" to 1.4f, "qt.wayland.across" to 1.2f,
            "qt.xwayland" to 1.35f, "qt.xwayland.across" to 1f,
            "qt.x11" to 0.55f, "qt.x11.across" to 0.45f,
            "flutter.wayland" to 1.3f, "flutter.wayland.across" to 1.3f,
            "flutter.xwayland" to 1.3f, "flutter.xwayland.across" to 1.3f,
            "flutter.x11" to 0.55f, "flutter.x11.across" to 0.55f,
            "gtk4.wayland" to 0.6f, "gtk4.wayland.across" to 0.6f,
            "gtk4.xwayland" to 2.4f, "gtk4.xwayland.across" to 1.6f,
            "gtk4.x11" to 0.95f, "gtk4.x11.across" to 0.65f,
            "gtk3.wayland" to 2.25f, "gtk3.wayland.across" to 1.5f,
            "gtk3.xwayland" to 2.35f, "gtk3.xwayland.across" to 1.6f,
            "gtk3.x11" to 0.95f, "gtk3.x11.across" to 0.65f,
        )

        /** Chromium's helper processes (renderers, the zygote, the GPU process) are started with it. */
        const val CHROMIUM_PROCESS = "--type="
        private const val GECKO_LIB = "libxul.so"
        private const val CEF_LIB = "libcef.so"
        private val QT_WEB_ENGINE = arrayOf("libQt6WebEngineCore.so", "libQt5WebEngineCore.so")
        private val QT_GUI = arrayOf("libQt6Gui.so", "libQt5Gui.so")
        private const val FLUTTER_LIB = "libflutter_linux_gtk.so"
        private const val GTK4_LIB = "libgtk-4.so"
        private const val GTK3_LIB = "libgtk-3.so"
        private const val GTK2_LIB = "libgtk-x11-2.0.so"
        /** AWT's X11 half, which only a Java app with windows loads. */
        private const val JAVA_LIB = "libawt_xawt.so"
        /** wxWidgets' GTK ports (`libwx_gtk3u_core-3.2.so`); on Qt it is a Qt app. */
        private const val WX_LIB = "libwx_gtk"
        private const val EFL_LIB = "libelementary.so"
        private const val FLTK_LIB = "libfltk.so"
        /** Tk 8 (`libtk8.6.so`), Tk 9 (`libtcl9tk9.0.so`). */
        private val TK_LIBS = arrayOf("libtk8.", "libtcl9tk")
        /** SDL 1.2, 2 and 3 (`libSDL-1.2.so`, `libSDL2-2.0.so`, `libSDL3.so`). */
        private const val SDL_LIB = "libSDL"
        private val MARKERS = listOf(
            GECKO_LIB, *QT_WEB_ENGINE, CHROMIUM_PROCESS, CEF_LIB, *QT_GUI, JAVA_LIB, FLUTTER_LIB, WX_LIB, EFL_LIB, FLTK_LIB,
            *TK_LIBS, GTK4_LIB, GTK3_LIB, GTK2_LIB, SDL_LIB,
        )
    }
}

/**
 * FLTK linked into an executable (`libfltk.a`, as most of its apps ship): its preferences' vendor
 * name, which every FLTK build holds, in the file. Executables past [MAX_SIZE] aren't read.
 */
object FltkInside {
    fun found(file: File): Boolean = runCatching { file.length() in 1..MAX_SIZE && file.inputStream().use(::found) }.getOrDefault(false)

    fun found(input: java.io.InputStream): Boolean {
        val buffer = ByteArray(CHUNK + MARKER.size)
        var kept = 0
        while (true) {
            val read = input.read(buffer, kept, CHUNK)
            if (read <= 0) return false
            val end = kept + read
            if (indexOf(buffer, end) >= 0) return true
            kept = minOf(end, MARKER.size - 1)
            System.arraycopy(buffer, end - kept, buffer, 0, kept)
        }
    }

    private fun indexOf(bytes: ByteArray, end: Int): Int {
        val first = MARKER[0]
        var i = 0
        while (i <= end - MARKER.size) {
            if (bytes[i] == first) {
                var j = 1
                while (j < MARKER.size && bytes[i + j] == MARKER[j]) j++
                if (j == MARKER.size) return i
            }
            i++
        }
        return -1
    }

    private val MARKER = "fltk.org".toByteArray()
    private const val CHUNK = 64 * 1024
    const val MAX_SIZE = 32L * 1024 * 1024
}

/** A shared library's own name (its ELF `DT_SONAME`), or what a file without one needs, read from a 64-bit little-endian file. */
object ElfName {
    /**
     * A 64-bit little-endian ELF file's [soname]: null for an executable or a library without one,
     * which then has the libraries it [needs] (`DT_NEEDED`) read: a library without a soname (as Tk
     * builds) is known only by the name another file needs it by.
     */
    data class Elf(val soname: String?, val needs: List<String> = emptyList())

    fun soname(file: File): String? = read(file)?.soname

    fun soname(f: RandomAccessFile): String? = read(f)?.soname

    /** Null: not a 64-bit little-endian ELF file, or unreadable. */
    fun read(file: File): Elf? = runCatching { RandomAccessFile(file, "r").use(::read) }.getOrNull()

    fun read(f: RandomAccessFile): Elf? {
        val header = ByteArray(64)
        if (f.length() < 64) return null
        f.readFully(header)
        val h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        if (h.getInt(0) != 0x464c457f || header[4] != CLASS_64 || header[5] != DATA_LSB) return null
        return names(f, h) ?: Elf(null)
    }

    private fun names(f: RandomAccessFile, h: ByteBuffer): Elf? {
        val phoff = h.getLong(0x20)
        val phentsize = h.getShort(0x36).toInt() and 0xffff
        val phnum = h.getShort(0x38).toInt() and 0xffff
        if (phentsize < PHDR_SIZE || phnum == 0 || phnum > MAX_HEADERS) return null
        val phdrs = ByteBuffer.wrap(read(f, phoff, phentsize * phnum) ?: return null).order(ByteOrder.LITTLE_ENDIAN)
        // The loaded segments ([vaddr, filesz, offset]), to find file places of addresses; the dynamic section.
        val loads = mutableListOf<LongArray>()
        var dynamicOffset = -1L
        var dynamicSize = 0L
        for (i in 0 until phnum) {
            val at = i * phentsize
            when (phdrs.getInt(at)) {
                PT_LOAD -> loads += longArrayOf(phdrs.getLong(at + 16), phdrs.getLong(at + 32), phdrs.getLong(at + 8))
                PT_DYNAMIC -> {
                    dynamicOffset = phdrs.getLong(at + 8)
                    dynamicSize = phdrs.getLong(at + 32)
                }
            }
        }
        if (dynamicOffset < 0 || dynamicSize <= 0 || dynamicSize > MAX_DYNAMIC) return null
        val dynamic = ByteBuffer.wrap(read(f, dynamicOffset, dynamicSize.toInt()) ?: return null).order(ByteOrder.LITTLE_ENDIAN)
        var strtab = -1L
        var soname = -1L
        val needed = mutableListOf<Long>()
        var at = 0
        while (at + 16 <= dynamic.capacity()) {
            val tag = dynamic.getLong(at)
            val value = dynamic.getLong(at + 8)
            if (tag == DT_NULL) break
            if (tag == DT_STRTAB) strtab = value
            if (tag == DT_SONAME) soname = value
            if (tag == DT_NEEDED && needed.size < MAX_NEEDED) needed += value
            at += 16
        }
        if (strtab < 0) return null
        val load = loads.firstOrNull { strtab >= it[0] && strtab < it[0] + it[1] } ?: return null
        fun string(at: Long): String? {
            val bytes = read(f, strtab - load[0] + load[2] + at, MAX_NAME) ?: return null
            val end = bytes.indexOf(0.toByte()).takeIf { it > 0 } ?: return null
            return String(bytes, 0, end, Charsets.US_ASCII)
        }
        if (soname >= 0) return Elf(string(soname) ?: return null)
        return Elf(null, needed.mapNotNull(::string))
    }

    /** [length] bytes at [offset], fewer at the file's end; null past it. */
    private fun read(f: RandomAccessFile, offset: Long, length: Int): ByteArray? {
        if (offset < 0 || offset >= f.length()) return null
        val count = minOf(length.toLong(), f.length() - offset).toInt()
        val bytes = ByteArray(count)
        f.seek(offset)
        f.readFully(bytes)
        return bytes
    }

    private const val CLASS_64: Byte = 2
    private const val DATA_LSB: Byte = 1
    private const val PHDR_SIZE = 56
    private const val PT_LOAD = 1
    private const val PT_DYNAMIC = 2
    private const val DT_NULL = 0L
    private const val DT_STRTAB = 5L
    private const val DT_SONAME = 14L
    private const val DT_NEEDED = 1L
    private const val MAX_NEEDED = 64
    private const val MAX_HEADERS = 128
    private const val MAX_DYNAMIC = 64 * 1024L
    private const val MAX_NAME = 256
}
