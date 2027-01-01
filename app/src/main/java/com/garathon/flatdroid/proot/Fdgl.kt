package com.garathon.flatdroid.proot

/**
 * Stand-ins for Mesa's `libEGL` and `libGLESv2` (`native/fdgl/build.sh`), which labwc loads
 * instead ([com.garathon.flatdroid.session.helpers.SessionScript]): wlroots links both, but with
 * its pixman renderer calls neither, and Mesa's (with libgallium and libLLVM) cost labwc about
 * 38 MB and 180 ms of every session start on a Cortex-A53. Each function fails. Only labwc gets
 * them: Xwayland and the app keep Mesa.
 */
object Fdgl {
    /** Where they are bound in Alpine's root (read-only source: nativeLibraryDir). */
    const val ALPINE_DIR = "/run/flatdroid/gl"

    /** Each shipped library, with the name the loader looks for in [ALPINE_DIR]. */
    val LIBRARIES = mapOf("libfdegl.so" to "libEGL.so.1", "libfdgles.so" to "libGLESv2.so.2")
}
