package com.garathon.flatdroid.viewer

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.Handler
import android.os.Build
import android.os.Looper
import com.garathon.flatdroid.session.SessionController
import com.garathon.flatdroid.session.HiddenPause
import com.garathon.flatdroid.storage.AppData
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.util.debug.ScrollRecorder
import com.garathon.flatdroid.viewer.clipboard.ClipboardImageProvider
import com.garathon.flatdroid.viewer.clipboard.ClipboardImages
import com.garathon.flatdroid.viewer.frames.FrameDrawer
import com.garathon.flatdroid.viewer.frames.NativeFrames
import com.garathon.flatdroid.viewer.frames.SharedFrame
import com.garathon.flatdroid.viewer.frames.SharedPixels
import com.garathon.flatdroid.viewer.frames.TileFrames
import com.garathon.flatdroid.viewer.input.Keysyms
import com.garathon.flatdroid.viewer.input.ScrollChain
import com.garathon.flatdroid.viewer.input.ScrollFile
import com.garathon.flatdroid.viewer.input.ScrollLearner
import com.garathon.flatdroid.viewer.input.ScrollMeter
import com.garathon.flatdroid.viewer.input.ScrollShift
import com.garathon.flatdroid.viewer.input.ScrollSpeed
import com.garathon.flatdroid.viewer.input.TextField
import com.garathon.flatdroid.viewer.input.Toolkit
import com.garathon.flatdroid.viewer.protocol.Display
import com.garathon.flatdroid.viewer.protocol.Framebuffer
import com.garathon.flatdroid.viewer.protocol.RfbClient
import com.garathon.flatdroid.viewer.protocol.RfbListener
import com.garathon.flatdroid.viewer.protocol.WaylandClient
import com.garathon.flatdroid.viewer.protocol.WaylandFrames
import com.garathon.flatdroid.viewer.protocol.WaylandFramesListener
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

/** Where the connection's news goes: the viewer on screen. Called on the main thread. */
interface ViewerSink {
    /** An update of [client]'s is complete: show it through [frames] (hold [Display.frameLock] meanwhile). */
    fun frame(client: Display, frames: FrameDrawer)
    /** The app copied [text]: for Android's clipboard. */
    fun clipboard(text: String)
    /** Android's clipboard text for an app pasting, or null (none, or Android won't give it now). */
    fun clipboardText(): String?
    /** The app copied an image, kept at [uri] ([ClipboardImageProvider]): for Android's clipboard. Null: too large to keep. */
    fun clipboardImage(uri: Uri?) {}
    /** The address of Android's clipboard image for an app pasting, or null (none, or Android won't give it now). */
    fun clipboardImageUri(): Uri? = null
    /** A paste key is about to reach the app: newer text on Android's clipboard than the app's own copy goes to it first. */
    fun beforePaste() {}
    /** Zooms in by [zoom] (1 = fitted), around the screen's centre. */
    fun zoomTo(zoom: Float) {}
    /**
     * The app steers by the mouse ([locked]: its pointer is hidden and it moves the pointer back
     * itself, as games do), or no longer. A mouse then sends movements, not positions
     * ([ViewerConnection.pointerBy]): at the edge of Android's screen a position stops changing
     * while the app keeps moving its pointer back, and each move would be a jump across the screen.
     */
    fun pointerLock(locked: Boolean) {}
    /**
     * The app's pointer is [hidden]: touch then steers ([ViewerView]'s steering). LWJGL 2's games
     * move the pointer back only near the window's edge, so a hidden pointer is the only sign there
     * is in the middle of the screen.
     */
    fun pointerHidden(hidden: Boolean) {}
    /** The app's focused text field changed ([TextField]), or null: none, or the app doesn't say. */
    fun textField(field: TextField?) {}
    /** A drag's measurement changed the app's scroll speed ([ViewerConnection.scrollUnit]). */
    fun scrollSpeedChanged() {}
    /** A drag going on showed how far the app scrolls down or [across] ([ViewerConnection.scrollUnit]). */
    fun scrollCorrected(across: Boolean) {}
    /** The connection ended; [error] says why when it wasn't closed on purpose. */
    fun closed(error: String?)
}

/**
 * The one connection to the session's display, kept for the whole session: it outlives the
 * viewer screen (rotation, leaving and coming back) so no other process can take the server's
 * one connection meanwhile ([SessionScript] starts it never shared, keeping the first client).
 * While no viewer is shown it asks for no updates. It also keeps the count of the app's windows
 * ([WaylandClient]) that [HiddenPause] acts on, with the viewer closed too.
 *
 * Updates are paced by the screen: the next is asked for only after the last was copied out, so
 * they never queue up behind a slow draw. While zoomed in it asks only for the part on screen
 * ([visibleRegion]).
 */
object ViewerConnection {
    private val main = Handler(Looper.getMainLooper())
    private var sender: ExecutorService? = null

    private var path: String? = null
    private var socket: LocalSocket? = null
    @Volatile private var client: RfbClient? = null
    /** Frames straight from the compositor (Wayland). */
    @Volatile private var direct: WaylandFrames? = null
    /** [client] or [direct]: what frames and input go through. */
    @Volatile private var display: Display? = null
    @Volatile private var frames: FrameDrawer? = null

    // Main thread only.
    private var sink: ViewerSink? = null
    private var shown = false
    /** An update request is out and not yet answered. */
    private var awaiting = false
    /** A frame was posted to the main thread and not yet copied out (unpaced: drop extra posts). */
    @Volatile private var framePosted = false
    /** The part of the screen to ask for (x, y, width, height); null for all of it. */
    @Volatile private var region: IntArray? = null

