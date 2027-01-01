package com.garathon.flatdroid.viewer.protocol

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.garathon.flatdroid.util.PipeOutputStream
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.viewer.clipboard.ImageTypes
import com.garathon.flatdroid.viewer.input.Keysyms
import com.garathon.flatdroid.viewer.input.TextField
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Wayland's wire format: messages of an object, an opcode and arguments, in the machine's byte
 * order, padded to 4 bytes.
 */
object WaylandWire {
    private val ORDER: ByteOrder = ByteOrder.nativeOrder()

    /** One message; arguments are [Int]s (ids, numbers) or [String]s. */
    fun message(target: Int, opcode: Int, vararg args: Any): ByteArray {
        val body = ByteArrayOutputStream()
        for (arg in args) {
            when (arg) {
                is Int -> body.write(int(arg))
                is String -> {
                    val bytes = arg.toByteArray()
                    body.write(int(bytes.size + 1))
                    body.write(bytes)
                    repeat(4 - bytes.size % 4) { body.write(0) } // its NUL, then padding
                }
                else -> throw IllegalArgumentException("not a Wayland argument: $arg")
            }
        }
        return int(target) + int((8 + body.size()) shl 16 or opcode) + body.toByteArray()
    }

    private fun int(value: Int) = ByteBuffer.allocate(4).order(ORDER).putInt(value).array()

    /**
     * A virtual keyboard's keys. A US keyboard's keysyms are on their own keys (Linux's key codes,
     * with Shift's level), so apps that go by the key rather than the character get the right one:
     * shortcuts matched by key (Electron apps' Ctrl+Z), games that steer by key position. Any other
     * keysym is [add]ed on a free code, until those run out.
     */
    class Keymap {
        private val extras = ArrayList<Int>()

        /** [keysym]'s key code (Wayland's, Linux's) and level (1: with Shift), or null without one yet. */
        fun key(keysym: Int): Pair<Int, Int>? =
            US[keysym] ?: extras.indexOf(keysym).takeIf { it >= 0 }?.let { FREE_CODES[it] to 0 }

        /**
         * Shift, in [held], is left out for [keysym]: a character the user's keyboard has on Shift and
         * this one without (a German "/"). Not with Ctrl, Alt or Super: that is a shortcut.
         */
        fun withoutShift(keysym: Int, held: Set<Int>): Boolean {
            val (code, level) = key(keysym) ?: return false
            return level == 0 && held.isNotEmpty() && held.all { it in MODIFIERS.getValue("Shift") } && US_KEYS.any { it.first == code && it.second.size == 2 }
        }

        /** Puts [keysym] on a free code; with none left the others added before are dropped. */
        fun add(keysym: Int) {
            if (extras.size >= FREE_CODES.size) extras.clear()
            extras += keysym
        }

        /** The keymap in XKB's text, each key named by its code; modifier keys set their modifier. */
        fun text(): String {
            val keys = US_KEYS.map { (code, levels) -> code to levels } + extras.mapIndexed { i, keysym -> FREE_CODES[i] to listOf(keysym) }
            val codes = keys.joinToString("") { (code, _) -> "<K$code> = ${code + 8}; " }
            // TWO_LEVEL, not the alphabetic type Caps Lock would turn: Android already applied it.
            val symbols = keys.joinToString("") { (code, levels) ->
                val type = if (levels.size == 2) "type = \"TWO_LEVEL\", " else ""
                "key <K$code> { $type[ ${levels.joinToString(", ") { "0x" + it.toString(16) }} ] }; "
            }
            val modifiers = MODIFIERS.entries.joinToString("") { (modifier, keysyms) ->
                val on = keys.filter { (_, levels) -> levels[0] in keysyms }.joinToString(", ") { "<K${it.first}>" }
                if (on.isEmpty()) "" else "modifier_map $modifier { $on }; "
            }
            return "xkb_keymap {\n" +
                "xkb_keycodes \"flatdroid\" { minimum = 8; maximum = 255; $codes};\n" +
                "xkb_types \"flatdroid\" { include \"complete\" };\n" +
                "xkb_compatibility \"flatdroid\" { include \"complete\" };\n" +
                "xkb_symbols \"flatdroid\" { $symbols$modifiers};\n" +
                "};\n"
        }
    }

    /** The modifier keys' keysyms: Shift, Control, Alt (and Meta), Super. */
    val MODIFIERS = mapOf(
        "Shift" to setOf(0xffe1, 0xffe2), "Control" to setOf(0xffe3, 0xffe4),
        "Mod1" to setOf(0xffe9, 0xffea, 0xffe7, 0xffe8), "Mod4" to setOf(0xffeb, 0xffec),
    )

    /** A US keyboard: Linux's key code, and the keysyms without and with Shift. */
    private val US_KEYS: List<Pair<Int, List<Int>>> = buildList {
        fun row(firstCode: Int, plain: String, shifted: String) =
            plain.forEachIndexed { i, c -> add(firstCode + i to listOf(c.code, shifted[i].code)) }
        row(2, "1234567890-=", "!@#$%^&*()_+")
        row(16, "qwertyuiop[]", "QWERTYUIOP{}")
        row(30, "asdfghjkl;'`", "ASDFGHJKL:\"~")
        row(43, "\\zxcvbnm,./", "|ZXCVBNM<>?")
        add(57 to listOf(0x20))
        for ((code, keysym) in listOf(
            1 to 0xff1b, 14 to 0xff08, 15 to 0xff09, 28 to 0xff0d, // Escape, BackSpace, Tab, Return
            29 to 0xffe3, 42 to 0xffe1, 54 to 0xffe2, 56 to 0xffe9, // Control_L, Shift_L, Shift_R, Alt_L
            97 to 0xffe4, 100 to 0xffea, 125 to 0xffeb, 126 to 0xffec, // Control_R, Alt_R, Super_L, Super_R
            102 to 0xff50, 103 to 0xff52, 104 to 0xff55, 105 to 0xff51, // Home, Up, Prior, Left
            106 to 0xff53, 107 to 0xff57, 108 to 0xff54, 109 to 0xff56, // Right, End, Down, Next
            110 to 0xff63, 111 to 0xffff, 99 to 0xff61, 119 to 0xff13, 127 to 0xff67, // Insert, Delete, Print, Pause, Menu
        )) add(code to listOf(keysym))
        for (i in 0 until 10) add(59 + i to listOf(0xffbe + i)) // F1 to F10
        add(87 to listOf(0xffc8)) // F11
        add(88 to listOf(0xffc9)) // F12
    }

    /** Each US keysym's key code and level. */
    private val US: Map<Int, Pair<Int, Int>> = buildMap {
        for ((code, levels) in US_KEYS) levels.forEachIndexed { level, keysym -> put(keysym, code to level) }
    }

    /**
     * Codes no US key has, for other keysyms: F13 to F24 and the few codes Linux leaves unused first,
     * then keys with an action of their own (Undo, Copy, Paste, media, power, the keypad). An app that
     * goes by the key code instead of the keysym could take a character on one of those for that key.
     */
    private val FREE_CODES: List<Int> = run {
        val taken = US_KEYS.map { it.first }.toSet()
        ((183..194) + (195..199) + 84 + (120..182) + (1..247)).distinct().filter { it !in taken }
    }

    /** How many of [bytes] are whole UTF-8 characters: a sequence cut off at the end is left out. */
    fun wholeUtf8(bytes: ByteArray): Int {
        var start = bytes.size
        // Back over at most three continuation bytes to the last sequence's lead byte.
        while (start > 0 && bytes.size - start < 3 && bytes[start - 1].toInt() and 0xc0 == 0x80) start--
        if (start == 0) return bytes.size
        val lead = bytes[start - 1].toInt() and 0xff
        val length = when {
            lead < 0x80 -> 1
            lead >= 0xf0 -> 4
            lead >= 0xe0 -> 3
            lead >= 0xc0 -> 2
            else -> return bytes.size // continuation bytes only: not UTF-8 to fix
        }
        return if (bytes.size - (start - 1) < length) start - 1 else bytes.size
    }

    /** A received message: its [body] holds the arguments. */
    class Event(val target: Int, val opcode: Int, val body: ByteBuffer) {
        fun int(): Int = body.getInt()

