package com.garathon.flatdroid.proot

/**
 * Flatdroid's `shm_open` for the Wayland helpers (`native/fdshm/fdshm.c`, shipped as [LIBRARY]), preloaded
 * into the compositor and its VNC server: they allocate their buffers with `shm_open`, which needs
 * `/dev/shm`, and Android has none. Backed by memfd instead, so frames stay in memory.
 *
 * On kernels without memfd (before 3.17) apps get [MEMFD_LIBRARY], its `memfd_create` fallback
 * alone, preloaded ([AppPreload]): GNOME's image loader (glycin) passes images in memfd memory.
 */
object Fdshm {
    const val LIBRARY = "libfdshm.so"

    /** Where it is bound in Alpine's root (read-only source: nativeLibraryDir). */
    const val ALPINE_PATH = "/run/flatdroid/fdshm.so"

    const val MEMFD_LIBRARY = "libfdmemfd.so"

    /** Where [MEMFD_LIBRARY] is bound in an app's root. */
    const val MEMFD_APP_PATH = "/.flatdroid/fdmemfd.so"
}