    /**
     * Connects to [socketPath] unless already connected there. In a Wayland session (a
     * [waylandSocket]) a [WaylandClient] there also carries Android's text and images
     * ([ClipboardImages], kept in [context]'s cache), if [shareClipboard],
     * and keeps the output at [outputRefresh] (per second; null to leave it), and the frames come
     * straight from the compositor there ([WaylandFrames]): [socketPath] is then only the session's name. [maximizeNewWindows]: an X11 app on Xwayland, whose child windows
     * the [WaylandClient] keeps small. [appId]'s touch scroll speeds as last measured ([ScrollSpeed]) are
     * read from its [ScrollFile]. [frameRate]: the session's frames a second, which the frames' surface
     * asks the display for (0 for none). Main thread.
     */
    fun open(
        context: Context, socketPath: String, cacheDir: File, waylandSocket: String? = null,
        shareClipboard: Boolean = false, outputRefresh: Int? = null, appId: String? = null,
        maximizeNewWindows: Boolean = false, frameRate: Int = 0,
    ) {
        if (path == socketPath && display != null) return
        close()
        path = socketPath
        clipMark = java.util.UUID.randomUUID().toString()
        wayland = waylandSocket != null
        xwayland = wayland && maximizeNewWindows
        // Speeds kept in the cache before each app had its own file: dropped, learnt again.
        for (old in OLD_SCROLL_SPEEDS) File(cacheDir, old).delete()
        scrollFile = appId?.let { ScrollFile(AppData.scrollFile(context, it), scrollWorker) }
        toolkitRead = false
        toolkitLooks = 0
        main.removeCallbacks(toolkitLook)
        corrected.clear()
        guessed.clear()
        scrollRecorder = ScrollRecorder.create(
            cacheDir,
            size = { display?.framebuffer?.let { it.width to it.height } },
            pointer = { pointerX to pointerY },
            pixels = { out, lock ->
                val display = display
                val frames = frames
                if (display == null || frames == null) false
                else if (lock) synchronized(display.frameLock) { frames.pixels(display.framebuffer, out) }
                else frames.pixels(display.framebuffer, out)
            },
        )
        speedDisplay = if (!wayland) "x11" else if (xwayland) "xwayland" else "wayland"
        toolkit = scrollFile?.toolkit
        speed = loadSpeed(across = false)
        speedAcross = loadSpeed(across = true)
        startFromToolkit()
        // The look once the app has had time to load its libraries.
        toolkitFrom = android.os.SystemClock.uptimeMillis() + TOOLKIT_FIRST_MS
        // The client a copy or a text field came through, so one from a connection already closed is dropped.
        var copiesFrom: WaylandClient? = null
        val fields = Latest<TextField?>(main) { field -> if (copiesFrom != null && waylandClient === copiesFrom) sink?.textField(field) }
        val input = waylandSocket?.let { socket ->
            // The windows are counted for the app HiddenPause was attached to (every app, not only those that pause while hidden).
            WaylandClient(
                socket, ::androidText.takeIf { shareClipboard }, outputRefresh?.let { it * 1000 }, cacheDir,
                onWindows = HiddenPause::windows.takeIf { HiddenPause.attached },
                maximizeNewWindows = maximizeNewWindows,
                // Copies too only while the viewer shows: out of sight the app has nothing the user just copied.
                onCopied = { text: String -> main.post { if (shown && copiesFrom != null && waylandClient === copiesFrom) sink?.clipboard(text) }; Unit }.takeIf { shareClipboard },
                images = ClipboardImages(
                    context, ::androidImage,
                    onCopied = { uri -> main.post { if (shown && copiesFrom != null && waylandClient === copiesFrom) sink?.clipboardImage(uri) } },
                ).takeIf { shareClipboard },
                onTextField = fields::give,
            ).apply { start() }
        }
        copiesFrom = input
        waylandClient = input
        sender = Executors.newSingleThreadExecutor()
        if (waylandSocket != null && input != null) {
            // memfd unless a debug build is told otherwise; ashmem where the kernel has no memfd.
            val memfd = ViewerDebug.memfdFrames(cacheDir)
            Thread({ readDirect(waylandSocket, memfd, cacheDir, input, frameRate) }, "viewer-reader").start()
            return
        }
        val socket = LocalSocket().also { socket = it }
        Thread({ read(socket, socketPath, cacheDir, frameRate) }, "viewer-reader").start()
    }

