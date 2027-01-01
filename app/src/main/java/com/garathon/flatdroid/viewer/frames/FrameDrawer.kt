package com.garathon.flatdroid.viewer.frames

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.SurfaceView
import com.garathon.flatdroid.viewer.input.ScrollMeter
import com.garathon.flatdroid.viewer.protocol.Framebuffer
import com.garathon.flatdroid.viewer.protocol.RfbClient

/**
 * How the framebuffer gets to the screen: [NativeFrames], or [TileFrames] where that can't run.
 * Main thread; [frame], [reveal] and [profile] under [RfbClient.frameLock].
 */
interface FrameDrawer {
    /** There are changes out of sight that [reveal] could catch up. */
    val hasHidden: Boolean

    /** The latest update is complete: true when there is something new to draw. [visible] is the part of the framebuffer on screen. */
    fun frame(fb: Framebuffer, visible: Rect): Boolean

    /** More came into sight: catches up what changed there; true when there is something new to draw. */
    fun reveal(fb: Framebuffer, visible: Rect): Boolean

    fun draw(canvas: Canvas, matrix: Matrix, paint: Paint)

    /**
     * Frames go to [surface]'s surface from now on, straight to Android's compositor, instead of
     * [draw] (null: drawn again). True when they will; then [show] places them. Main thread.
     */
    fun useSurface(surface: SurfaceView?): Boolean = false

    /** On the surface: shows the latest frame at [destination] (the surface's pixels). */
    fun show(destination: RectF) {}

    /** [ScrollMeter.profile] of the latest frame (of its [columns]); false when there is no whole frame to read now. */
    fun profile(fb: Framebuffer, out: IntArray, columns: Boolean): Boolean

    /** The latest frame's pixels (4 bytes each, rows without padding) into [out], for debug builds' scroll recordings ([com.garathon.flatdroid.util.debug.ScrollRecorder]). */
    fun pixels(fb: Framebuffer, out: ByteArray): Boolean = false
}
