package com.garathon.flatdroid.viewer.frames

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.LocalSocket
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceView
import androidx.annotation.RequiresApi
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.viewer.ViewerDebug
import com.garathon.flatdroid.viewer.input.ScrollMeter
import com.garathon.flatdroid.viewer.protocol.Framebuffer
import com.garathon.flatdroid.viewer.protocol.PixelSink
import com.garathon.flatdroid.viewer.protocol.RfbClient
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * Pixels read from the socket straight into one frame in native memory (native/fdview/fdview.c), and
 * each update's changed area copied from there into the next buffer of a surface's queue, which
 * Android's compositor shows as it is, placed and scaled by the compositor: no copy into a bitmap,
 * no upload and no drawing in the app (less CPU than drawing hardware buffers). The queue paces the copies, copies forward what an update left
 * alone, and is ordinary rendering to Android, so the system's frame-based CPU boosts still see
 * the app working (frames handed to the compositor without a queue lost them: measured, the
 * session's processes moved to slow cores). Nothing is shown until [useSurface]. Android 10 and later.
 *
 * From Android 11 the surface asks for [frameRate]: a display that lowers its refresh when not
 * touched (to 60 on a 120 Hz one) otherwise caps updates there. Android counts the request only
 * while the surface gets frames, so a still picture keeps the slower refresh (verify both on such
 * a display).
 */
@RequiresApi(Build.VERSION_CODES.Q)
class NativeFrames private constructor(
    private val descriptor: ParcelFileDescriptor?,
    private val frameRate: Int,
) : PixelSink, FrameDrawer, SharedFrame {
    /** The connection read from; -1 for frames the compositor copies into shared memory ([share]). */
    private val fd = descriptor?.fd ?: -1

    override val input = object : InputStream() {
        // The buffer is the frame's own (one per connection); 0 once the connection ended.
        override fun read() = frame.let { if (it == 0L) -1 else readByte(fd, it) }
        override fun read(b: ByteArray, off: Int, len: Int) = frame.let { if (it == 0L) -1 else readBytes(fd, it, b, off, len) }
    }

    /** The frame (native); 0 once the connection ended. Released on the main thread. */
    @Volatile private var frame = create().also { if (it == 0L) throw IOException("no memory for the frame") }
    private var width = 0
    private var height = 0
    /** Between [begin] and [end]: the frame is being written (under [RfbClient.frameLock]). */
    private var updating = false
    /** What the update being read changed: left, top, right, bottom; empty when right is 0. */
    private val changed = Rect()
    private val posting = Rect()
    private val postMeter = ViewerDebug.postMeter()

    // Main thread: the surface frames are shown on, and where it was put.
    private var control: SurfaceControl? = null
    private var surface: Surface? = null
    private val placed = RectF()
    private var placedWidth = 0
    private var placedHeight = 0
    private val placing = SurfaceControl.Transaction()
    private val source = Rect()
    private val rounded = Rect()

    /** The connection ended (reading thread). */
    override fun close() {
        runCatching { descriptor?.close() }
        Handler(Looper.getMainLooper()).post {
            useSurface(null)
            val handle = frame
            frame = 0L
            if (handle != 0L) destroy(handle)
        }
    }

    override fun begin(width: Int, height: Int) {
        if (width != this.width || height != this.height) {
            if (!resize(frame, width, height)) throw IOException("no memory for a ${width}x$height screen")
            this.width = width
            this.height = height
        }
        updating = true
        changed.setEmpty()
    }

    override fun raw(x: Int, y: Int, width: Int, height: Int) {
        if (readRect(fd, frame, x, y, width, height) != 0) throw EOFException()
        changed.union(x, y, x + width, y + height)
    }

    override fun copy(sx: Int, sy: Int, x: Int, y: Int, width: Int, height: Int) {
        moveRect(frame, sx, sy, x, y, width, height)
        changed.union(x, y, x + width, y + height)
    }

    override fun end() {
        updating = false
        posting.set(changed)
    }

    override fun post() {
        if (posting.isEmpty) return
        val start = if (postMeter != null) System.nanoTime() else 0L
        post(frame, posting.left, posting.top, posting.right, posting.bottom)
        postMeter?.invoke(System.nanoTime() - start)
    }

    /** The pixels stay in the shared frame, shown from there: no framebuffer copy. */
    override val keepsPixels get() = false

    /**
     * The frame becomes [width]×[height] of shared memory, all black: the descriptor the compositor
     * copies frames into ([memfd], else ashmem), as RGBX or, with [bgra], as XRGB8888's bytes (blue
     * first). The caller closes it once sent. Reading thread.
     */
    override fun share(width: Int, height: Int, memfd: Boolean, bgra: Boolean): ParcelFileDescriptor {
        val fd = share(frame, width, height, memfd, bgra)
        if (fd < 0) throw IOException("no shared memory for a ${width}x$height screen")
        this.width = width
        this.height = height
        return ParcelFileDescriptor.adoptFd(fd)
    }

    /** The compositor changed the shared frame within this rectangle: shown now. Reading thread. */
    override fun posted(fb: Framebuffer, left: Int, top: Int, right: Int, bottom: Int) {
        val start = if (postMeter != null) System.nanoTime() else 0L
        post(frame, left, top, right, bottom)
        postMeter?.invoke(System.nanoTime() - start)
    }

    override val hasHidden get() = false

    override fun frame(fb: Framebuffer, visible: Rect) = true

    override fun reveal(fb: Framebuffer, visible: Rect) = false

    /** Nothing: frames are only shown on the surface. */
    override fun draw(canvas: Canvas, matrix: Matrix, paint: Paint) = Unit

    override fun useSurface(surface: SurfaceView?): Boolean {
        control?.let { old ->
            // Off screen first: the compositor lets go of the queue's buffers, so a post waiting
            // for one returns and the window can be let go (checked at 8 full frames a second; verify under heavier updates).
            SurfaceControl.Transaction().reparent(old, null).apply()
            attach(frame, null)
            old.release()
            this.surface?.release()
        }
        control = null
        this.surface = null
        placedWidth = 0
        if (surface == null || frame == 0L) return false
        // A layer of our own under the view's surface: placed and scaled to follow zoom and pan.
        val control = SurfaceControl.Builder().setName("Flatdroid frames").setParent(surface.surfaceControl)
            .setBufferSize(maxOf(width, 1), maxOf(height, 1)).setOpaque(true).build()
        val queue = Surface(control)
        if (!attach(frame, queue)) {
            queue.release()
            control.release()
            return false
        }
        val showing = SurfaceControl.Transaction().setVisibility(control, true).setLayer(control, 1)
        if (frameRate > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            showing.setFrameRate(control, frameRate.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
        }
        showing.apply()
        this.control = control
        this.surface = queue
        // What there is so far, unless an update is being read (its post then shows all of it).
        if (!updating && width > 0) post(frame, 0, 0, width, height)
        return true
    }

    override fun show(destination: RectF) {
        val control = control ?: return
        if (width == 0 || destination.isEmpty) return
        if (destination == placed && width == placedWidth && height == placedHeight) return
        // The layer's bounds follow the frame's size, or a resized frame is cut to the old one.
        if (width != placedWidth || height != placedHeight) placing.setBufferSize(control, width, height)
        placed.set(destination)
        placedWidth = width
        placedHeight = height
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Placed to the fraction of a pixel, as the view's zoom and pan put it.
            placing.setPosition(control, destination.left, destination.top)
                .setScale(control, destination.width() / width, destination.height() / height)
        } else {
            source.set(0, 0, width, height)
            destination.round(rounded)
            @Suppress("DEPRECATION") // the only way before Android 13
            placing.setGeometry(control, source, rounded, Surface.ROTATION_0)
        }
        placing.apply()
    }

    override fun profile(fb: Framebuffer, out: IntArray, columns: Boolean): Boolean {
        if (updating || frame == 0L || width != fb.width || height != fb.height) return false
        return profile(frame, columns, ScrollMeter.acrossStep(height), out)
    }

    override fun pixels(fb: Framebuffer, out: ByteArray): Boolean {
        if (updating || frame == 0L || width != fb.width || height != fb.height) return false
        return copyPixels(frame, out)
    }

    companion object {
        /** A [NativeFrames] reading [socket], or null where it can't run (the caller checks for Android 10). */
        fun open(socket: LocalSocket, frameRate: Int): NativeFrames? {
            return runCatching {
                load()
                NativeFrames(ParcelFileDescriptor.dup(socket.fileDescriptor), frameRate)
            }.onFailure { DebugLog.w { "Viewer: no native frames: $it" } }.getOrNull()
        }

        /** A [NativeFrames] the compositor copies into ([share]), or null where it can't run. */
        fun shared(frameRate: Int): NativeFrames? = runCatching {
            load()
            NativeFrames(null, frameRate)
        }.onFailure { DebugLog.w { "Viewer: no native frames: $it" } }.getOrNull()

        @JvmStatic private external fun readByte(fd: Int, frame: Long): Int
        @JvmStatic private external fun readBytes(fd: Int, frame: Long, to: ByteArray, offset: Int, length: Int): Int
        @JvmStatic private external fun create(): Long
        @JvmStatic private external fun destroy(frame: Long)
        @JvmStatic private external fun resize(frame: Long, width: Int, height: Int): Boolean
        @JvmStatic private external fun share(frame: Long, width: Int, height: Int, memfd: Boolean, bgra: Boolean): Int
        @JvmStatic private external fun readRect(fd: Int, frame: Long, x: Int, y: Int, width: Int, height: Int): Int
        @JvmStatic private external fun moveRect(frame: Long, sx: Int, sy: Int, x: Int, y: Int, width: Int, height: Int)
        /** fdview, and its scroll search for [ScrollMeter] (7.5 times faster than Kotlin's on a Cortex-A53). */
        private fun load() {
            System.loadLibrary("fdview")
            ScrollMeter.search = ScrollMeter.Search(::errors)
        }

        @JvmStatic private external fun profile(frame: Long, columns: Boolean, step: Int, out: IntArray): Boolean
        @JvmStatic private external fun copyPixels(frame: Long, out: ByteArray): Boolean
        @JvmStatic private external fun errors(
            before: IntArray, after: IntArray, lines: Int, top: Int, bottom: Int, bands: Int, cap: Int,
            sign: Int, min: Int, max: Int, step: Int, out: FloatArray,
        ): Boolean
        @JvmStatic private external fun attach(frame: Long, surface: Surface?): Boolean
        @JvmStatic private external fun post(frame: Long, left: Int, top: Int, right: Int, bottom: Int)
    }
}
