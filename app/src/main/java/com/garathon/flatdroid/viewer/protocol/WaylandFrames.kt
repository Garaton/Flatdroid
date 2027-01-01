package com.garathon.flatdroid.viewer.protocol

import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.garathon.flatdroid.settings.AppSettings
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.viewer.frames.SharedFrame
import com.garathon.flatdroid.viewer.frames.SharedPixels
import java.io.EOFException
import java.io.IOException

/** What [WaylandFrames] reports, on its reading thread. */
interface WaylandFramesListener {
    /** A frame was shown; [damagedBytes] of it changed. */
    fun frame(damagedBytes: Int)

    /** The output is now [width]×[height]. */
    fun resized(width: Int, height: Int)

    /** The pointer's image is empty ([hidden]: the app hid it) or not. */
    fun cursorHidden(hidden: Boolean)

    /** The pointer is at ([x], [y]) of the output. */
    fun pointerMoved(x: Int, y: Int)
}

/**
 * A Wayland session's frames straight from the compositor through `ext-image-copy-capture-v1`,
 * without a VNC server: the compositor copies what changed into shared memory ([frames]: from
 * Android 10 the viewer's own frame, before it copied out into the framebuffer) and says where;
 * that area is then shown as an RFB update's would be. Keys and the pointer go through [input]'s
 * virtual keyboard and pointer. The pointer is never drawn into the frames: a capture session of
 * its own says where it is and whether the app hid it, which is all the viewer needs of it.
 *
 * The next frame is asked for ([capture]) only after the last was shown, so the compositor never
 * writes into the frame while it is copied out, and one buffer is enough. Nothing from the
 * compositor is trusted (its socket's directory is the app's to change too): sizes are bounded, a
 * damaged area is clipped to the frame, and a message that makes no sense ends the connection.
 * Shared memory is memfd (sealed against resizing) where the kernel has it, else ashmem.
 *
 * [run] reads on the calling thread until the connection ends; [capture], [key] and [pointer] may
 * be called from any thread.
 */