    /**
     * [read]'s counterpart for frames straight from the compositor ([WaylandFrames]): no VNC server,
     * input through [input]'s virtual keyboard and pointer.
     */
    private fun readDirect(waylandSocket: String, memfd: Boolean, cacheDir: File, input: WaylandClient, frameRate: Int) {
        var error: String? = null
        val tileSize = ViewerDebug.tileSize(cacheDir)
        // As read(): the viewer's own frame from Android 10, else the framebuffer copied into tiles.
        val nativeFrames = if (tileSize == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) NativeFrames.shared(frameRate) else null
        val native: SharedFrame? = nativeFrames ?: SharedPixels.create()
        lateinit var source: WaylandFrames
        if (native != null) {
            val meter = ViewerDebug.rawMeter()
            source = WaylandFrames(waylandSocket, memfd, native, input, object : WaylandFramesListener {
                override fun frame(damagedBytes: Int) {
                    meter?.invoke(damagedBytes, 0L)
                    ViewerDebug.updateDone()
                    updateCount.incrementAndGet()
                    // Before the next capture is asked for (once shown), which writes over the frame.
                    learnDown.frameRead()
                    learnAcross.frameRead()
                    if (!framePosted) {
                        framePosted = true
                        main.post { frameArrived(source) }
                    }
                }

                override fun resized(width: Int, height: Int) {
                    DebugLog.i { "Viewer: screen ${width}x$height" }
                    SessionController.onDisplayResized?.invoke(width, height)
                    pointerX = pointerX.coerceAtMost(width - 1)
                    pointerY = pointerY.coerceAtMost(height - 1)
                }

                override fun cursorHidden(hidden: Boolean) = pointerShown(source, hidden)

                override fun pointerMoved(x: Int, y: Int) {
                    pointerX = x
                    pointerY = y
                    if (cursorHidden) pointerMoves.give(source)
                }
            })
            // Closed before this thread got here, or another connection was opened meanwhile: that one stays.
            if (waylandClient !== input) {
                source.close()
                native.close()
                return
            }
            direct = source
            cursorHidden = false
            cursorShown = false
            try {
                frames = nativeFrames ?: TileFrames(tileSize ?: TileFrames.SIZE)
                DebugLog.i { "Viewer: drawing through ${frames?.javaClass?.simpleName}" }
                DebugLog.i("Viewer: connected to the compositor")
                display = source
                ViewerDebug.connected(source, cacheDir) { zoom -> main.postDelayed({ sink?.zoomTo(zoom) }, 1_000) }
                main.post { if (direct === source) awaiting = true }
                source.capture()
                source.run()
            } catch (_: EOFException) {
                // The compositor stopped the capture or closed the connection: the session is ending.
            } catch (e: IOException) {
                if (direct === source) error = e.message ?: e.javaClass.simpleName
            } catch (e: RuntimeException) {
                if (direct === source) error = e.message ?: e.javaClass.simpleName
            }
            source.close()
            native.close()
        } else {
            error = "no native frames"
        }
        main.post {
            if (native == null || direct === source) {
                DebugLog.i { "Viewer: disconnected${error?.let { ": $it" }.orEmpty()}" }
                val current = sink
                close()
                current?.closed(error)
            }
        }
    }

    private fun read(socket: LocalSocket, socketPath: String, cacheDir: File, frameRate: Int) {
        var error: String? = null
        var native: NativeFrames? = null
        try {
            socket.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            val tileSize = ViewerDebug.tileSize(cacheDir)
            native = if (tileSize == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) NativeFrames.open(socket, frameRate) else null
            val drawer = native ?: TileFrames(tileSize ?: TileFrames.SIZE)
            val client = RfbClient(
                socket.inputStream, socket.outputStream, rawMeter = ViewerDebug.rawMeter(),
                copyRectMeter = ViewerDebug.copyRectMeter(), pixelSink = native,
            )
            client.connect()
            DebugLog.i { "Viewer: connected to ${client.name} (${client.framebuffer.width}x${client.framebuffer.height})" }
            if (this.socket !== socket) throw EOFException()
            frames = drawer
            DebugLog.i { "Viewer: drawing through ${drawer.javaClass.simpleName}" }
            this.client = client
            display = client
            if (clipboardOffered) client.announceClipboard()
            ViewerDebug.connected(client, cacheDir) { zoom -> main.postDelayed({ sink?.zoomTo(zoom) }, 1_000) }
            // TigerVNC draws the pointer into the screen for a client whose last pointer position
            // isn't the server's: start where X puts it (the centre) and follow its own moves.
            pointerX = client.framebuffer.width / 2
            pointerY = client.framebuffer.height / 2
            cursorHidden = false
            cursorShown = false
            client.pointer(0, pointerX, pointerY)
            main.post { if (this.client === client) awaiting = true } // connect() asked for the first, full update
            val listener = object : RfbListener {
                override fun updateDone() {
                    ViewerDebug.updateDone()
                    updateCount.incrementAndGet()
                    learnDown.frameRead()
                    learnAcross.frameRead()
                    if (!framePosted) {
                        framePosted = true
                        main.post { frameArrived(client) }
                    }
                }

                override fun pointerMoved(x: Int, y: Int) {
                    pointerX = x
                    pointerY = y
                    send { client.pointer(buttons, x, y) }
                    if (cursorHidden) pointerMoves.give(client)
                }

                override fun cursorHidden(hidden: Boolean) = pointerShown(client, hidden)

                override fun resized(width: Int, height: Int) {
                    DebugLog.i { "Viewer: screen ${width}x$height" }
                    SessionController.onDisplayResized?.invoke(width, height)
                    // X keeps the pointer inside a smaller screen: follow it there, as above.
                    pointerX = pointerX.coerceAtMost(width - 1)
                    pointerY = pointerY.coerceAtMost(height - 1)
                    val x = pointerX
                    val y = pointerY
                    send { client.pointer(buttons, x, y) }
                }

                override fun clipboard(text: String) {
                    main.post { if (shown && this@ViewerConnection.client === client) sink?.clipboard(text) }
                }

                override fun clipboardRequested() {
                    // Android's clipboard is read on the main thread, and only now that an app pastes.
                    main.post {
                        if (this@ViewerConnection.client !== client) return@post
                        val text = visibleSink()?.clipboardText().orEmpty()
                        send { client.provideClipboard(text) }
                    }
                }
            }
            while (true) client.readMessage(listener)
        } catch (_: EOFException) {
            // The server closed the connection: the session is ending.
        } catch (e: IOException) {
            if (this.socket === socket) error = e.message ?: e.javaClass.simpleName
        } catch (e: RuntimeException) {
            // The server's frames couldn't be taken (a size the GPU refuses, or none at all): the
            // viewer closes, the session stays.
            if (this.socket === socket) error = e.message ?: e.javaClass.simpleName
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) native?.close()
        main.post {
            if (this.socket === socket) {
                DebugLog.i { "Viewer: disconnected${error?.let { ": $it" }.orEmpty()}" }
                val current = sink
                close()
                current?.closed(error)
            }
        }
    }

