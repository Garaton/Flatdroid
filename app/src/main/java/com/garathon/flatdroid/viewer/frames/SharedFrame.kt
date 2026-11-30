package com.garathon.flatdroid.viewer.frames

import android.os.ParcelFileDescriptor
import com.garathon.flatdroid.viewer.protocol.Framebuffer

/**
 * A frame in shared memory that the compositor copies into ([com.garathon.flatdroid.viewer.protocol.WaylandFrames]):
 * [NativeFrames]' own frame from Android 10, else [SharedPixels], copied out into the framebuffer for
 * [TileFrames]. Reading thread.
 */
interface SharedFrame {
    /** The framebuffer holds the pixels ([TileFrames] draws from it), so it is written under its lock. */
    val keepsPixels: Boolean

    /**
     * Shared memory of [width]×[height] for the next frames, all black ([memfd], else ashmem), as
     * RGBX or, with [bgra], as XRGB8888's bytes (blue first): its descriptor, closed by the caller once sent.
     */
    fun share(width: Int, height: Int, memfd: Boolean, bgra: Boolean): ParcelFileDescriptor

    /** The compositor changed the rectangle (clipped to the frame); [fb] is the framebuffer of this size. */
    fun posted(fb: Framebuffer, left: Int, top: Int, right: Int, bottom: Int)

    fun close()
}