        fun string(): String {
            val length = body.getInt()
            if (length == 0) return ""
            if (length < 0 || length > body.remaining()) throw IOException("bad Wayland string")
            val bytes = ByteArray(length - 1).also(body::get)
            body.position(body.position() + 1 + (4 - length % 4) % 4)
            return String(bytes)
        }

        /** An array argument, as its 32-bit values. */
        fun ints(): List<Int> {
            val length = body.getInt()
            if (length < 0 || length > body.remaining() || length % 4 != 0) throw IOException("bad Wayland array")
            return List(length / 4) { body.getInt() }
        }
    }

    /** The whole messages at the start of [data]'s first [length] bytes, and how many bytes they took. */
    fun parse(data: ByteArray, length: Int): Pair<List<Event>, Int> {
        val events = mutableListOf<Event>()
        val buffer = ByteBuffer.wrap(data, 0, length).order(ORDER)
        var at = 0
        while (length - at >= 8) {
            val target = buffer.getInt(at)
            val word = buffer.getInt(at + 4)
            val size = word ushr 16
            if (size < 8) throw IOException("bad Wayland message")
            if (length - at < size) break
            events += Event(target, word and 0xffff, ByteBuffer.wrap(data.copyOfRange(at + 8, at + size)).order(ORDER))
            at += size
        }
        return events to at
    }
}

/** Images on the clipboard for [WaylandClient]: where an app's copies are kept and Android's images come from. */
interface ImageClipboard {
    /** A new file to write an app's copied image to. */
    fun newCopy(): File
    /** An app's copied image of [type] was written to [file]: whole, or cut at the limit ([complete] false). On the reading thread. */
    fun copied(file: File, type: String, complete: Boolean)
    /** Android's image as [type], written to [fd] (closed by the caller). On a paste's thread. */
    fun paste(type: String, fd: FileDescriptor)
}

/**
 * Flatdroid's own client of the session's compositor, for everything but the frames ([WaylandFrames]).
 * All of this runs on [sender], so nothing here is shared between threads; the reading thread only
 * reads and waits for its events to be handled, which also keeps a flood of them from piling up.
 * What comes from the compositor isn't trusted (the socket's directory is the app's to change too):
 * a message that makes no sense ends this connection, and nothing else.
 *
 * - **Android's text, read only when an app pastes:** [text] set, a client of the data-control
 *   protocol owns the clipboard ([offer]) and is told when an app asks for it, whether by a key or
 *   from its own menu. [text] gives the text when asked, on a thread of its own; null for none. The
 *   app's own copies are read from the clipboard's offer ([onCopied]).
 * - **Images both ways** ([images], with [text]): Android's image is offered in the types [offer]
 *   is given and goes to the app when it pastes; an app's copy with no text is read in the first of
 *   [ImageTypes.ALL] it offers, at most [ImageTypes.MAX_BYTES].
 * - **The output's mode and refresh:** [outputResized] sets the output's size with [refresh] (mHz),
 *   or the compositor's own refresh without one. While nobody looks ([hidden]) it is 1 Hz: apps that
 *   draw when the compositor asks then draw about once a second.
 * - **Keys and the pointer:** [key] presses keys on a virtual keyboard of its own
 *   ([WaylandWire.Keymap]: a US keyboard, and what else has been typed so far); [pointer] and
 *   [pointerBy] move a virtual pointer.
 * - **Touch scrolling in small steps:** RFB has only wheel notches. [scroll] moves a virtual pointer of
 *   its own and scrolls as a touchpad does (axis source finger), in steps of [SCROLL_STEP] of the
 *   app's pixels, [scrollEnd] when the scroll stops. What a step does is up to the app (GTK 4 moves
 *   about twice its pixels, a terminal by the line); the viewer starts from [stepPixels] and learns each app's own.
 * - **Android's keyboard as the session's input method** ([onTextField]): the compositor tells which
 *   text field an app has focused and the text around its cursor (`zwp_input_method_v2`), and
 *   [editText] composes, commits and deletes text there, as a desktop input method does. Only apps
 *   that take an input method (text-input) say so; for the others the keyboard presses keys.
 * - **How many windows are open:** the compositor's list of toplevels (`ext_foreign_toplevel_list_v1`)
 *   is followed, and [onWindows] gets the count once the windows already there were listed, then at
 *   each change. Windows are counted, not seen: one minimised or off screen counts.
 * - **An X11 app's windows as Openbox places them** ([maximizeNewWindows]: the app runs on
 *   Xwayland): the compositor's rule maximises every normal window, and leaves dialogs and splash
 *   screens alone. It takes a child window that says it is normal for a main one, so one with a
 *   parent that opens later (not one already open when this client connects) is made small again
 *   through the compositor's window management (`zwlr_foreign_toplevel_manager_v1`). When a window
 *   closes and leaves none active, the last active one is activated ([refocus]).
 * - **Windows minimised while nobody looks** ([hidden]): through the same window management, every
 *   window not minimised already is, also one that opens meanwhile, and only those are restored when
 *   the viewer is back, the one that was active activated again. Apps that hear of it stop drawing
 *   (Firefox's pages saw themselves hidden and drew nothing, about a fifth less CPU for a busy page);
 *   Chromium's don't: they take only xdg-shell's `suspended` for hidden, which the compositor doesn't
 *   send for a minimised window.
 */