    /** The app moved its hidden pointer: it steers by it. */
    private val pointerMoves = Latest<Display>(main) { from -> if (display === from && cursorHidden) sink?.pointerLock(true) }
    private val pointerSteers = Latest<Pair<Display, Boolean>>(main) { (from, steers) ->
        if (display === from) {
            sink?.pointerHidden(steers)
            if (!steers) sink?.pointerLock(false)
        }
    }

    /** [display]'s app hid its pointer or showed it (reading thread). */
    private fun pointerShown(display: Display, hidden: Boolean) {
        DebugLog.i { "Viewer: the app's pointer is ${if (hidden) "hidden" else "shown"}" }
        // Hidden counts only after the app has shown one: Xvnc's own pointer is blank, so
        // an app that never sets one (GTK 4 on X11) would look hidden from the start.
        if (!hidden) cursorShown = true
        val steers = hidden && cursorShown
        if (cursorHidden == steers) return
        cursorHidden = steers
        pointerSteers.give(display to steers)
    }

    private fun frameArrived(display: Display) {
        framePosted = false
        if (this.display !== display) return
        awaiting = false
        frames?.let { sink?.frame(display, it)?.also { shownCount.incrementAndGet() } }
        requestIfWanted()
        // Before the first touch, so that an app's first drag already starts at its toolkit's speed.
        if (toolkit == null && !toolkitRead && toolkitLooks < TOOLKIT_LOOKS - 1) {
            // Later when it is too early: this may be the app's last frame until it is touched.
            main.removeCallbacks(toolkitLook)
            main.postDelayed(toolkitLook, maxOf(0L, toolkitFrom - android.os.SystemClock.uptimeMillis()))
        }
    }

    /** Updates from the display server and frames shown, counted for the profiler ([takeCounts]). */
    private val updateCount = AtomicInteger()
    private val shownCount = AtomicInteger()

    /** The updates from the display server and the frames shown since the last call, for the profiler. */
    fun takeCounts(): Pair<Int, Int> = updateCount.getAndSet(0) to shownCount.getAndSet(0)

    /** Asks for the next update if none is out and someone is looking. Main thread. */
    private fun requestIfWanted() {
        val display = display ?: return
        if (awaiting || !shown) return
        awaiting = true
        send { requestNow(display) }
    }

    private fun requestNow(display: Display) {
        if (display is WaylandFrames) return display.capture()
        val client = display as? RfbClient ?: return
        val r = region
        if (r == null) client.requestUpdate() else client.requestUpdate(x = r[0], y = r[1], width = r[2], height = r[3])
    }

    /** The viewer that gets frames (shown or not: see [shown]). Main thread. */
    fun attach(sink: ViewerSink) {
        this.sink = sink
        // What the app told while another viewer, or none, was here.
        if (display == null) return
        sink.pointerHidden(cursorHidden)
        waylandClient?.focusedField?.let(sink::textField)
    }

    /** [sink] is gone; a newer one may already be attached (rotation, reopening). Main thread. */
    fun detach(sink: ViewerSink) {
        if (this.sink !== sink) return
        this.sink = null
        shown = false
        SessionController.viewerVisible(false)
    }

    /** [sink] became visible or hidden; a newer viewer may already be the one attached. Main thread. */
    fun shown(sink: ViewerSink, visible: Boolean) {
        if (this.sink !== sink) return
        shown = visible
        SessionController.viewerVisible(visible)
        // Leaving Flatdroid is the last moment it surely runs: Android may end it while out of sight.
        if (!visible) scrollFile?.save()
        // Nobody sees the output while hidden: the apps needn't draw more than about once a second.
        // Only with the output's real size: the refresh goes with a mode, and a direct display's 1×1
        // stand-in before its first frame would become the output's size (an app's window maximized to it).
        display?.takeIf { it.hasSize }?.framebuffer?.let { fb -> waylandClient?.hidden(!visible, fb.width, fb.height) }
        if (visible) {
            val frames = frames
            if (frames != null) display?.let { sink.frame(it, frames) } // what arrived while hidden
            requestIfWanted()
        }
    }

    /**
     * The part of the framebuffer on screen ([whole]: all of it). Call when a zoom or pan
     * settles. Main thread.
     */
    fun visibleRegion(x: Int, y: Int, width: Int, height: Int, whole: Boolean) {
        // Frames straight from the compositor come whole: nothing to narrow or catch up.
        if (wayland) return
        val old = region
        val new = if (whole) null else intArrayOf(x, y, width, height)
        if (old.contentEquals(new)) return
        region = new
        DebugLog.i { "Viewer: asking for ${new?.joinToString(",") ?: "all"}" }
        val grew = new == null || old != null && !contains(old, new)
        val client = client
        if (!grew || !shown || client == null) return
        // At once, even with a request out: that one is for the old part, which may stay still and
        // never be answered. Xvnc kept what it didn't send, so this brings just what changed there.
        awaiting = true
        send { requestNow(client) }
    }

    private fun contains(outer: IntArray, inner: IntArray) =
        inner[0] >= outer[0] && inner[1] >= outer[1] &&
            inner[0] + inner[2] <= outer[0] + outer[2] && inner[1] + inner[3] <= outer[1] + outer[3]

    /** The last buttons sent: echoing a pointer move the server made keeps them as they are. */
    @Volatile private var buttons = 0
    /** Where the pointer is as far as the server knows. */
    @Volatile private var pointerX = 0
    @Volatile private var pointerY = 0

    /**
     * When the user last touched, typed or scrolled in the viewer ([android.os.SystemClock.elapsedRealtime]):
     * the idle time apps ask for ([com.garathon.flatdroid.session.bus.Portal]).
     */
    @Volatile var lastInputAt = android.os.SystemClock.elapsedRealtime()
        private set