class WaylandFrames(
    private val socketPath: String,
    private val memfd: Boolean,
    private val frames: SharedFrame,
    private val input: WaylandClient,
    private val listener: WaylandFramesListener,
) : Display {
    override val frameLock = Any()
    @Volatile override var framebuffer = Framebuffer(1, 1, keepPixels = false)
        private set
    @Volatile override var hasSize = false
        private set

    private val socket = LocalSocket()
    /** Every write and the state they depend on. */
    private val lock = Any()
    @Volatile private var closed = false

    // Under [lock].
    private var nextId = FIRST_ID
    /**
     * IDs the compositor deleted ([DISPLAY_DELETE_ID]), used again as libwayland does: each frame
     * takes one, and the compositor's table of a client's objects grows with every new ID.
     */
    private val freeIds = ArrayDeque<Int>()
    private var sync = 0
    private var shmName = 0
    private var outputName = 0
    private var seatName = 0
    private var managerName = 0
    private var sourcesName = 0
    private var shm = 0
    private var output = 0
    private var manager = 0
    private var session = 0
    private var pool = 0
    private var buffer = 0
    private var bufferWidth = 0
    private var bufferHeight = 0
    /** The size and format offered for the next buffer: XBGR8888 if it is, else XRGB8888; 0 for neither. */
    private var offeredWidth = 0
    private var offeredHeight = 0
    private var offeredFormat = 0
    private var bufferFormat = 0
    /** The frame being captured, 0 for none. */
    private var frame = 0
    /** A capture was asked for before there was a buffer for it. */
    private var wanted = false
    /** The buffer is new: all of it counts as changed. */
    private var fresh = true
    private var damageLeft = 0
    private var damageTop = 0
    private var damageRight = 0
    private var damageBottom = 0
    private val cursor = Cursor()
    private var seat = 0
    private var source = 0

    /** Reads until the connection ends; throws [EOFException] when the compositor stops the capture. */
    fun run() {
        socket.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
        synchronized(lock) {
            send(WaylandWire.message(DISPLAY, DISPLAY_GET_REGISTRY, REGISTRY))
            sync = id()
            send(WaylandWire.message(DISPLAY, DISPLAY_SYNC, sync))
        }
        val data = ByteArray(BUFFER)
        var length = 0
        val stream = socket.inputStream
        try {
            while (!closed) {
                val got = stream.read(data, length, data.size - length)
                if (got < 0) throw EOFException()
                // The compositor sends no descriptors this client asks for: any it sends are closed.
                socket.ancillaryFileDescriptors?.forEach { runCatching { android.system.Os.close(it) } }
                length += got
                val (events, used) = WaylandWire.parse(data, length)
                System.arraycopy(data, used, data, 0, length - used)
                length -= used
                if (length == data.size) throw IOException("Wayland message too long")
                for (event in events) handle(event)
            }
        } finally {
            synchronized(lock) { cursor.release() }
        }
    }

    /** Asks for the next frame, once the last was shown. */
    fun capture() = synchronized(lock) {
        if (closed || frame != 0) return@synchronized
        if (buffer == 0) {
            wanted = true
            return@synchronized
        }
        startFrame()
    }

    override fun key(down: Boolean, keysym: Int, asTyped: Boolean) {
        input.key(down, keysym, asTyped)
    }

    override fun pointer(buttons: Int, x: Int, y: Int) {
        val fb = framebuffer
        input.pointer(buttons, x, y, fb.width, fb.height)
    }

    fun close() {
        closed = true
        runCatching { socket.shutdownInput() }
        runCatching { socket.shutdownOutput() }
        runCatching { socket.close() }
    }

    private fun handle(event: WaylandWire.Event) = synchronized(lock) {
        when (event.target) {
            DISPLAY -> when (event.opcode) {
                DISPLAY_ERROR -> {
                    val target = event.int()
                    val code = event.int()
                    throw IOException("Wayland error $code on $target: ${event.string()}")
                }
                // Only IDs this client handed out, and only once each.
                DISPLAY_DELETE_ID -> event.int().takeIf { it in FIRST_ID until nextId && it !in freeIds }?.let(freeIds::addLast)
            }
            REGISTRY -> if (event.opcode == REGISTRY_GLOBAL) {
                val name = event.int()
                when (event.string()) {
                    "wl_shm" -> shmName = name
                    "wl_output" -> if (outputName == 0) outputName = name
                    "wl_seat" -> if (seatName == 0) seatName = name
                    MANAGER -> managerName = name
                    SOURCES -> sourcesName = name
                }
            }
            sync -> if (sync != 0) {
                sync = 0
                bind()
            }
            seat -> if (seat != 0 && event.opcode == SEAT_CAPABILITIES && event.int() and CAPABILITY_POINTER != 0) followPointer()
            session -> if (session != 0) sessionEvent(event)
            frame -> if (frame != 0) frameEvent(event)
            cursor.session -> if (cursor.session != 0) cursorEvent(event)
            cursor.capture -> if (cursor.capture != 0) cursorCaptureEvent(event)
            cursor.frame -> if (cursor.frame != 0) cursorFrameEvent(event)
            else -> Unit // the output's, the shared memory's, the buffers': nothing needed
        }
    }

    private fun bind() {
        if (shmName == 0 || outputName == 0) throw IOException("the compositor offers no shared memory or output")
        if (managerName == 0 || sourcesName == 0) throw IOException("the compositor has no ext-image-copy-capture")
        shm = id().also { bind(shmName, "wl_shm", 1, it) }
        output = id().also { bind(outputName, "wl_output", 1, it) }
        manager = id().also { bind(managerName, MANAGER, 1, it) }
        val sources = id().also { bind(sourcesName, SOURCES, 1, it) }
        source = id()
        send(WaylandWire.message(sources, SOURCES_CREATE_SOURCE, source, output))
        session = id()
        // No options: the pointer isn't painted into the frames.
        send(WaylandWire.message(manager, MANAGER_CREATE_SESSION, session, source, 0))
        // The pointer is followed once the seat has one ([followPointer]): its capabilities come first.
        if (seatName != 0) seat = id().also { bind(seatName, "wl_seat", 1, it) }
    }

    /** The seat has a pointer (the input client's virtual one): its own capture session, once. */
    private fun followPointer() {
        if (cursor.session != 0) return
        val pointer = id()
        send(WaylandWire.message(seat, SEAT_GET_POINTER, pointer))
        cursor.session = id()
        send(WaylandWire.message(manager, MANAGER_CREATE_POINTER_CURSOR_SESSION, cursor.session, source, pointer))
        cursor.capture = id()
        send(WaylandWire.message(cursor.session, CURSOR_GET_CAPTURE_SESSION, cursor.capture))
    }

    private fun sessionEvent(event: WaylandWire.Event) {
        when (event.opcode) {
            SESSION_BUFFER_SIZE -> {
                offeredWidth = event.int()
                offeredHeight = event.int()
            }
            SESSION_SHM_FORMAT -> {
                val format = event.int()
                if (format == FORMAT_XBGR8888 || format == FORMAT_XRGB8888 && offeredFormat == 0) offeredFormat = format
            }
            SESSION_DONE -> {
                if (offeredFormat == 0) throw IOException("the compositor offers neither XBGR8888 nor XRGB8888 frames")
                if (offeredWidth != bufferWidth || offeredHeight != bufferHeight || offeredFormat != bufferFormat) {
                    makeBuffer(offeredWidth, offeredHeight, offeredFormat)
                }
                offeredFormat = 0
                if (wanted && frame == 0) startFrame()
            }
            SESSION_STOPPED -> throw EOFException()
        }
    }

    /** The next capture, in one write with the end of the frame before it. */
    private fun startFrame() {
        wanted = false
        val done = ended
        ended = 0
        frame = id()
        send(
            listOfNotNull(
                if (done != 0) WaylandWire.message(done, FRAME_DESTROY) else null,
                WaylandWire.message(session, SESSION_CREATE_FRAME, frame),
                WaylandWire.message(frame, FRAME_ATTACH_BUFFER, buffer),
                if (fresh) WaylandWire.message(frame, FRAME_DAMAGE_BUFFER, 0, 0, bufferWidth, bufferHeight) else null,
                WaylandWire.message(frame, FRAME_CAPTURE),
            ).reduce(ByteArray::plus),
        )
    }

    /** The frame that is ready, until [startFrame] ends it. */
    private var ended = 0

    private fun frameEvent(event: WaylandWire.Event) {
        when (event.opcode) {
            FRAME_DAMAGE -> damage(event.int(), event.int(), event.int(), event.int())
            FRAME_READY -> ready()
            FRAME_FAILED -> {
                val reason = event.int()
                send(WaylandWire.message(frame, FRAME_DESTROY))
                frame = 0
                if (reason == FAILED_STOPPED) throw EOFException()
                // Buffer constraints changed (a new size): the session's done came first with the new
                // ones, so the next capture has its buffer.
                if (reason != FAILED_BUFFER_CONSTRAINTS) DebugLog.i { "Wayland frames: a capture failed ($reason)" }
                listener.frame(0)
            }
        }
    }

    private fun damage(x: Int, y: Int, width: Int, height: Int) {
        // Clipped to the frame; a negative size is nothing.
        val left = x.coerceIn(0, bufferWidth)
        val top = y.coerceIn(0, bufferHeight)
        val right = (x.toLong() + width).coerceIn(left.toLong(), bufferWidth.toLong()).toInt()
        val bottom = (y.toLong() + height).coerceIn(top.toLong(), bufferHeight.toLong()).toInt()
        if (right <= left || bottom <= top) return
        if (damageRight <= damageLeft) {
            damageLeft = left; damageTop = top; damageRight = right; damageBottom = bottom
        } else {
            damageLeft = minOf(damageLeft, left); damageTop = minOf(damageTop, top)
            damageRight = maxOf(damageRight, right); damageBottom = maxOf(damageBottom, bottom)
        }
    }

    private fun ready() {
        ended = frame
        frame = 0
        if (fresh) {
            fresh = false
            damageLeft = 0; damageTop = 0; damageRight = bufferWidth; damageBottom = bufferHeight
        }
        val bytes = (damageRight - damageLeft).coerceAtLeast(0) * (damageBottom - damageTop).coerceAtLeast(0) * BYTES_PER_PIXEL
        if (bytes > 0) {
            if (frames.keepsPixels) synchronized(frameLock) { frames.posted(framebuffer, damageLeft, damageTop, damageRight, damageBottom) }
            else frames.posted(framebuffer, damageLeft, damageTop, damageRight, damageBottom)
        }
        damageLeft = 0; damageTop = 0; damageRight = 0; damageBottom = 0
        listener.frame(bytes)
    }

    /** A new shared buffer of [width]×[height], all black, which is [frames]' frame from now on. */
    private fun makeBuffer(width: Int, height: Int, format: Int) {
        if (width <= 0 || height <= 0 || width > MAX_SCREEN || height > MAX_SCREEN) throw IOException("screen size ${width}x$height")
        if (buffer != 0) send(WaylandWire.message(buffer, BUFFER_DESTROY))
        if (pool != 0) send(WaylandWire.message(pool, POOL_DESTROY))
        val resized = width != bufferWidth || height != bufferHeight
        synchronized(frameLock) {
            frames.share(width, height, memfd, bgra = format == FORMAT_XRGB8888).use { fd ->
                pool = id()
                sendWithFd(WaylandWire.message(shm, SHM_CREATE_POOL, pool, width * height * BYTES_PER_PIXEL), fd)
            }
            buffer = id()
            send(WaylandWire.message(pool, POOL_CREATE_BUFFER, buffer, 0, width, height, width * BYTES_PER_PIXEL, format))
            bufferWidth = width
            bufferHeight = height
            bufferFormat = format
            framebuffer = Framebuffer(width, height, keepPixels = frames.keepsPixels)
            hasSize = true
        }
        fresh = true
        DebugLog.i { "Wayland frames: ${width}x$height" }
        if (resized) listener.resized(width, height)
    }

    /**
     * The pointer's capture session. The compositor says the pointer left when the app hides it (the
     * virtual pointer never leaves the output), and entered when it shows one again; the image only
     * tells an empty one (an app's blank pointer, as X11 apps hide theirs) from one with pixels. Its
     * position comes as it moves. Captures follow each other: one ends when the image changes.
     */
    private class Cursor {
        var session = 0
        var capture = 0
        var frame = 0
        var pool = 0
        var buffer = 0
        var width = 0
        var height = 0
        var offeredWidth = 0
        var offeredHeight = 0
        var argb = false
        /** The image's shared memory, mapped here; 0 for none. */
        var pixels = 0L
        /** Shown on the output: false after leave (hidden), so the image tells nothing then. */
        var inside = false
        /** The last image captured was empty. */
        var empty = false
        /** The last hidden or shown reported; null before the first. */
        var hidden: Boolean? = null

        fun release() {
            if (pixels != 0L) SharedPixels.unmap(pixels, width.toLong() * height * BYTES_PER_PIXEL)
            pixels = 0L
        }
    }

    private fun cursorEvent(event: WaylandWire.Event) {
        when (event.opcode) {
            CURSOR_ENTER -> {
                cursor.inside = true
                reportCursor(hidden = cursor.empty)
            }
            CURSOR_LEAVE -> {
                cursor.inside = false
                reportCursor(hidden = true)
            }
            CURSOR_POSITION -> listener.pointerMoved(event.int().coerceIn(0, bufferWidth), event.int().coerceIn(0, bufferHeight))
        }
    }

    private fun cursorCaptureEvent(event: WaylandWire.Event) {
        when (event.opcode) {
            SESSION_BUFFER_SIZE -> {
                cursor.offeredWidth = event.int()
                cursor.offeredHeight = event.int()
            }
            SESSION_SHM_FORMAT -> if (event.int() == FORMAT_ARGB8888) cursor.argb = true
            SESSION_DONE -> {
                if (!cursor.argb) {
                    DebugLog.i("Wayland frames: no ARGB8888 pointer images, so no hidden pointer")
                    return
                }
                val width = cursor.offeredWidth
                val height = cursor.offeredHeight
                if (width <= 0 || height <= 0 || width > MAX_CURSOR || height > MAX_CURSOR) {
                    // No image at all.
                    cursor.empty = true
                    if (cursor.inside) reportCursor(hidden = true)
                    return
                }
                if (width != cursor.width || height != cursor.height || cursor.buffer == 0 || cursor.pixels == 0L) makeCursorBuffer(width, height)
                if (cursor.frame == 0) startCursorFrame()
            }
            SESSION_STOPPED -> {
                cursor.capture = 0
                cursor.release()
            }
        }
    }

    private fun makeCursorBuffer(width: Int, height: Int) {
        if (cursor.buffer != 0) send(WaylandWire.message(cursor.buffer, BUFFER_DESTROY))
        if (cursor.pool != 0) send(WaylandWire.message(cursor.pool, POOL_DESTROY))
        cursor.release()
        val size = width.toLong() * height * BYTES_PER_PIXEL
        val (fd, pixels) = SharedPixels.map(size, memfd) ?: throw IOException("no shared memory for the pointer")
        cursor.pixels = pixels
        cursor.width = width
        cursor.height = height
        fd.use {
            cursor.pool = id()
            sendWithFd(WaylandWire.message(shm, SHM_CREATE_POOL, cursor.pool, size.toInt()), it)
        }
        cursor.buffer = id()
        send(WaylandWire.message(cursor.pool, POOL_CREATE_BUFFER, cursor.buffer, 0, width, height, width * BYTES_PER_PIXEL, FORMAT_ARGB8888))
    }

    private fun startCursorFrame() {
        cursor.frame = id()
        send(WaylandWire.message(cursor.capture, SESSION_CREATE_FRAME, cursor.frame))
        send(WaylandWire.message(cursor.frame, FRAME_ATTACH_BUFFER, cursor.buffer))
        send(WaylandWire.message(cursor.frame, FRAME_DAMAGE_BUFFER, 0, 0, cursor.width, cursor.height))
        send(WaylandWire.message(cursor.frame, FRAME_CAPTURE))
    }

    private fun cursorFrameEvent(event: WaylandWire.Event) {
        when (event.opcode) {
            FRAME_READY -> {
                send(WaylandWire.message(cursor.frame, FRAME_DESTROY))
                cursor.frame = 0
                if (cursor.pixels != 0L) {
                    cursor.empty = !SharedPixels.anyOpaque(cursor.pixels, cursor.width.toLong() * cursor.height * BYTES_PER_PIXEL)
                    if (cursor.inside) reportCursor(hidden = cursor.empty)
                }
                startCursorFrame()
            }
            FRAME_FAILED -> {
                send(WaylandWire.message(cursor.frame, FRAME_DESTROY))
                cursor.frame = 0
                if (event.int() == FAILED_STOPPED) {
                    cursor.release()
                    return
                }
                // A new image size: the session's done came first (wlroots fails the waiting frame
                // only at the next image), so the buffer already has it and the next frame starts
                // now; otherwise the done that follows starts it.
                if (cursor.capture != 0 && cursor.pixels != 0L) startCursorFrame()
            }
        }
    }

    private fun reportCursor(hidden: Boolean) {
        if (cursor.hidden == hidden) return
        cursor.hidden = hidden
        listener.cursorHidden(hidden)
    }

    private fun bind(name: Int, type: String, version: Int, id: Int) =
        send(WaylandWire.message(REGISTRY, REGISTRY_BIND, name, type, version, id))

    private fun id() = freeIds.removeLastOrNull() ?: nextId++

    /**
     * A write that fails (the compositor closed the connection) is left to the reading, which then
     * gets the compositor's reason (its error event) or the end of the connection.
     */
    private fun send(bytes: ByteArray) {
        try {
            socket.outputStream.write(bytes)
        } catch (e: IOException) {
            if (!closed) DebugLog.i { "Wayland frames: ${e.message}" }
        }
    }

    private fun sendWithFd(bytes: ByteArray, fd: android.os.ParcelFileDescriptor) {
        socket.setFileDescriptorsForSend(arrayOf(fd.fileDescriptor))
        send(bytes)
        // It would go with every later message too.
        socket.setFileDescriptorsForSend(null)
    }

    private companion object {
        const val BUFFER = 64 * 1024
        const val BYTES_PER_PIXEL = 4
        /** Wider or taller than this isn't a screen: the largest size the app's settings offer, as for RFB. */
        const val MAX_SCREEN = AppSettings.MAX_SIZE
        /** Larger than this isn't a pointer. */
        const val MAX_CURSOR = 512
        /** wl_shm's formats: XBGR8888 (bytes red, green, blue, unused, as the surface's buffers are) by its DRM code. */
        const val FORMAT_XBGR8888 = 0x34324258
        /** XRGB8888 (bytes blue, green, red, unused) and ARGB8888 (the pointer's): wl_shm's own codes. */
        const val FORMAT_XRGB8888 = 1
        const val FORMAT_ARGB8888 = 0

        const val DISPLAY = 1
        const val REGISTRY = 2
        const val FIRST_ID = 3
        const val DISPLAY_SYNC = 0
        const val DISPLAY_GET_REGISTRY = 1
        const val DISPLAY_ERROR = 0
        const val DISPLAY_DELETE_ID = 1
        const val REGISTRY_BIND = 0
        const val REGISTRY_GLOBAL = 0
        const val SEAT_GET_POINTER = 0
        const val SEAT_CAPABILITIES = 0
        const val CAPABILITY_POINTER = 1

        const val SHM_CREATE_POOL = 0
        const val POOL_CREATE_BUFFER = 0
        const val POOL_DESTROY = 1
        const val BUFFER_DESTROY = 0

        const val MANAGER = "ext_image_copy_capture_manager_v1"
        const val SOURCES = "ext_output_image_capture_source_manager_v1"
        const val SOURCES_CREATE_SOURCE = 0
        const val MANAGER_CREATE_SESSION = 0
        const val MANAGER_CREATE_POINTER_CURSOR_SESSION = 1
        const val SESSION_CREATE_FRAME = 0
        const val SESSION_BUFFER_SIZE = 0
        const val SESSION_SHM_FORMAT = 1
        const val SESSION_DONE = 4
        const val SESSION_STOPPED = 5
        const val FRAME_DESTROY = 0
        const val FRAME_ATTACH_BUFFER = 1
        const val FRAME_DAMAGE_BUFFER = 2
        const val FRAME_CAPTURE = 3
        const val FRAME_DAMAGE = 1
        const val FRAME_READY = 3
        const val FRAME_FAILED = 4
        const val FAILED_BUFFER_CONSTRAINTS = 1
        const val FAILED_STOPPED = 2
        const val CURSOR_GET_CAPTURE_SESSION = 1
        const val CURSOR_ENTER = 0
        const val CURSOR_LEAVE = 1
        const val CURSOR_POSITION = 2
    }
}
