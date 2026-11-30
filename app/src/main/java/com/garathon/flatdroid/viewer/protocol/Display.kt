package com.garathon.flatdroid.viewer.protocol

/**
 * What the viewer shows a session from: an RFB server's connection ([RfbClient]), or the Wayland
 * compositor's own frames ([WaylandFrames]).
 */
interface Display {
    /** Held while a frame is written into [framebuffer]; whoever copies it out holds it too. */
    val frameLock: Any

    val framebuffer: Framebuffer

    fun key(down: Boolean, keysym: Int)

    /** The pointer at ([x], [y]) with RFB's [buttons] mask held. */
    fun pointer(buttons: Int, x: Int, y: Int)
}