    private fun input() {
        lastInputAt = android.os.SystemClock.elapsedRealtime()
    }

    /** The app's pointer is hidden ([RfbListener.cursorHidden]) after it had shown one ([cursorShown]). */
    @Volatile private var cursorHidden = false
    /** The app has shown a pointer since the connection began. */
    @Volatile private var cursorShown = false

    /**
     * Moves the pointer by [dx], [dy] framebuffer pixels from where the server has it (after the
     * app's own moves), inside [width] by [height], with [buttons] held.
     */
    fun pointerBy(buttons: Int, dx: Int, dy: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val wayland = waylandClient
        if (direct != null && wayland != null) {
            // Relative, so an app holding the pointer locked still gets the motion; the compositor's
            // pointer session says where it ends up.
            input()
            this.buttons = buttons
            pointerX = (pointerX + dx).coerceIn(0, width - 1)
            pointerY = (pointerY + dy).coerceIn(0, height - 1)
            send { wayland.pointerBy(buttons, dx, dy) }
            return
        }
        pointer(buttons, (pointerX + dx).coerceIn(0, width - 1), (pointerY + dy).coerceIn(0, height - 1))
    }

    fun pointer(buttons: Int, x: Int, y: Int) = display?.let { c ->
        input()
        this.buttons = buttons
        pointerX = x
        pointerY = y
        send { c.pointer(buttons, x, y) }
    }

    /** [asTyped] as in [Display.key]. */
    fun key(down: Boolean, keysym: Int, asTyped: Boolean = false) {
        input()
        if (keysym in PASTE_MODIFIERS) {
            if (down) modifiersHeld += keysym else modifiersHeld -= keysym
        } else if (down && isPaste(keysym)) {
            sink?.beforePaste()
        }
        if (Keysyms.outsideKeymap(keysym)) typed(down, keysym) else display?.let { c -> send { c.key(down, keysym, asTyped) } }
    }

    /** The app scrolls sideways only by Shift and its vertical wheel ([Toolkit.sidewaysByShift]). */
    val sidewaysByShift: Boolean get() = Toolkit.sidewaysByShift(toolkit)

    private val shift = ScrollShift { down, keysym -> display?.let { c -> send { c.key(down, keysym) } } }

    /** Shift as the next wheel notch, [sideways] or down, needs it, for an app that is [sidewaysByShift] ([ScrollShift]). */
    fun scrollShift(sideways: Boolean) = shift.notch(sideways, shiftsHeld())

    /** A scroll's [scrollShift] ended: Shift goes back to what the user holds. */
    fun scrollShiftEnd() = shift.end(shiftsHeld())

    private fun shiftsHeld() = modifiersHeld.filterTo(HashSet()) { it == Keysyms.SHIFT_L || it == Keysyms.SHIFT_R }

    /** Control and Shift keys now held, for [isPaste]. */
    private val modifiersHeld = HashSet<Int>()
    private val PASTE_MODIFIERS = setOf(Keysyms.CONTROL_L, Keysyms.CONTROL_R, Keysyms.SHIFT_L, Keysyms.SHIFT_R)

    /** [keysym] pressed now pastes: Ctrl+V (Ctrl+Shift+V in terminals) or Shift+Insert. */
    private fun isPaste(keysym: Int): Boolean =
        (keysym == 'v'.code || keysym == 'V'.code) && (Keysyms.CONTROL_L in modifiersHeld || Keysyms.CONTROL_R in modifiersHeld) ||
            keysym == Keysyms.INSERT && (Keysyms.SHIFT_L in modifiersHeld || Keysyms.SHIFT_R in modifiersHeld)

    /**
     * [keysym] as typed text: on Wayland on [WaylandClient]'s keyboard, else to the X server. In
     * the other keys' queue, so a Backspace sent before it stays before it.
     */
    fun typed(down: Boolean, keysym: Int) {
        input()
        val wayland = waylandClient?.takeIf { it.canType }
        if (wayland != null) send { wayland.key(down, keysym) } else display?.let { c -> send { c.key(down, keysym) } }
    }

    fun resize(width: Int, height: Int) {
        // Straight from the compositor: the output's mode is set directly, and the capture follows it.
        if (direct != null) return waylandClient?.outputResized(width, height) ?: Unit
        client?.let { c -> send { c.resize(width, height) } }
    }

    /**
     * The compositor says nothing when an app holding the pointer moves it (frames straight from it,
     * [WaylandFrames]): a hidden pointer is enough for a mouse to be captured ([ViewerSink.pointerLock]).
     */
    val locksOnHiddenPointer: Boolean get() = direct != null

    /** Touch scrolls go in small steps ([scrollSteps]): on Wayland, where the compositor offers a virtual pointer. */
    val scrollsInSteps: Boolean get() = waylandClient?.canScroll == true

    /**
     * The pointer follows the finger while a drag scrolls ([TouchGestures.pointerFollowsScroll]):
     * only for a Wayland app scrolling in steps. On Xwayland the pointer stays where the drag
     * started, as on X11 and on a touchpad: X11 apps there took a scroll after each pointer move as
     * none (Qt nearly every step, GTK and Firefox the first), and the scroll went to whatever the
     * pointer reached (a browser's sidebar stopped a page's scroll). So it stays for an app that is
     * [sidewaysByShift], which is an X11 one also where the session is marked Wayland.
     */
    val pointerFollowsScroll: Boolean get() = scrollsInSteps && !xwayland && !sidewaysByShift

    /**
     * What a touch scroll unit typically moves, in framebuffer pixels: a step on Wayland
     * ([WaylandClient.stepPixels]), else a wheel notch ([WHEEL_NOTCH]).
     */
    val typicalUnit: Float get() = waylandClient?.takeIf { it.canScroll }?.stepPixels ?: WHEEL_NOTCH

