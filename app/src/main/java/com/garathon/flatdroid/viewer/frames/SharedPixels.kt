package com.garathon.flatdroid.viewer.frames

import android.os.ParcelFileDescriptor
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.viewer.protocol.Framebuffer
import java.io.IOException

/**
 * The shared frame before Android 10 (native/fdshare/fdshare.c): mapped here, and each changed area
 * copied into the framebuffer's pixels, blue and red swapped for an XRGB8888 frame, which
 * [TileFrames] then draws as it does an RFB update's. (verify: prototype.)
 */
class SharedPixels private constructor() : SharedFrame {
    private var pixels = 0L
    private var size = 0L
    private var width = 0
    private var bgra = false

    override val keepsPixels get() = true

    override fun share(width: Int, height: Int, memfd: Boolean, bgra: Boolean): ParcelFileDescriptor {
        val size = width.toLong() * height * BYTES_PER_PIXEL
        val out = LongArray(2)
        if (!create(size, memfd, out)) throw IOException("no shared memory for a ${width}x$height screen")
        release(pixels, this.size)
        pixels = out[1]
        this.size = size
        this.width = width
        this.bgra = bgra
        return ParcelFileDescriptor.adoptFd(out[0].toInt())
    }

    override fun posted(fb: Framebuffer, left: Int, top: Int, right: Int, bottom: Int) {
        if (pixels == 0L || fb.width != width || fb.pixels.size.toLong() != size) return
        copy(pixels, width, fb.pixels, left, top, right, bottom, bgra)
        fb.markChanged(left, top, right - left, bottom - top)
    }

    override fun close() {
        release(pixels, size)
        pixels = 0L
    }

    companion object {
        private const val BYTES_PER_PIXEL = 4

        fun create(): SharedPixels? = runCatching {
            System.loadLibrary("fdshare")
            SharedPixels()
        }.onFailure { DebugLog.w { "Viewer: no shared frames: $it" } }.getOrNull()

        /** Shared memory of [size] bytes mapped here (memfd, else ashmem): its descriptor, closed by the caller once sent, and the mapping. */
        fun map(size: Long, memfd: Boolean): Pair<ParcelFileDescriptor, Long>? {
            System.loadLibrary("fdshare")
            val out = LongArray(2)
            if (!create(size, memfd, out)) return null
            return ParcelFileDescriptor.adoptFd(out[0].toInt()) to out[1]
        }

        fun unmap(pixels: Long, size: Long) = release(pixels, size)


        @JvmStatic private external fun create(size: Long, memfd: Boolean, out: LongArray): Boolean
        @JvmStatic private external fun release(pixels: Long, size: Long)
        /** Whether any of the ARGB8888 pixels mapped at [pixels] ([size] bytes) shows ([map]'s mapping). */
        @JvmStatic external fun anyOpaque(pixels: Long, size: Long): Boolean
        @JvmStatic private external fun copy(pixels: Long, width: Int, to: ByteArray, left: Int, top: Int, right: Int, bottom: Int, bgra: Boolean)
    }
}
