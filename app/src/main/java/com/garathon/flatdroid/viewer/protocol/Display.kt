package com.garathon.flatdroid.viewer.protocol

/**
 * What the viewer shows a session from: an RFB server's connection ([RfbClient]), or the Wayland
 * compositor's own frames ([WaylandFrames]).
 */
interface Display {
    /** Held while a frame is written into [framebuffer]; whoever copies it out holds it too. */
    val frameLock: Any

    val framebuffer: Framebuffer

    /** [framebuffer] has the display's size: false while a [WaylandFrames] waits for its first buffer (a 1×1 stand-in). */
    val hasSize: Boolean get() = true

    /** [asTyped]: [keysym] is the character wanted, whatever Shift does to its key. Else a Shift held down applies to it. */
    fun key(down: Boolean, keysym: Int, asTyped: Boolean = false)

    /** The pointer at ([x], [y]) with RFB's [buttons] mask held. */
    fun pointer(buttons: Int, x: Int, y: Int)
}