    /**
     * Framebuffer pixels of finger travel per touch scroll unit, down or [across]: the typical one
     * at the app's measured speed. Sideways, until measured, the speed down: most apps scroll as
     * far either way, while some scroll by a share of what they show, so less across a narrow window.
     */
    fun scrollUnit(across: Boolean): Float {
        val share = corrected[across to landscape()] ?: if (across && speedAcross.known) speedAcross.share else speed.share
        return typicalUnit * share
    }

    /**
     * The app's speed as last seen this session, a share of [typicalUnit] as [ScrollSpeed]'s, across
     * or down and in landscape or portrait. Emptied as a session opens: the next app has its own.
     */
    private val corrected = HashMap<Pair<Boolean, Boolean>, Float>()
    /** Those of [corrected] only seen on a drag's way, not measured by a whole one since. */
    private val guessed = HashSet<Pair<Boolean, Boolean>>()
    private fun landscape() = display?.framebuffer?.let { it.width > it.height } == true

    private fun scrollCorrected(across: Boolean, pixels: Float) {
        // Less than a drag going on can tell: the speed in use may well be the better one, and one
        // that a whole drag measured is, unless the app shows another view by now.
        val inUse = scrollUnit(across)
        val key = across to landscape()
        val measured = key !in guessed && (key in corrected || (if (across && speedAcross.known) speedAcross else speed).learnt)
        if (abs(pixels - inUse) < (if (measured) CORRECT_MEASURED_FROM else CORRECT_FROM) * inUse) return
        DebugLog.i { "Viewer: scroll ${if (across) "across" else "down"} corrected to %.1f px a unit".format(Locale.ROOT, pixels) }
        corrected[key] = pixels / typicalUnit
        guessed += key
        sink?.scrollCorrected(across)
    }

    /** A new touch: a drag being measured ends ([ScrollLearner.touched]). Main thread. */
    fun touchStarted() {
        learnDown.touched()
        learnAcross.touched()
    }

    /** The drag ended in a fling: it isn't measured ([ScrollLearner.flung]). Main thread. */
    fun scrollFlung() {
        learnDown.flung()
        learnAcross.flung()
    }

    /** Touch scroll units sent, [down] and [right] (signed): drags are measured for the app's speed ([ScrollLearner]). Main thread. */
    fun scrollSent(down: Int, right: Int) {
        learnDown.sent(down)
        learnAcross.sent(right)
    }

