package com.garathon.flatdroid.viewer.profiler

/** What the viewer's profiler shows; its bar button steps through them in order. */
enum class ProfilerView(val key: String) {
    OFF("off"),
    /** Updates a second from the display server, and frames shown. Reads nothing in /proc. */
    UPDATES("updates"),
    /** The updates, then the session's processes in groups, with CPU and memory. */
    GROUPS("groups");

    val next: ProfilerView get() = entries[(ordinal + 1) % entries.size]

    companion object {
        fun of(key: String?): ProfilerView = entries.firstOrNull { it.key == key } ?: OFF
    }
}
