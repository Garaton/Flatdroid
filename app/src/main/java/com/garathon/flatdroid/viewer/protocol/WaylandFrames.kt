package com.garathon.flatdroid.viewer.protocol

import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.viewer.frames.SharedFrame
import java.io.EOFException
import java.io.IOException

/**
 * A Wayland session's frames straight from the compositor, without a VNC server: the compositor
 * copies what changed into shared memory ([frames]: from Android 10 the viewer's own frame, before
 * it copied out into the framebuffer), and says where; that area is then shown as an RFB update's
 * would be. Through `ext-image-copy-capture-v1`
 * ([extCapture]) or `wlr-screencopy-unstable-v1` with damage. Keys and the pointer go through
 * [input]'s virtual keyboard and pointer. (verify: prototype, measured against wayvnc.)
 *
 * The next frame is asked for ([capture]) only after the last was posted, so the compositor never
 * writes into the frame while it is copied out, and one buffer is enough. Nothing from the
 * compositor is trusted (its socket's directory is the app's to change too): sizes are bounded, a
 * damaged area is clipped to the frame, and a message that makes no sense ends the connection.
 *
 * [run] reads on the calling thread until the connection ends; [capture], [key] and [pointer] may
 * be called from any thread.
 */
class WaylandFrames(
    private val socketPath: String,
    private val extCapture: Boolean,
    private val memfd: Boolean,
    private val frames: SharedFrame,
    private val input: WaylandClient,
    /** A frame was posted (reading thread). */
    private val onFrame: (damagedBytes: Int) -> Unit,
) : Display {
    override val frameLock = Any()
    @Volatile override var framebuffer = Framebuffer(1, 1, keepPixels = false)
        private set
    /** Which protocol, for the log. */
    val name get() = if (extCapture) "labwc (ext-image-copy-capture, ${if (memfd) "memfd" else "ashmem"})" else "labwc (wlr-screencopy, ${if (memfd) "memfd" else "ashmem"})"

    private val socket = LocalSocket()
    /** Every write and the state they depend on. */
    private val lock = Any()
    @Volatile private var closed = false

    // Under [lock].
    private var nextId = FIRST_ID
    private var sync = 0
    private var shmName = 0
    private var outputName = 0
    private var extManagerName = 0
    private var extSourcesName = 0
    private var wlrManagerName = 0
    private var shm = 0
    private var output = 0
    private var manager = 0
    private var session = 0
    private var pool = 0
    private var buffer = 0
    private var bufferWidth = 0
    private var bufferHeight = 0
    /** The size and formats offered for the next buffer. */
    private var offeredWidth = 0
    private var offeredHeight = 0
    /** The format offered for the next buffer: XBGR8888 if it is, else XRGB8888; 0 for neither. */
    private var offeredFormat = 0
    private var offeredStride = 0
    /** The buffer's format. */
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
    }

    /** Asks for the next frame, once the last was posted. */
    fun capture() = synchronized(lock) {
        if (closed || frame != 0) return@synchronized
        if (buffer == 0 && !extCapture && manager != 0) return@synchronized startWlr()
        if (buffer == 0) {
            wanted = true
            return@synchronized
        }
        wanted = false
        if (extCapture) {
            frame = id()
            send(WaylandWire.message(session, SESSION_CREATE_FRAME, frame))
            send(WaylandWire.message(frame, FRAME_ATTACH_BUFFER, buffer))
            if (fresh) send(WaylandWire.message(frame, FRAME_DAMAGE_BUFFER, 0, 0, bufferWidth, bufferHeight))
            send(WaylandWire.message(frame, FRAME_CAPTURE))
        } else {
            startWlr()
        }
    }

    override fun key(down: Boolean, keysym: Int) {
        input.key(down, keysym)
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
            DISPLAY -> if (event.opcode == DISPLAY_ERROR) {
                val target = event.int()
                val code = event.int()
                throw IOException("Wayland error $code on $target: ${event.string()}")
            }
            REGISTRY -> if (event.opcode == REGISTRY_GLOBAL) {
                val name = event.int()
                when (event.string()) {
                    "wl_shm" -> shmName = name
                    "wl_output" -> if (outputName == 0) outputName = name
                    EXT_MANAGER -> extManagerName = name
                    EXT_SOURCES -> extSourcesName = name
                    WLR_MANAGER -> wlrManagerName = name
                }
            }
            sync -> if (sync != 0) {
                sync = 0
                bind()
            }
            session -> if (session != 0) sessionEvent(event)
            frame -> if (frame != 0) frameEvent(event)
            else -> Unit // the output's, the shared memory's, the buffer's: nothing needed
        }
    }

    private fun bind() {
        if (shmName == 0 || outputName == 0) throw IOException("the compositor offers no shared memory or output")
        shm = id().also { bind(shmName, "wl_shm", 1, it) }
        output = id().also { bind(outputName, "wl_output", 1, it) }
        if (extCapture) {
            if (extManagerName == 0 || extSourcesName == 0) throw IOException("the compositor has no ext-image-copy-capture")
            manager = id().also { bind(extManagerName, EXT_MANAGER, 1, it) }
            val sources = id().also { bind(extSourcesName, EXT_SOURCES, 1, it) }
            val source = id()
            send(WaylandWire.message(sources, SOURCES_CREATE_SOURCE, source, output))
            session = id()
            // No options: the pointer isn't painted into the frames.
            send(WaylandWire.message(manager, MANAGER_CREATE_SESSION, session, source, 0))
        } else {
            if (wlrManagerName == 0) throw IOException("the compositor has no wlr-screencopy")
            manager = id().also { bind(wlrManagerName, WLR_MANAGER, WLR_VERSION, it) }
            if (wanted) startWlr()
        }
    }

    private fun sessionEvent(event: WaylandWire.Event) {
        when (event.opcode) {
            SESSION_BUFFER_SIZE -> {
                offeredWidth = event.int()
                offeredHeight = event.int()
            }
            SESSION_SHM_FORMAT -> offer(event.int())
            SESSION_DONE -> {
                if (offeredFormat == 0) throw IOException("the compositor offers neither XBGR8888 nor XRGB8888 frames")
                if (offeredWidth != bufferWidth || offeredHeight != bufferHeight || offeredFormat != bufferFormat) makeBuffer(offeredWidth, offeredHeight, offeredFormat)
                offeredFormat = 0
                if (wanted && frame == 0) {
                    wanted = false
                    // As capture(), already under the lock.
                    frame = id()
                    send(WaylandWire.message(session, SESSION_CREATE_FRAME, frame))
                    send(WaylandWire.message(frame, FRAME_ATTACH_BUFFER, buffer))
                    send(WaylandWire.message(frame, FRAME_DAMAGE_BUFFER, 0, 0, bufferWidth, bufferHeight))
                    send(WaylandWire.message(frame, FRAME_CAPTURE))
                }
            }
            SESSION_STOPPED -> throw EOFException()
        }
    }

    private fun frameEvent(event: WaylandWire.Event) {
        if (extCapture) {
            when (event.opcode) {
                FRAME_DAMAGE -> damage(event.int(), event.int(), event.int(), event.int())
                FRAME_READY -> ready()
                FRAME_FAILED -> {
                    val reason = event.int()
                    send(WaylandWire.message(frame, FRAME_DESTROY))
                    frame = 0
                    if (reason == FAILED_STOPPED) throw EOFException()
                    // Buffer constraints changed: the session's done came first with the new ones.
                    DebugLog.i { "Wayland frames: a capture failed ($reason)" }
                    onFrame(0)
                }
            }
        } else {
            when (event.opcode) {
                WLR_BUFFER -> {
                    val format = event.int()
                    val width = event.int()
                    val height = event.int()
                    val stride = event.int()
                    val before = offeredFormat
                    offer(format)
                    if (offeredFormat != before) {
                        offeredWidth = width
                        offeredHeight = height
                        offeredStride = stride
                    }
                }
                WLR_BUFFER_DONE -> {
                    val format = offeredFormat
                    if (format == 0) throw IOException("the compositor offers neither XBGR8888 nor XRGB8888 frames")
                    offeredFormat = 0
                    if (offeredStride != offeredWidth * BYTES_PER_PIXEL) throw IOException("unexpected stride $offeredStride")
                    if (offeredWidth != bufferWidth || offeredHeight != bufferHeight || format != bufferFormat) makeBuffer(offeredWidth, offeredHeight, format)
                    send(WaylandWire.message(frame, WLR_COPY_WITH_DAMAGE, buffer))
                }
                WLR_DAMAGE -> damage(event.int(), event.int(), event.int(), event.int())
                WLR_READY -> ready()
                WLR_FAILED -> {
                    send(WaylandWire.message(frame, WLR_DESTROY))
                    frame = 0
                    DebugLog.i("Wayland frames: a capture failed")
                    onFrame(0)
                }
            }
        }
    }

    /** A shared-memory format offered: XBGR8888 is the surface's own order, XRGB8888 is shown as BGRA. */
    private fun offer(format: Int) {
        if (format == FORMAT_XBGR8888 || format == FORMAT_XRGB8888 && offeredFormat == 0) offeredFormat = format
    }

    private fun startWlr() {
        wanted = false
        frame = id()
        send(WaylandWire.message(manager, WLR_CAPTURE_OUTPUT, frame, 0, output))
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
        send(WaylandWire.message(frame, if (extCapture) FRAME_DESTROY else WLR_DESTROY))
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
        onFrame(bytes)
    }

    /** A new shared buffer of [width]×[height], all black, which is [frames]' frame from now on. */
    private fun makeBuffer(width: Int, height: Int, format: Int) {
        if (width <= 0 || height <= 0 || width > MAX_SCREEN || height > MAX_SCREEN) throw IOException("screen size ${width}x$height")
        if (buffer != 0) send(WaylandWire.message(buffer, BUFFER_DESTROY))
        if (pool != 0) send(WaylandWire.message(pool, POOL_DESTROY))
        val size = width * height * BYTES_PER_PIXEL
        synchronized(frameLock) {
            frames.share(width, height, memfd, bgra = format == FORMAT_XRGB8888).use { fd ->
                pool = id()
                socket.setFileDescriptorsForSend(arrayOf(fd.fileDescriptor))
                send(WaylandWire.message(shm, SHM_CREATE_POOL, pool, size))
                // It would go with every later message too.
                socket.setFileDescriptorsForSend(null)
            }
            buffer = id()
            send(WaylandWire.message(pool, POOL_CREATE_BUFFER, buffer, 0, width, height, width * BYTES_PER_PIXEL, format))
            bufferWidth = width
            bufferHeight = height
            bufferFormat = format
            framebuffer = Framebuffer(width, height, keepPixels = frames.keepsPixels)
        }
        fresh = true
        DebugLog.i { "Wayland frames: ${width}x$height ${if (format == FORMAT_XRGB8888) "XRGB8888" else "XBGR8888"} through ${if (memfd) "memfd" else "ashmem"}" }
    }

    private fun bind(name: Int, type: String, version: Int, id: Int) =
        send(WaylandWire.message(REGISTRY, REGISTRY_BIND, name, type, version, id))

    private fun id() = nextId++

    private fun send(bytes: ByteArray) {
        socket.outputStream.write(bytes)
    }

    private companion object {
        const val BUFFER = 64 * 1024
        const val BYTES_PER_PIXEL = 4
        /** Wider or taller than this isn't a screen. */
        const val MAX_SCREEN = 8192
        /** wl_shm's formats, which both protocols name: XBGR8888 (bytes red, green, blue, unused, as the surface's buffers are) by its DRM code. */
        const val FORMAT_XBGR8888 = 0x34324258
        /** XRGB8888 (bytes blue, green, red, unused): wl_shm's own code. */
        const val FORMAT_XRGB8888 = 1
        const val DISPLAY = 1
        const val REGISTRY = 2
        const val FIRST_ID = 3
        const val DISPLAY_SYNC = 0
        const val DISPLAY_GET_REGISTRY = 1
        const val DISPLAY_ERROR = 0
        const val REGISTRY_BIND = 0
        const val REGISTRY_GLOBAL = 0

        const val SHM_CREATE_POOL = 0
        const val POOL_CREATE_BUFFER = 0
        const val POOL_DESTROY = 1
        const val BUFFER_DESTROY = 0

        const val EXT_MANAGER = "ext_image_copy_capture_manager_v1"
        const val EXT_SOURCES = "ext_output_image_capture_source_manager_v1"
        const val SOURCES_CREATE_SOURCE = 0
        const val MANAGER_CREATE_SESSION = 0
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
        const val FAILED_STOPPED = 2

        const val WLR_MANAGER = "zwlr_screencopy_manager_v1"
        /** copy_with_damage and buffer_done. */
        const val WLR_VERSION = 3
        const val WLR_CAPTURE_OUTPUT = 0
        const val WLR_COPY_WITH_DAMAGE = 2
        const val WLR_DESTROY = 1
        const val WLR_BUFFER = 0
        const val WLR_READY = 2
        const val WLR_FAILED = 3
        const val WLR_DAMAGE = 4
        const val WLR_BUFFER_DONE = 6
    }
}