    /** One thread for the scroll measurements' searches, only while there are some. */
    private val scrollWorker = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue()) { Thread(it, "viewer-scroll") }
    private val learnDown = learner(across = false)
    private val learnAcross = learner(across = true)

    private fun learner(across: Boolean) = ScrollLearner(
        across, main, scrollWorker,
        lines = { display?.framebuffer?.let { if (across) it.width else it.height } ?: 0 },
        profile = ::profileFrame,
        decide = {
            prepareSpeed(across)
            (if (across) speedAcross else speed).measures()
        },
        // A drag's one notch sideways (or down) is a wiggle unless it is worth enough travel (a wheel notch).
        // Not more: frames not read while the content starts to move leave its lag unknown ([ScrollChain]).
        ready = { units -> units >= ScrollMeter.MIN_STEPS || units * scrollUnit(across) >= MIN_MEASURED_TRAVEL },
        perNotch = { typicalUnit * ScrollSpeed.PLAUSIBLE },
        measured = { result, profileNanos -> scrollMeasured(across, result, profileNanos) },
        recorders = { scrollRecorder?.axis(across) },
        soFar = { scrollCorrected(across, it) },
    )

    /** Debug builds: measured drags without a value kept to look at ([ScrollRecorder]), from the session's start. */
    private var scrollRecorder: ScrollRecorder? = null

    /**
     * Brings both speeds up to the frame as it is now (its orientation and size, the toolkit).
     * Called as a touch starts, before its scroll takes its step, so the first drag after a rotation
     * already scrolls at that orientation's speed; and again as a drag is measured. Main thread.
     */
    fun prepareScroll() {
        prepareSpeed(across = false)
        prepareSpeed(across = true)
    }

    private fun prepareSpeed(across: Boolean) {
        val speed = if (across) speedAcross else speed
        findToolkit()
        speed.switchesLayouts = Toolkit.scrollsByView(toolkit)
        // On Wayland only once the virtual pointer is there: until then the typical unit is a notch's.
        if (!wayland || scrollsInSteps) display?.takeIf { it.hasSize }?.framebuffer?.let {
            val waylandSteps = scrollsInSteps && !xwayland
            // In the app's own pixels: its steps follow its size at its scale, not the framebuffer's.
            val scale = waylandClient?.scale ?: 1f
            speed.setup(
                ((if (across) it.width else it.height) / scale).roundToInt(), Toolkit.heightPower(toolkit, waylandSteps) ?: 0f,
                // An app that moves the same at any height has one speed.
                landscape = it.width > it.height && Toolkit.scrollsByHeight(toolkit, waylandSteps),
            )
        }
    }

    // The app's toolkit ([Toolkit]): kept with its speeds, until read again once a session.
    private var toolkit: Toolkit? = null
    private var toolkitFrom = 0L
    private var toolkitRead = false
    /** How often it was looked for this session. */
    private var toolkitLooks = 0
    /** A frame's look. */
    private val toolkitLook = Runnable { if (toolkit == null) findToolkit(looks = TOOLKIT_LOOKS - 1) }

    /**
     * Reads the app's toolkit, once a session, at the first touch from [TOOLKIT_FIRST_MS] on (its
     * libraries may load late): an update may have changed it. Not known yet, a frame does it too.
     * Not recognised (a slow app may still be starting), the one kept stays and it is looked for
     * again later, [looks] times at most: a frame's are fewer, so a touch always has one. Main thread.
     */
    private fun findToolkit(looks: Int = TOOLKIT_LOOKS) {
        val file = scrollFile ?: return
        if (toolkitRead || toolkitLooks >= looks || android.os.SystemClock.uptimeMillis() < toolkitFrom) return
        toolkitRead = true
        toolkitLooks++
        // Not the scroll worker: a drag starting now would wait for it and give no value.
        thread(name = "viewer-toolkit", isDaemon = true) {
            val t0 = System.nanoTime()
            val found = runCatching { Toolkit.ofRunningApp() }.getOrNull()
            val tookMs = (System.nanoTime() - t0) / 1_000_000
            main.post {
                if (scrollFile !== file) return@post
                DebugLog.i { "Viewer: toolkit ${found?.key ?: "not recognised"} (read in $tookMs ms)" }
                if (found == null) {
                    toolkitRead = false
                    toolkitFrom = android.os.SystemClock.uptimeMillis() + TOOLKIT_FIRST_MS
                }
                if (found == null || found == toolkit) return@post
                val replaced = toolkit != null
                toolkit = found
                file.toolkit = found
                if (replaced) {
                    // The speeds learnt with the old toolkit are gone: start again from the new one's.
                    DebugLog.i { "Viewer: the app's toolkit changed: its scroll speeds are learnt again" }
                    learnDown.cancel()
                    learnAcross.cancel()
                    speed = loadSpeed(across = false)
                    speedAcross = loadSpeed(across = true)
                    prepareScroll()
                    sink?.scrollSpeedChanged()
                }
                startFromToolkit()
            }
        }
    }

    /** The toolkit's speeds are where the app starts on this display if it has none of its own. */
    private fun startFromToolkit() {
        val found = toolkit ?: return
        var changed = false
        for ((speed, across) in listOf(speed to false, speedAcross to true)) {
            val start = Toolkit.start(found, speedDisplay, across) ?: continue
            if (speed.known) continue
            speed.start(start, Toolkit.startLines(speedDisplay, across))
            changed = true
            DebugLog.i { "Viewer: scroll ${if (across) "across" else "down"} starts at ${found.key}'s %.2f".format(Locale.ROOT, start) }
        }
        if (changed) sink?.scrollSpeedChanged()
    }

    /** The latest frame's profile of [lines] rows (or columns [across]) into [out]; false when there is none whole of that size now. */
    private fun profileFrame(out: IntArray, across: Boolean, lines: Int, lock: Boolean): Boolean {
        val display = display ?: return false
        val frames = frames ?: return false
        fun read(): Boolean {
            val fb = display.framebuffer
            return (if (across) fb.width else fb.height) == lines && frames.profile(fb, out, across)
        }
        return if (lock) synchronized(display.frameLock) { read() } else read()
    }

    // The app's speed down and across, and where speeds are kept: by app and display.
    private var speed = ScrollSpeed()
    private var speedAcross = ScrollSpeed()
    private var scrollFile: ScrollFile? = null
    /** The display the speeds are for ([Toolkit.DISPLAYS]). */
    private var speedDisplay = "wayland"

    /**
     * A drag's measurement, down or [across] ([ScrollChain.Result], in framebuffer pixels): the
     * speed is kept for the app's next session, and the viewer's scroll follows it.
     */
    private fun scrollMeasured(across: Boolean, result: ScrollChain.Result, profileNanos: Long) {
        val way = if (across) "across" else "down"
        // A wiggle sideways in a drag down (or the other way) moves too little to find, and isn't a failure.
        val travel = result.units * scrollUnit(across)
        val tooShort = result.units < ScrollMeter.MIN_STEPS || travel < MIN_MEASURED_TRAVEL
        // One notch counts only when it moves far enough to measure exactly (a wheel notch).
        val tooCoarse = result.units < ScrollMeter.MIN_STEPS && travel < MIN_MEASURED_TRAVEL
        // A short drag that found a short move: a line off is too much of it.
        val tooSmall = result.moved != null && travel < MIN_MEASURED_TRAVEL && result.moved < MIN_MEASURED_TRAVEL
        if (result.skipped != null || (result.moved == null && tooShort) || tooCoarse || tooSmall) {
            val reason = result.skipped ?: if (tooSmall) "${result.moved} px, too little to be sure" else null
            reason?.let { DebugLog.i { "Viewer: scroll $way not measured: $it" } }
            return
        }
        val speed = if (across) speedAcross else speed
        val typical = typicalUnit
        val pixels = result.moved?.let { it.toFloat() / result.units }
        val sure = result.halves != null || (result.whole && !result.settled && !result.partial)
        // What the drag saw on its way counts more than an end that isn't sure.
        if (pixels != null && (sure || corrected[across to landscape()] == null)) corrected[across to landscape()] = pixels / typical
        if (pixels != null && sure) guessed -= across to landscape()
        speed.measured(pixels?.div(typical), sure)
        scrollFile?.let { file ->
            // Nothing measured is nothing to keep, unless a speed kept before was given up.
            if (speed.learnt || file.speed(speedDisplay, across) != null) file.put(speedDisplay, across, speed.saved())
        }
        DebugLog.i {
            val frames = result.frames.coerceAtLeast(1)
            "Viewer: scroll $way of ${result.units} units measured " +
                (pixels?.let { "%.1f px a unit".format(Locale.ROOT, it) } ?: "nothing recognisable") +
                (result.halves?.let { (a, b) -> " (halves %.1f and %.1f)".format(Locale.ROOT, a, b) } ?: "") +
                (if (result.moved == null) "" else if (result.settled) ", from where it settled" else if (result.whole) ", confirmed by its ends" else ", confirmed by its halves") +
                (if (result.partial) " (up to its last sure frame)" else "") +
                " over ${result.frames} frames (${result.wide} searched wide), %.2f ms a frame to profile, %.2f to search: %.2f times the typical unit now"
                    .format(Locale.ROOT, profileNanos / 1e6 / frames, result.searchNanos / 1e6 / frames, speed.share)
        }
        sink?.scrollSpeedChanged()
    }

    /** The app's speed on this display, down or [across]: as kept, else none yet. */
    private fun loadSpeed(across: Boolean) = ScrollSpeed(scrollFile?.speed(speedDisplay, across))

    private val OLD_SCROLL_SPEEDS = listOf("scroll-speeds.properties", "scroll-speeds-2.properties")
    /**
     * Framebuffer pixels a drag must be worth (or have moved, for a value) before its measurement
     * counts, a failure too.
     */
    private const val MIN_MEASURED_TRAVEL = 32f
    /** The toolkit is read at the first touch this long after the viewer opens. */
    private const val TOOLKIT_FIRST_MS = 5_000L
    private const val TOOLKIT_LOOKS = 3
    /** A drag going on corrects its speed when it is off by this share or more ([scrollCorrected]). */
    private const val CORRECT_FROM = 0.1f
    /** The same for a speed that a whole drag measured: early in a drag, readings are up to 30% off. */
    private const val CORRECT_MEASURED_FROM = 0.34f

    /**
     * What a wheel notch typically scrolls, in the app's pixels. Measured: a terminal about 45
     * (three lines), GTK 3 about 100 in a 1000 pixel tall window (it grows with the window),
     * browsers 115 to 120.
     */
    const val WHEEL_NOTCH = 100f

    /**
     * Scrolls [down] and [right] steps at ([x], [y]) ([WaylandClient.scroll]). In the same queue as
     * [pointer]: the pointer moved after a step must come after it.
     */
    fun scrollSteps(x: Int, y: Int, down: Int, right: Int) {
        input()
        val fb = display?.framebuffer ?: return
        val client = waylandClient ?: return
        send { client.scroll(x, y, fb.width, fb.height, down, right) }
    }

    /**
     * Edits the app's focused text field ([WaylandClient.editText]): Android's keyboard composes,
     * commits and deletes there. In the keys' queue: a key pressed between edits stays between them.
     */
    fun editText(deleteBefore: Int, deleteAfter: Int, commit: String?, preedit: String?) {
        input()
        val client = waylandClient ?: return
        send { client.editText(deleteBefore, deleteAfter, commit, preedit) }
    }

    /** A touch scroll in steps stopped. */
    fun scrollEnd() {
        val client = waylandClient ?: return
        send { client.scrollEnd() }
    }

    /** Android's clipboard has new text: announced (also to a connection still being made); read only when an app pastes. */
    @Volatile private var clipboardOffered = false
    /** Marks what the app copies on Android's clipboard, which keeps it after the session: new with each connection, so the next app is offered it. */
    var clipMark = ""
        private set
    private var wayland = false
    /** An X11 app on Xwayland ([open]'s maximizeNewWindows). */
    private var xwayland = false
    @Volatile private var waylandClient: WaylandClient? = null
    private const val CLIPBOARD_WAIT_MS = 2_000L

    /** Android's clipboard has new text, or an image in [imageTypes] (Wayland only: Xvnc's clipboard is text). */
    fun announceClipboard(imageTypes: List<String>? = null) {
        // On Wayland [WaylandClient] owns the clipboard and reads Android's text only when an app pastes.
        if (wayland) return waylandClient?.offer(imageTypes) ?: Unit
        if (imageTypes != null) return
        clipboardOffered = true
        client?.let { c -> send { c.announceClipboard() } }
    }

    /** Who gives Android's clipboard to an app pasting: nobody while the viewer is out of sight. Main thread. */
    private fun visibleSink(): ViewerSink? = sink?.takeIf { shown }

    /** Android's text for an app pasting, from [WaylandClient]'s thread (Android gives it on the main one). */
    private fun androidText(): String? = onMain { visibleSink()?.clipboardText() }

    /** The address of Android's image for an app pasting, from a paste's thread. */
    private fun androidImage(): Uri? = onMain { visibleSink()?.clipboardImageUri() }

    /** [read] on the main thread, waited for at most [CLIPBOARD_WAIT_MS]. */
    private fun <T> onMain(read: () -> T?): T? {
        val done = CountDownLatch(1)
        var value: T? = null
        main.post {
            value = read()
            done.countDown()
        }
        done.await(CLIPBOARD_WAIT_MS, TimeUnit.MILLISECONDS)
        return value
    }

    /** [close] from any thread. */
    fun closeOnMain() {
        if (Looper.myLooper() == Looper.getMainLooper()) close() else main.post(::close)
    }

    /** Ends the connection (the session ended, or a new one starts). Main thread. */
    fun close() {
        scrollFile?.save()
        val socket = socket
        this.socket = null
        client = null
        direct?.close()
        direct = null
        display = null
        frames = null
        path = null
        region = null
        clipboardOffered = false
        modifiersHeld.clear()
        waylandClient?.close()
        waylandClient = null
        wayland = false
        xwayland = false
        awaiting = false
        framePosted = false
        sender?.shutdown()
        sender = null
        learnDown.cancel()
        learnAcross.cancel()
        runCatching { socket?.shutdownInput() }
        runCatching { socket?.close() }
    }

    private fun send(action: () -> Unit) {
        val executor = sender ?: return
        runCatching { executor.execute { runCatching(action) } }
    }
}