class WaylandClient(
    private val socketPath: String,
    private val text: (() -> String?)?,
    private val refresh: Int?,
    private val keymapDir: File,
    private val onWindows: ((Int) -> Unit)? = null,
    /** The text an app copied, read from the clipboard's offer (on a thread of its own). Null to leave copies alone. */
    private val onCopied: ((String) -> Unit)? = null,
    /** An X11 app on Xwayland: its child windows that say they are normal aren't left maximised. */
    private val maximizeNewWindows: Boolean = false,
    /** Images on the clipboard, both ways (with [text] only). Null for text only. */
    private val images: ImageClipboard? = null,
    /** The focused text field changed, or null: none (on this client's thread). Null to leave text fields alone. */
    private val onTextField: ((TextField?) -> Unit)? = null,
) {
    private val socket = LocalSocket()
    private val sender: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    /**
     * Reads the app's copies ([onCopied]), one at a time: a thread only while there is one to read,
     * ended 10 s after the last.
     */
    private val copyReader = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue()) { Thread(it, "wayland-copy").apply { isDaemon = true } }
    /** Raised by each copy and by [close]: a read still going for an older one stops. */
    private val copies = AtomicInteger()
    @Volatile private var closed = false
    /** A virtual keyboard can be had. */
    @Volatile var canType = false
        private set
    /** A virtual pointer can be had ([scroll]). */
    @Volatile var canScroll = false
        private set
    /** The app's focused text field as last told to [onTextField]. */
    @Volatile var focusedField: TextField? = null
        private set
    private val pastes = AtomicInteger()

    // All on the sender's thread.
    private var nextId = FIRST_ID
    private var syncCallback = 0
    private var seatName = 0
    private var clipboardName = 0
    private var clipboardInterface = ""
    private var outputName = 0
    private var keyboardName = 0
    private var seat = 0
    private var clipboard = 0
    private var device = 0
    private var source = 0
    /** The image types [source] offers; null when it offers text. */
    private var sourceImages: List<String>? = null
    /** Every source made: the compositor's messages about an old one may still be on their way. */
    private val sources = HashSet<Int>()
    /** Offers the compositor made for the clipboard's content, with their types: read only for [onCopied]. */
    private val offers = LinkedHashMap<Int, MutableSet<String>>()
    private val fds = ArrayDeque<FileDescriptor>()
    /** [offer] came before the connection was ready, with these image types (null: text). */
    private var pending = false
    private var pendingImages: List<String>? = null

    private var output = 0
    private var head = 0
    private var serial = 0
    /** The configuration being applied. */
    private var configuration = 0
    /** The size to keep at [rate], until that has been applied. */
    private var wanted: Pair<Int, Int>? = null
    /** [refresh], or [HIDDEN_REFRESH] while hidden. */
    private var rate = refresh
    private var attempts = 0

    private var keyboards = 0
    private var keyboard = 0
    private var pointerName = 0
    private var pointers = 0
    private var pointer = 0
    /** RFB's buttons mask last sent through [pointer]. */
    private var pointerButtons = 0
    /** The output's scale (Interface size), from its head. */
    @Volatile private var outputScale = 1f
    private val keymap = WaylandWire.Keymap()
    /** The modifier keys held: the compositor keeps no state for a virtual keyboard, the client sends it. */
    private val held = HashSet<Int>()

    private var toplevelsName = 0
    private var toplevels = 0
    private var toplevelsSync = 0
    /** The compositor's handles of the windows now open. */
    private val windows = HashSet<Int>()
    /** The windows that were there at the start have been listed: [onWindows] now follows every change. */
    private var windowsKnown = false

    private var managerName = 0
    private var managerVersion = 0
    private var manager = 0
    private var managerSync = 0
    /** The windows open when the manager was bound have been listed: later ones are new. */
    private var managerListed = false
    /** The compositor's handles of the windows now open, in the order they opened, and what it said of each. */
    private val handles = LinkedHashMap<Int, Handle>()

    private var inputMethodName = 0
    private var inputMethod = 0
    /** How many of the input method's `done` events came: each commit names it. */
    private var methodDone = 0
    /** How many times a field was focused: an edit is sent again only to its own field. */
    private var methodActivations = 0
    /** The keyboard's edit sent last, until the compositor tells it read it ([confirm]), and the input held since. */
    private var unconfirmed: Edit? = null
    private val heldInput = ArrayDeque<Held>()
    /** Held input is let go after a gap ([release]): new input waits behind it. */
    private var pausing = false
    /** Where [send] puts messages to go in one write ([sendEdit]), when not null. */
    private var batch: ByteArrayOutputStream? = null
    /** The input method's state as sent since its last `done` (applied at the next). */
    private var methodActive = false
    private var fieldText = ""
    /** The app told the text around the cursor since the field was focused (some never do). */
    private var fieldTextKnown = false
    private var fieldCursor = 0
    private var fieldAnchor = 0
    private var fieldHint = 0
    private var fieldPurpose = 0
    private var fieldCause = CAUSE_INPUT_METHOD

    private class Handle(val new: Boolean) {
        var parent = 0
        var maximized = false
        var fullscreen = false
        var placed = false
        var minimized = false
        var activated = false
        /** Minimised here while the viewer is hidden: restored when it is back. */
        var hiddenHere = false
        /** Was the active window when the viewer was hidden: activated again when it is back. */
        var wasActive = false
        /** When it last became the active window, by [activations]. */
        var activation = 0
    }

    /** How many times a window became the active one. */
    private var activations = 0

    /** The viewer is hidden ([hidden]): windows are kept minimised. This client's thread. */
    private var viewerHidden = false

    fun start() {
        Thread({ run() }, "wayland-client").apply { isDaemon = true }.start()
    }

    /**
     * Android has new text, or an image in [imageTypes] (of [ImageTypes.ALL]): this client now owns
     * the clipboard. Nothing is read until an app pastes. An image without [images] isn't offered.
     */
    fun offer(imageTypes: List<String>? = null) = post {
        if (text == null) return@post
        val offered = imageTypes?.filter { it in ImageTypes.ALL }
        if (offered != null && (images == null || offered.isEmpty())) return@post
        if (device == 0) {
            pending = true
            pendingImages = offered
            return@post
        }
        if (source != 0) send(WaylandWire.message(source, SOURCE_DESTROY))
        source = id()
        sources += source
        sourceImages = offered
        send(WaylandWire.message(clipboard, MANAGER_CREATE_SOURCE, source))
        (offered ?: MIME_TYPES).forEach { send(WaylandWire.message(source, SOURCE_OFFER, it)) }
        if (onCopied != null) send(WaylandWire.message(source, SOURCE_OFFER, OWN_TYPE))
        send(WaylandWire.message(device, DEVICE_SET_SELECTION, source))
    }

    /** The output is now [width]×[height]: back to [rate]. */
    fun outputResized(width: Int, height: Int) = post {
        // This is the resize itself, also with no refresh to keep.
        wanted = width to height
        attempts = 0
        applyMode()
    }

    /** The viewer was [hidden] or shown again, the output being [width]×[height]. */
    fun hidden(hidden: Boolean, width: Int, height: Int) = post {
        val refresh = refresh ?: return@post
        rate = if (hidden) HIDDEN_REFRESH else refresh
        wanted = width to height
        attempts = 0
        applyMode()
        if (hidden == viewerHidden) return@post
        viewerHidden = hidden
        if (manager == 0) return@post
        if (hidden) {
            var count = 0
            for ((id, handle) in handles) {
                handle.wasActive = handle.activated
                if (minimize(id, handle)) count++
            }
            DebugLog.i { "Wayland client: $count windows minimised" }
        } else {
            var count = 0
            var active = 0
            var lastMain = 0
            for ((id, handle) in handles) {
                if (!handle.hiddenHere) continue
                handle.hiddenHere = false
                send(WaylandWire.message(id, HANDLE_UNSET_MINIMIZED))
                count++
                if (handle.wasActive) active = id
                if (handle.parent == 0) lastMain = id
            }
            // The window that was active, else (it closed meanwhile) the last main window restored.
            val front = if (active != 0) active else lastMain
            if (front != 0) send(WaylandWire.message(front, HANDLE_ACTIVATE, seat))
            for (handle in handles.values) handle.wasActive = false
            DebugLog.i { "Wayland client: $count windows restored" }
        }
    }

    /** Minimises a window not minimised already, to be restored when the viewer is back; whether it did. */
    private fun minimize(id: Int, handle: Handle): Boolean {
        if (handle.minimized || handle.hiddenHere) return false
        handle.hiddenHere = true
        send(WaylandWire.message(id, HANDLE_SET_MINIMIZED))
        return true
    }

    /** [key] got a Backspace, and no other key since. */
    private var afterBackspace = false
    /** When Backspace last went out ([press]); the sender's thread. */
    private var backspaceSent = 0L

    /**
     * [keysym] is pressed or released on the virtual keyboard. Another key waits until
     * [BACKSPACE_GAP_MS] after a Backspace: an app that runs Backspace as a command does so once it has nothing
     * else to read, so letters sent along with it were typed first and then deleted. Always from the same thread.
     * [asTyped] as in [Display.key].
     */
    fun key(down: Boolean, keysym: Int, asTyped: Boolean = false) {
        if (keysym == Keysyms.BACKSPACE) afterBackspace = true
        else if (down && afterBackspace) {
            afterBackspace = false
            input(key = true) {
                val left = backspaceSent + BACKSPACE_GAP_MS - SystemClock.uptimeMillis()
                if (left > 0) pause(left)
            }
        }
        press(down, keysym, asTyped)
    }

    private fun press(down: Boolean, keysym: Int, asTyped: Boolean) = input(key = true) {
        if (keysym == Keysyms.BACKSPACE) backspaceSent = SystemClock.uptimeMillis()
        if (keyboards == 0 || (!down && keymap.key(keysym) == null)) return@input
        ensureKeyboard()
        val (code, level) = keymap.key(keysym) ?: run {
            keymap.add(keysym)
            sendKeymap()
            keymap.key(keysym) ?: return@input
        }
        // A character on Shift's level typed without Shift (a soft keyboard's capital): Shift for this press alone.
        val shift = down && level == 1 && held.none { it in SHIFTS }
        // The other way round: no Shift for this press.
        val bare = down && asTyped && keymap.withoutShift(keysym, held)
        if (shift) sendModifiers(MODIFIER_MASKS.getValue("Shift"))
        if (bare) send(WaylandWire.message(keyboard, KEYBOARD_MODIFIERS, 0, 0, 0, 0))
        send(WaylandWire.message(keyboard, KEYBOARD_KEY, SystemClock.uptimeMillis().toInt(), code, if (down) 1 else 0))
        if (shift || bare) sendModifiers()
        if (WaylandWire.MODIFIERS.values.any { keysym in it }) {
            if (down) held += keysym else held -= keysym
            sendModifiers()
        }
    }

    private fun ensureKeyboard() {
        if (keyboard != 0) return
        keyboard = id()
        send(WaylandWire.message(keyboards, KEYBOARDS_CREATE, seat, keyboard))
        sendKeymap()
    }

    /** The modifiers [held] and [extra], as XKB's real modifier mask (Shift 1, Control 4, Mod1 8, Mod4 64). */
    private fun sendModifiers(extra: Int = 0) {
        var mask = extra
        for ((modifier, keys) in WaylandWire.MODIFIERS) if (held.any { it in keys }) mask = mask or (MODIFIER_MASKS[modifier] ?: 0)
        send(WaylandWire.message(keyboard, KEYBOARD_MODIFIERS, mask, 0, 0, 0))
    }

    /**
     * What a step typically moves, in framebuffer pixels: where a drag starts until the viewer has
     * learnt the app's own (measured: GTK 4 about 2.5 times the step's pixels, Gecko 4, Qt 4.4,
     * GTK 3 about 7 in a 1000 pixel tall window, growing with the window).
     */
    val stepPixels: Float get() = SCROLL_STEP * outputScale * TYPICAL_STEP_FACTOR

    /** The output's scale (the app's Interface size): framebuffer pixels per pixel of the app's. */
    val scale: Float get() = outputScale

    /**
     * Scrolls [down] and [right] steps (positive: the content moves up and left), at ([x], [y]) of a
     * [width]×[height] framebuffer.
     */
    fun scroll(x: Int, y: Int, width: Int, height: Int, down: Int, right: Int) = pointerInput {
        if (pointers == 0) return@pointerInput
        ensurePointer()
        val time = SystemClock.uptimeMillis().toInt()
        // Every time: the pointer may have moved since (a tap elsewhere), and the scroll goes where it is.
        send(WaylandWire.message(pointer, POINTER_MOTION_ABSOLUTE, time, x, y, width, height))
        send(WaylandWire.message(pointer, POINTER_AXIS_SOURCE, AXIS_SOURCE_FINGER))
        if (down != 0) send(WaylandWire.message(pointer, POINTER_AXIS, time, AXIS_VERTICAL, fixed(down * SCROLL_STEP)))
        if (right != 0) send(WaylandWire.message(pointer, POINTER_AXIS, time, AXIS_HORIZONTAL, fixed(right * SCROLL_STEP)))
        send(WaylandWire.message(pointer, POINTER_FRAME))
    }

    /**
     * The pointer at ([x], [y]) of a [width]×[height] output with RFB's [buttons] mask held (bits 0
     * to 2 the left, middle and right buttons, 3 to 6 a wheel notch up, down, left, right).
     */
    fun pointer(buttons: Int, x: Int, y: Int, width: Int, height: Int) = pointerInput {
        if (pointers == 0 || width <= 0 || height <= 0) return@pointerInput
        ensurePointer()
        val time = SystemClock.uptimeMillis().toInt()
        send(WaylandWire.message(pointer, POINTER_MOTION_ABSOLUTE, time, x.coerceIn(0, width - 1), y.coerceIn(0, height - 1), width, height))
        buttonsChanged(buttons, time)
    }

    /**
     * The pointer moved by ([dx], [dy]) with RFB's [buttons] mask held. Relative, unlike [pointer]: an app holding the pointer locked (a game steering the
     * view, X11 games through Xwayland) gets only relative motion; the compositor drops an absolute
     * move then, and sends no relative motion for one.
     */
    fun pointerBy(buttons: Int, dx: Int, dy: Int) = pointerInput {
        if (pointers == 0) return@pointerInput
        ensurePointer()
        val time = SystemClock.uptimeMillis().toInt()
        if (dx != 0 || dy != 0) send(WaylandWire.message(pointer, POINTER_MOTION, time, fixed(dx.toFloat()), fixed(dy.toFloat())))
        buttonsChanged(buttons, time)
    }

    /**
     * The buttons of RFB's [buttons] mask that changed since the last, and a wheel notch for each
     * wheel bit newly set, then the pointer's frame. A notch is a discrete step, as wayvnc sends
     * it: without one, apps take the distance as smooth scrolling (Xwayland makes 1.5 clicks of it).
     */
    private fun buttonsChanged(buttons: Int, time: Int) {
        val changed = buttons xor pointerButtons
        BUTTONS.forEachIndexed { bit, code ->
            if (changed and (1 shl bit) != 0) send(WaylandWire.message(pointer, POINTER_BUTTON, time, code, if (buttons and (1 shl bit) != 0) 1 else 0))
        }
        WHEEL.forEachIndexed { i, (axis, notch) ->
            val bit = 1 shl (BUTTONS.size + i)
            if (changed and buttons and bit != 0) {
                send(WaylandWire.message(pointer, POINTER_AXIS_SOURCE, AXIS_SOURCE_WHEEL))
                send(WaylandWire.message(pointer, POINTER_AXIS_DISCRETE, time, axis, fixed(notch), if (notch < 0) -1 else 1))
            }
        }
        send(WaylandWire.message(pointer, POINTER_FRAME))
        pointerButtons = buttons
    }

    /** [input] whose messages, up to the pointer's frame, go in one write: the compositor wakes once for them. */
    private fun pointerInput(action: () -> Unit) = input {
        val out = ByteArrayOutputStream()
        batch = out
        try {
            action()
        } finally {
            batch = null
        }
        if (out.size() > 0) socket.outputStream.write(out.toByteArray())
    }

    private fun ensurePointer() {
        if (pointer != 0) return
        pointer = id()
        send(WaylandWire.message(pointers, POINTERS_CREATE, seat, pointer))
    }

    /** The scroll stopped (the finger lifted without a fling, or the fling ended). */
    fun scrollEnd() = pointerInput {
        if (pointer == 0) return@pointerInput
        val time = SystemClock.uptimeMillis().toInt()
        send(WaylandWire.message(pointer, POINTER_AXIS_SOURCE, AXIS_SOURCE_FINGER))
        send(WaylandWire.message(pointer, POINTER_AXIS_STOP, time, AXIS_VERTICAL))
        send(WaylandWire.message(pointer, POINTER_AXIS_STOP, time, AXIS_HORIZONTAL))
        send(WaylandWire.message(pointer, POINTER_FRAME))
    }

    fun close() {
        closed = true
        post { while (true) closeFd(fds.poll() ?: break) }
        sender.shutdown()
        copies.incrementAndGet()
        copyReader.shutdown()
        runCatching { socket.shutdownInput() }
        runCatching { socket.shutdownOutput() }
        runCatching { socket.close() }
    }

    private fun run() {
        try {
            socket.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            post(::hello)
            val data = ByteArray(BUFFER)
            var length = 0
            val input = socket.inputStream
            while (!closed) {
                val got = input.read(data, length, data.size - length)
                if (got < 0) break
                val received = socket.ancillaryFileDescriptors
                length += got
                val (events, used) = WaylandWire.parse(data, length)
                System.arraycopy(data, used, data, 0, length - used)
                length -= used
                sender.submit {
                    received?.forEach(::keep)
                    events.forEach(::handle)
                }.get()
            }
        } catch (e: Exception) {
            if (!closed) DebugLog.w { "Wayland client: $e" }
        } finally {
            canType = false
            runCatching { socket.close() }
        }
    }

    /**
     * Input to the app, on the sender's thread: in order with the keyboard's edits, so it waits
     * while one isn't confirmed yet ([sendEdit]). A key or tap must not overtake text sent before it.
     */
    private fun input(key: Boolean = false, action: () -> Unit) = post {
        if (unconfirmed != null || pausing) heldInput.addLast(Held(key, action)) else action()
    }

    /** Sender's thread, unless closed; a failure only ends what it was doing. */
    private fun post(action: () -> Unit) {
        runCatching {
            sender.execute { runCatching(action).onFailure { if (!closed) DebugLog.w { "Wayland client: $it" } } }
        }
    }

    /** [post], in [ms]. */
    private fun later(ms: Long, action: () -> Unit) {
        runCatching {
            sender.schedule({ runCatching(action).onFailure { if (!closed) DebugLog.w { "Wayland client: $it" } } }, ms, TimeUnit.MILLISECONDS)
        }
    }

    private fun keep(fd: FileDescriptor) {
        if (fds.size < MAX_FDS) fds += fd
        else {
            closeFd(fd)
            throw IOException("too many descriptors")
        }
    }

    private fun closeFd(fd: FileDescriptor) {
        runCatching { Os.close(fd) }
    }

    private fun hello() {
        send(WaylandWire.message(DISPLAY, DISPLAY_GET_REGISTRY, REGISTRY))
        syncCallback = id()
        send(WaylandWire.message(DISPLAY, DISPLAY_SYNC, syncCallback))
    }

    private fun handle(event: WaylandWire.Event) {
        when {
            event.target == DISPLAY && event.opcode == DISPLAY_ERROR -> {
                val target = event.int()
                val code = event.int()
                DebugLog.w { "Wayland client: error $code on $target: ${event.string()}" }
            }
            event.target == REGISTRY && event.opcode == REGISTRY_GLOBAL -> {
                val name = event.int()
                val type = event.string()
                when {
                    type == "wl_seat" -> seatName = name
                    type == OUTPUT_MANAGER -> outputName = name
                    type == KEYBOARD_MANAGER -> keyboardName = name
                    type == POINTER_MANAGER -> pointerName = name
                    type == TOPLEVEL_LIST -> toplevelsName = name
                    type == INPUT_METHOD_MANAGER -> inputMethodName = name
                    type == TOPLEVEL_MANAGER -> {
                        managerName = name
                        managerVersion = event.int()
                    }
                    type in CLIPBOARD_MANAGERS && (clipboardName == 0 || type == CLIPBOARD_MANAGERS[0]) -> {
                        clipboardName = name
                        clipboardInterface = type
                    }
                }
            }
            event.target == unconfirmed?.check -> confirm()
            event.target == syncCallback -> bind()
            event.target == managerSync && managerSync != 0 -> {
                managerListed = true
                // Left so by a connection that ended while the viewer was hidden. One the app minimised itself comes back too.
                for ((id, handle) in handles) {
                    if (!handle.minimized || handle.hiddenHere) continue
                    if (viewerHidden) handle.hiddenHere = true else send(WaylandWire.message(id, HANDLE_UNSET_MINIMIZED))
                }
            }
            event.target == manager && manager != 0 && event.opcode == MANAGER_TOPLEVEL -> {
                val handle = event.int()
                if (handles.size >= MAX_WINDOWS) throw IOException("too many windows")
                handles[handle] = Handle(new = managerListed)
            }
            event.target in handles -> handleEvent(event)
            event.target == inputMethod && inputMethod != 0 -> inputMethodEvent(event)
            event.target == toplevelsSync && toplevelsSync != 0 -> {
                windowsKnown = true
                reportWindows()
            }
            event.target == toplevels && toplevels != 0 && event.opcode == TOPLEVEL_LIST_TOPLEVEL -> {
                val handle = event.int()
                if (windows.size < MAX_WINDOWS) windows += handle
                if (windowsKnown) reportWindows()
            }
            event.target in windows && event.opcode == TOPLEVEL_CLOSED -> {
                windows -= event.target
                send(WaylandWire.message(event.target, TOPLEVEL_DESTROY))
                if (windowsKnown) reportWindows()
            }
            event.target == device && event.opcode == DEVICE_DATA_OFFER -> {
                val offer = event.int()
                if (offers.size >= MAX_OFFERS) throw IOException("too many clipboard offers")
                offers[offer] = HashSet()
            }
            event.target in offers && event.opcode == OFFER_OFFER -> offers[event.target]?.let { types ->
                if (types.size < MAX_TYPES) types += event.string()
            }
            event.target == device && (event.opcode == DEVICE_SELECTION || event.opcode == DEVICE_PRIMARY_SELECTION) -> {
                val offer = event.int()
                // Only copies reach Android, not every selection (PRIMARY), and not Android's own text back.
                if (event.opcode == DEVICE_SELECTION) offers[offer]?.let { types -> if (OWN_TYPE !in types) copied(offer, types) }
                offers.keys.forEach { send(WaylandWire.message(it, OFFER_DESTROY)) }
                offers.clear()
            }
            event.target in sources && event.opcode == SOURCE_SEND -> paste(event.target, event.string())
            event.target == source && event.opcode == SOURCE_CANCELLED -> {
                // Replaced: something else was copied.
                send(WaylandWire.message(source, SOURCE_DESTROY))
                source = 0
                sourceImages = null
            }
            event.target == output && event.opcode == OUTPUT_HEAD -> if (head == 0) head = event.int()
            event.target == head && head != 0 && event.opcode == HEAD_SCALE -> outputScale = (event.int() / 256f).takeIf { it > 0f } ?: 1f
            event.target == output && event.opcode == OUTPUT_DONE -> {
                serial = event.int()
                applyMode()
            }
            event.target == configuration -> {
                send(WaylandWire.message(configuration, CONFIGURATION_DESTROY))
                configuration = 0
                // Cancelled: the output changed meanwhile, tried again on its new serial.
                if (event.opcode != CONFIGURATION_CANCELLED || ++attempts >= MAX_ATTEMPTS) wanted = null
                applyMode()
            }
        }
    }

    /**
     * An app copied [offer]: its text, in the first type it has of [COPY_TYPES], goes to [onCopied].
     * With no text, an image in the first of [ImageTypes.ALL] it has goes to [images].
     */
    private fun copied(offer: Int, types: Set<String>) {
        val deliver = onCopied ?: return
        val textType = COPY_TYPES.firstOrNull { it in types }
        val imageType = if (textType == null) images?.let { ImageTypes.copyType(types) } else null
        val type = textType ?: imageType ?: return
        val (read, write) = Os.pipe()
        try {
            socket.setFileDescriptorsForSend(arrayOf(write))
            send(WaylandWire.message(offer, OFFER_RECEIVE, type))
            socket.setFileDescriptorsForSend(null)
        } finally {
            closeFd(write)
        }
        // Read on [copyReader]: the app may be slow to write, and this thread has events to follow.
        val copy = copies.incrementAndGet()
        try {
            copyReader.execute { if (imageType != null) readImage(read, copy, imageType) else readCopy(read, copy, deliver) }
        } catch (_: RejectedExecutionException) {
            closeFd(read) // the connection is closing
        }
    }

    /** Reads text copy number [copy] from [fd] (closed here) for [deliver], cut at [MAX_COPY]. */
    private fun readCopy(fd: FileDescriptor, copy: Int, deliver: (String) -> Unit) {
        try {
            val out = ByteArrayOutputStream()
            readInto(fd, copy, out, MAX_COPY, COPY_TIMEOUT_MS) ?: return
            DebugLog.i("Wayland client: an app copies")
            val bytes = out.toByteArray()
            // A copy cut at [MAX_COPY] ends with whole characters.
            deliver(String(bytes, 0, WaylandWire.wholeUtf8(bytes), Charsets.UTF_8))
        } finally {
            closeFd(fd)
        }
    }

    /** Reads image copy number [copy] of [type] from [fd] (closed here) into a file of [images]'. */
    private fun readImage(fd: FileDescriptor, copy: Int, type: String) {
        val images = images ?: return closeFd(fd)
        val file = runCatching { images.newCopy() }.getOrNull() ?: return closeFd(fd)
        try {
            val cut = FileOutputStream(file).use { readInto(fd, copy, it, ImageTypes.MAX_BYTES, IMAGE_TIMEOUT_MS) }
            if (cut == null) {
                file.delete()
                return
            }
            DebugLog.i { "Wayland client: an app copies an image (${file.length() / 1024} KiB)" }
            images.copied(file, type, complete = !cut)
        } catch (e: IOException) {
            file.delete()
            DebugLog.w { "Wayland client: ${e.message}" }
        } finally {
            closeFd(fd)
        }
    }

    /**
     * Reads copy number [copy] from [fd] into [out], at most [limit] bytes. Whether there was more
     * (cut); null when dropped: a newer copy came, the connection ended, or [timeoutMs] passed (an
     * app that never closes its end holds the reader that long at most).
     */
    private fun readInto(fd: FileDescriptor, copy: Int, out: OutputStream, limit: Int, timeoutMs: Long): Boolean? {
        try {
            val deadline = SystemClock.uptimeMillis() + timeoutMs
            val chunk = ByteArray(64 * 1024)
            val poll = arrayOf(StructPollfd().apply { this.fd = fd; events = OsConstants.POLLIN.toShort() })
            var size = 0
            var cut = false
            while (true) {
                if (closed || copies.get() != copy) return null
                val left = deadline - SystemClock.uptimeMillis()
                if (left <= 0) {
                    DebugLog.w("Wayland client: an app's copy took too long, dropped")
                    return null
                }
                poll[0].revents = 0
                val ready = try {
                    Os.poll(poll, minOf(left, COPY_CHECK_MS).toInt())
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) 0 else throw e
                }
                if (ready == 0) continue
                val got = Os.read(fd, chunk, 0, chunk.size)
                if (got <= 0) break // the app closed its end: that is all of it
                val kept = minOf(got, limit - size)
                out.write(chunk, 0, kept)
                size += kept
                if (kept < got) {
                    cut = true
                    break
                }
            }
            return if (closed || copies.get() != copy) null else cut
        } catch (e: ErrnoException) {
            DebugLog.w { "Wayland client: ${e.message}" }
        } catch (e: java.io.InterruptedIOException) {
            DebugLog.w { "Wayland client: ${e.message}" }
        }
        return null
    }

    /** What the compositor says of one of its windows ([handles]); a new main window is placed once it has said all. */
    private fun handleEvent(event: WaylandWire.Event) {
        val handle = handles[event.target] ?: return
        when (event.opcode) {
            HANDLE_STATE -> {
                val states = event.ints()
                handle.maximized = STATE_MAXIMIZED in states
                handle.fullscreen = STATE_FULLSCREEN in states
                handle.minimized = STATE_MINIMIZED in states
                val activated = STATE_ACTIVATED in states
                if (activated && !handle.activated) handle.activation = ++activations
                handle.activated = activated
            }
            HANDLE_PARENT -> handle.parent = event.int()
            HANDLE_DONE -> {
                if (maximizeNewWindows && handle.new && !handle.placed) {
                    handle.placed = true
                    // labwc's rule maximised it ([com.garathon.flatdroid.alpine.GuestFiles.labwcRc]), as it doesn't know that Openbox takes one with a parent and no type for a dialog.
                    if (handle.parent != 0 && handle.maximized) {
                        DebugLog.i("Wayland client: a window with a parent, not maximised")
                        send(WaylandWire.message(event.target, HANDLE_UNSET_MAXIMIZED))
                    }
                }
                // Opened while nobody looks: minimised as the others are, and in front when the viewer is back.
                if (viewerHidden && handle.new && minimize(event.target, handle)) handle.wasActive = handle.parent == 0
            }
            HANDLE_CLOSED -> {
                handles -= event.target
                send(WaylandWire.message(event.target, HANDLE_DESTROY))
                later(REFOCUS_MS, ::refocus)
            }
        }
    }

    /**
     * A window closed and left none active: the last active one gets the focus, and the keys, again.
     * Seen with Java apps, whose main window had no focus after a dialog: likely the compositor only
     * asks such a window to take it, which it doesn't while the dialog still blocks it (verify).
     */
    private fun refocus() {
        if (viewerHidden || handles.values.any { it.activated }) return
        val front = handles.entries.filter { !it.value.minimized }.maxByOrNull { it.value.activation } ?: return
        DebugLog.i { "Wayland client: no window active after one closed, the last one activated" }
        send(WaylandWire.message(front.key, HANDLE_ACTIVATE, seat))
    }

    /** The input method's events: the field's state, applied at `done`. */
    private fun inputMethodEvent(event: WaylandWire.Event) {
        when (event.opcode) {
            METHOD_ACTIVATE -> {
                // A newly focused field: its state starts over.
                methodActive = true
                methodActivations++
                fieldText = ""
                fieldTextKnown = false
                fieldCursor = 0
                fieldAnchor = 0
                fieldHint = 0
                fieldPurpose = 0
            }
            METHOD_DEACTIVATE -> methodActive = false
            METHOD_SURROUNDING_TEXT -> {
                fieldText = event.string()
                fieldTextKnown = true
                fieldCursor = event.int()
                fieldAnchor = event.int()
            }
            METHOD_TEXT_CHANGE_CAUSE -> fieldCause = event.int()
            METHOD_CONTENT_TYPE -> {
                fieldHint = event.int()
                fieldPurpose = event.int()
            }
            METHOD_DONE -> {
                methodDone++
                val field = if (!methodActive) null
                    else TextField.fromProtocol(
                        fieldText, fieldCursor, fieldAnchor, fieldHint, fieldPurpose,
                        byOther = fieldCause != CAUSE_INPUT_METHOD, textKnown = fieldTextKnown,
                    )
                fieldCause = CAUSE_INPUT_METHOD
                focusedField = field
                onTextField?.invoke(field)
            }
            METHOD_UNAVAILABLE -> {
                DebugLog.w("Wayland client: the compositor already has an input method")
                send(WaylandWire.message(inputMethod, METHOD_DESTROY))
                inputMethod = 0
                focusedField = null
                onTextField?.invoke(null)
            }
        }
    }

    /**
     * Changes the focused field's text: the composing text shown so far goes, [deleteBefore] and
     * [deleteAfter] UTF-8 bytes around the cursor are deleted (a step of its own), [commit] is
     * inserted, and [preedit] is shown as the new composing text (none: null or empty).
     */
    fun editText(deleteBefore: Int = 0, deleteAfter: Int = 0, commit: String? = null, preedit: String? = null) = input {
        if (inputMethod == 0) return@input
        val field = methodActivations
        // A message holds at most a few thousand bytes. Each part of a longer text is an edit of its
        // own: the compositor can take one and ignore the next, which alone is then sent again.
        // An empty text asks the app for its text field's state ([sendEdit]).
        val parts = commit?.let { if (it.isEmpty()) listOf(it) else textParts(it) }.orEmpty()
        val edits = if (parts.size < 2) listOf(Edit(deleteBefore, deleteAfter, commit, preedit, field))
        else parts.mapIndexed { i, part ->
            Edit(if (i == 0) deleteBefore else 0, if (i == 0) deleteAfter else 0, part, preedit.takeIf { i == parts.lastIndex }, field)
        }
        sendEdit(edits.first())
        // Ahead of the input that came after this text, and only to the field it was for.
        for (edit in edits.drop(1).asReversed()) {
            heldInput.addFirst(Held(key = false) { if (inputMethod != 0 && methodActivations == edit.field) sendEdit(edit) })
        }
    }

    /**
     * Sends [edit], named by the input method's `done` events so far, then a sync in the same
     * write: a `done` that comes before its callback was sent before the compositor read the
     * edit, which it then ignored as out of date ([confirm]). Input waits meanwhile ([input]).
     */
    private fun sendEdit(edit: Edit) {
        val out = ByteArrayOutputStream()
        batch = out
        try {
            if (edit.deleteBefore > 0 || edit.deleteAfter > 0) {
                // Committed on its own: Chromium drops a deletion that comes with the text replacing it
                // (a picked suggestion was added after the word instead of replacing it).
                send(WaylandWire.message(inputMethod, METHOD_DELETE_SURROUNDING_TEXT, edit.deleteBefore, edit.deleteAfter))
                if (edit.commit != null || !edit.preedit.isNullOrEmpty()) send(WaylandWire.message(inputMethod, METHOD_COMMIT, methodDone))
            }
            if (edit.commit == "") {
                // Asks for the field's state: GTK answers a change of the composing text, here to an empty one and back to
                // none. Committing an empty text asks too, but replaces what is selected: a word was gone after Copy on a toolbar.
                send(WaylandWire.message(inputMethod, METHOD_SET_PREEDIT_STRING, "", 0, 0))
                send(WaylandWire.message(inputMethod, METHOD_COMMIT, methodDone))
            } else if (edit.commit != null) {
                send(WaylandWire.message(inputMethod, METHOD_COMMIT_STRING, edit.commit))
            }
            if (!edit.preedit.isNullOrEmpty()) {
                val text = textParts(edit.preedit).first()
                val end = TextField.utf8Length(text)
                send(WaylandWire.message(inputMethod, METHOD_SET_PREEDIT_STRING, text, end, end))
            }
            send(WaylandWire.message(inputMethod, METHOD_COMMIT, methodDone))
            edit.serial = methodDone
            edit.check = id()
            send(WaylandWire.message(DISPLAY, DISPLAY_SYNC, edit.check))
        } finally {
            batch = null
        }
        socket.outputStream.write(out.toByteArray())
        unconfirmed = edit
    }

    /**
     * The compositor read the edit waiting for it: unless a `done` came first, it took it. One it
     * ignored is sent again (as many times as [MAX_RESENDS]), still to the field it was for, then
     * the input held meanwhile goes in order.
     */
    private fun confirm() {
        val edit = unconfirmed ?: return
        unconfirmed = null
        if (methodDone != edit.serial && inputMethod != 0 && methodActive && methodActivations == edit.field) {
            if (edit.resends < MAX_RESENDS) {
                edit.resends++
                DebugLog.i { "Wayland client: an edit was ignored as out of date, sent again (${edit.resends})" }
                sendEdit(edit)
                return
            }
            DebugLog.w { "Wayland client: an edit was ignored ${edit.resends + 1} times, left out" }
        }
        release()
    }

    /**
     * Lets the input held behind an edit go, in order, until another edit waits. Input after a key
     * waits [KEY_GAP_MS] more: GTK applies an edit as it reads it but a key only later, so an Enter
     * and the next letter's edit read together put the letter on the line before.
     */
    private fun release() {
        pausing = false
        var afterKey = false
        while (unconfirmed == null && !pausing) {
            val next = heldInput.peekFirst() ?: break
            if (afterKey && !next.key) {
                pause(KEY_GAP_MS)
                return
            }
            heldInput.pollFirst()
            runCatching(next.action).onFailure { if (!closed) DebugLog.w { "Wayland client: $it" } }
            afterKey = next.key
        }
    }

    /** Input waits [ms] from now ([release]). */
    private fun pause(ms: Long) {
        pausing = true
        later(ms, ::release)
    }

    private fun reportWindows() {
        DebugLog.i { "Wayland client: ${windows.size} windows" }
        onWindows?.invoke(windows.size)
    }

    private fun bind() {
        if (seatName != 0) {
            seat = id()
            bind(seatName, "wl_seat", seat)
        }
        if (text != null && seat != 0 && clipboardName != 0) {
            clipboard = id()
            bind(clipboardName, clipboardInterface, clipboard)
            device = id()
            send(WaylandWire.message(clipboard, MANAGER_GET_DEVICE, device, seat))
            DebugLog.i { "Wayland client: clipboard through $clipboardInterface" }
        }
        // Also without a refresh to set: the scale comes from it.
        if (outputName != 0) {
            output = id()
            bind(outputName, OUTPUT_MANAGER, output)
        }
        if (seat != 0 && keyboardName != 0) {
            keyboards = id()
            bind(keyboardName, KEYBOARD_MANAGER, keyboards)
            canType = true
            ensureKeyboard()
        }
        if (seat != 0 && pointerName != 0) {
            pointers = id()
            bind(pointerName, POINTER_MANAGER, pointers)
            canScroll = true
            // At once: until a pointer exists the seat has none, and the compositor's pointer can't
            // be followed ([WaylandFrames]).
            ensurePointer()
        }
        if (onTextField != null && seat != 0 && inputMethodName != 0) {
            val manager = id()
            bind(inputMethodName, INPUT_METHOD_MANAGER, manager)
            inputMethod = id()
            send(WaylandWire.message(manager, METHOD_MANAGER_GET_INPUT_METHOD, seat, inputMethod))
            DebugLog.i("Wayland client: Android's keyboard is the input method")
        }
        if (onWindows != null && toplevelsName != 0) {
            toplevels = id()
            bind(toplevelsName, TOPLEVEL_LIST, toplevels)
            // The windows already open come first, then this answer: the count is known from there.
            toplevelsSync = id()
            send(WaylandWire.message(DISPLAY, DISPLAY_SYNC, toplevelsSync))
        }
        if (seat != 0 && managerName != 0 && managerVersion >= MANAGER_VERSION) {
            manager = id()
            bind(managerName, TOPLEVEL_MANAGER, manager, MANAGER_VERSION)
            // The windows already open come first, then this answer: those after it are new.
            managerSync = id()
            send(WaylandWire.message(DISPLAY, DISPLAY_SYNC, managerSync))
        }
        if (pending) {
            pending = false
            offer(pendingImages)
        }
    }

    private fun bind(name: Int, type: String, id: Int, version: Int = 1) =
        send(WaylandWire.message(REGISTRY, REGISTRY_BIND, name, type, version, id))

    /**
     * An app asks for [from]'s content as [type], on the next descriptor received: Android's text,
     * or its image in one of the types offered. From an old source it gets none.
     */
    private fun paste(from: Int, type: String) {
        val fd = fds.poll() ?: return
        val text = text
        if (text == null || from != source || pastes.get() >= MAX_PASTES) return closeFd(fd)
        val image = sourceImages?.let { offered -> if (type in offered) images else return closeFd(fd) }
        pastes.incrementAndGet()
        // Its own thread: the app may be slow to read, and this one has events to follow.
        Thread({ if (image != null) writeImage(fd, image, type) else write(fd, text) }, "wayland-paste").apply { isDaemon = true }.start()
    }

    private fun writeImage(fd: FileDescriptor, images: ImageClipboard, type: String) {
        try {
            DebugLog.i { "Wayland client: an app pastes an image as $type" }
            images.paste(type, fd)
        } catch (e: Exception) {
            DebugLog.w { "Wayland client: $e" }
        } finally {
            closeFd(fd)
            pastes.decrementAndGet()
        }
    }

    private fun write(fd: FileDescriptor, text: () -> String?) {
        try {
            DebugLog.i("Wayland client: an app pastes")
            text()?.let { PipeOutputStream(fd).write(it.toByteArray()) }
        } catch (e: IOException) {
            DebugLog.w { "Wayland client: ${e.message}" }
        } finally {
            // A stream made from a descriptor doesn't close it, and the app reads until it is closed.
            closeFd(fd)
            pastes.decrementAndGet()
        }
    }

    private fun applyMode() {
        val (width, height) = wanted ?: return
        // 0: no refresh asked for, the compositor's own.
        val refresh = rate ?: 0
        if (configuration != 0 || head == 0 || serial == 0) return
        configuration = id()
        val headConfiguration = id()
        send(WaylandWire.message(output, OUTPUT_CREATE_CONFIGURATION, configuration, serial))
        send(WaylandWire.message(configuration, CONFIGURATION_ENABLE_HEAD, headConfiguration, head))
        send(WaylandWire.message(headConfiguration, HEAD_SET_CUSTOM_MODE, width, height, refresh))
        send(WaylandWire.message(configuration, CONFIGURATION_APPLY))
    }

    /** The [keymap], then the modifiers [held] again: a new keymap starts the compositor's from none. */
    private fun sendKeymap() {
        val bytes = keymap.text().toByteArray() + 0
        val file = File.createTempFile("keymap", null, keymapDir)
        try {
            file.writeBytes(bytes)
            RandomAccessFile(file, "r").use {
                socket.setFileDescriptorsForSend(arrayOf(it.fd))
                send(WaylandWire.message(keyboard, KEYBOARD_KEYMAP, XKB_V1, bytes.size))
                // It would go with every later message too, closed by then.
                socket.setFileDescriptorsForSend(null)
            }
        } finally {
            file.delete()
        }
        if (held.isNotEmpty()) sendModifiers()
    }

    private fun id() = nextId++

    /** Wayland's fixed-point number (24.8). */
    private fun fixed(value: Float) = (value * 256).roundToInt()

    private fun send(bytes: ByteArray) {
        batch?.write(bytes) ?: socket.outputStream.write(bytes)
    }

    /** Input held behind an edit ([input]): a [key] or other. */
    private class Held(val key: Boolean, val action: () -> Unit)

    /** An edit of the keyboard's to [field] (counted by [methodActivations]), sent with [serial] and checked by the sync [check]. */
    private class Edit(val deleteBefore: Int, val deleteAfter: Int, val commit: String?, val preedit: String?, val field: Int) {
        var serial = 0
        var check = 0
        var resends = 0
    }

    private companion object {
        /** How many times an edit ignored as out of date is sent again: each needs another `done` to come first. */
        const val MAX_RESENDS = 5
        /** After a window closed, the compositor and the app get this long to focus another ([refocus]). */
        const val REFOCUS_MS = 300L
        /** How long input held behind an edit waits after a key ([release]). */
        const val KEY_GAP_MS = 30L
        const val BACKSPACE_GAP_MS = 100L
        /**
         * A touch scroll step, in the app's pixels: small enough to look smooth where an app scrolls
         * by the pixel. 0.5 made a fling's distance in Gecko vary by up to a screen.
         */
        const val SCROLL_STEP = 1f
        /** How many times a step's pixels apps typically move ([stepPixels]). */
        const val TYPICAL_STEP_FACTOR = 4f
        const val BUFFER = 64 * 1024
        /** No paste needs more; beyond these the other end is misbehaving. */
        const val MAX_FDS = 16
        const val MAX_PASTES = 8
        const val MAX_ATTEMPTS = 3
        /** More windows than this are not counted: far past what any app needs, and a misbehaving one's. */
        const val MAX_WINDOWS = 4096
        /** The output's refresh while hidden, in mHz. */
        const val HIDDEN_REFRESH = 1000
        const val DISPLAY = 1
        const val REGISTRY = 2
        const val FIRST_ID = 3

        // Newest first; both have the same requests and events.
        val CLIPBOARD_MANAGERS = listOf("ext_data_control_manager_v1", "zwlr_data_control_manager_v1")
        /**
         * Android's text as the clipboard offers it. Xwayland's X11 apps ask for UTF8_STRING, which
         * wlroots passes on as `text/plain;charset=utf-8` and refuses unless that type is offered.
         */
        val MIME_TYPES = listOf("text/plain;charset=utf-8", "text/plain", "UTF8_STRING", "STRING", "TEXT")
        /** Also offered with Android's text when this client reads copies: an offer that has it is Android's own. */
        const val OWN_TYPE = "application/x-flatdroid-android-text"
        /** The types an app's copy is read in, best first. */
        val COPY_TYPES = listOf("text/plain;charset=utf-8", "UTF8_STRING", "text/plain", "STRING", "TEXT")
        /** A copy longer than this is cut there: Android's clipboard isn't for files. */
        const val MAX_COPY = 1 shl 20
        /** How long an app's copy may take to arrive. */
        const val COPY_TIMEOUT_MS = 2_000L
        /** An image may be made only when asked for (encoded by the app), so it gets longer. */
        const val IMAGE_TIMEOUT_MS = 10_000L
        /** How often a copy being read checks whether a newer one replaced it. */
        const val COPY_CHECK_MS = 100L
        /** More offers or types than this is a misbehaving compositor. */
        const val MAX_OFFERS = 64
        const val MAX_TYPES = 64
        const val OUTPUT_MANAGER = "zwlr_output_manager_v1"
        const val KEYBOARD_MANAGER = "zwp_virtual_keyboard_manager_v1"
        const val POINTER_MANAGER = "zwlr_virtual_pointer_manager_v1"
        const val TOPLEVEL_LIST = "ext_foreign_toplevel_list_v1"
        const val TOPLEVEL_MANAGER = "zwlr_foreign_toplevel_manager_v1"
        const val INPUT_METHOD_MANAGER = "zwp_input_method_manager_v2"
        /** The first with a window's parent. */
        const val MANAGER_VERSION = 3

        const val DISPLAY_SYNC = 0
        const val DISPLAY_GET_REGISTRY = 1
        const val DISPLAY_ERROR = 0
        const val REGISTRY_BIND = 0
        const val REGISTRY_GLOBAL = 0
        const val MANAGER_CREATE_SOURCE = 0
        const val MANAGER_GET_DEVICE = 1
        const val DEVICE_SET_SELECTION = 0
        const val DEVICE_DATA_OFFER = 0
        const val DEVICE_SELECTION = 1
        const val DEVICE_PRIMARY_SELECTION = 3
        const val SOURCE_OFFER = 0
        const val SOURCE_DESTROY = 1
        const val SOURCE_SEND = 0
        const val SOURCE_CANCELLED = 1
        const val OFFER_RECEIVE = 0
        const val OFFER_DESTROY = 1
        const val OFFER_OFFER = 0
        const val OUTPUT_CREATE_CONFIGURATION = 0
        const val OUTPUT_HEAD = 0
        const val OUTPUT_DONE = 1
        const val CONFIGURATION_ENABLE_HEAD = 0
        const val CONFIGURATION_APPLY = 2
        const val CONFIGURATION_DESTROY = 4
        const val CONFIGURATION_CANCELLED = 2
        const val HEAD_SET_CUSTOM_MODE = 1
        const val KEYBOARDS_CREATE = 0
        const val KEYBOARD_KEYMAP = 0
        const val KEYBOARD_KEY = 1
        const val KEYBOARD_MODIFIERS = 2
        val MODIFIER_MASKS = mapOf("Shift" to 1, "Control" to 4, "Mod1" to 8, "Mod4" to 64)
        val SHIFTS = WaylandWire.MODIFIERS.getValue("Shift")
        /** The keymap format: XKB's text. */
        const val XKB_V1 = 1
        const val HEAD_SCALE = 8
        const val POINTERS_CREATE = 0
        const val POINTER_MOTION = 0
        const val POINTER_MOTION_ABSOLUTE = 1
        const val POINTER_BUTTON = 2
        const val POINTER_AXIS = 3
        const val POINTER_FRAME = 4
        const val POINTER_AXIS_SOURCE = 5
        const val POINTER_AXIS_STOP = 6
        const val POINTER_AXIS_DISCRETE = 7
        const val AXIS_VERTICAL = 0
        const val AXIS_HORIZONTAL = 1
        const val AXIS_SOURCE_WHEEL = 0
        const val AXIS_SOURCE_FINGER = 1
        /** Linux's codes of RFB's buttons 1 to 3: left, middle, right. */
        val BUTTONS = listOf(0x110, 0x112, 0x111)
        /** RFB's wheel buttons 4 to 7: the axis and one notch's distance (as libinput's 15 degrees). */
        val WHEEL = listOf(AXIS_VERTICAL to -15f, AXIS_VERTICAL to 15f, AXIS_HORIZONTAL to -15f, AXIS_HORIZONTAL to 15f)
        const val TOPLEVEL_LIST_TOPLEVEL = 0
        const val TOPLEVEL_CLOSED = 0
        const val TOPLEVEL_DESTROY = 0
        const val MANAGER_TOPLEVEL = 0
        const val HANDLE_STATE = 4
        const val HANDLE_DONE = 5
        const val HANDLE_CLOSED = 6
        const val HANDLE_PARENT = 7
        const val HANDLE_UNSET_MAXIMIZED = 1
        const val HANDLE_SET_MINIMIZED = 2
        const val HANDLE_UNSET_MINIMIZED = 3
        const val HANDLE_ACTIVATE = 4
        const val HANDLE_DESTROY = 7
        const val METHOD_MANAGER_GET_INPUT_METHOD = 0
        const val METHOD_COMMIT_STRING = 0
        const val METHOD_SET_PREEDIT_STRING = 1
        const val METHOD_DELETE_SURROUNDING_TEXT = 2
        const val METHOD_COMMIT = 3
        const val METHOD_DESTROY = 6
        const val METHOD_ACTIVATE = 0
        const val METHOD_DEACTIVATE = 1
        const val METHOD_SURROUNDING_TEXT = 2
        const val METHOD_TEXT_CHANGE_CAUSE = 3
        const val METHOD_CONTENT_TYPE = 4
        const val METHOD_DONE = 5
        const val METHOD_UNAVAILABLE = 6
        const val CAUSE_INPUT_METHOD = 0
        const val STATE_MAXIMIZED = 0
        const val STATE_MINIMIZED = 1
        const val STATE_ACTIVATED = 2
        const val STATE_FULLSCREEN = 3
    }
}

/** The most UTF-8 bytes of text in one message (text-input's limit for the text around the cursor). */
internal const val MAX_TEXT_BYTES = 4000

/** [text] in parts of at most [limit] UTF-8 bytes, never cutting a character. */
internal fun textParts(text: String, limit: Int = MAX_TEXT_BYTES): List<String> {
    val parts = ArrayList<String>()
    var start = 0
    var bytes = 0
    var i = 0
    while (i < text.length) {
        val codePoint = text.codePointAt(i)
        val size = TextField.utf8Length(String(Character.toChars(codePoint)))
        if (bytes + size > limit) {
            parts += text.substring(start, i)
            start = i
            bytes = 0
        }
        bytes += size
        i += Character.charCount(codePoint)
    }
    if (start < text.length) parts += text.substring(start)
    return parts
}
