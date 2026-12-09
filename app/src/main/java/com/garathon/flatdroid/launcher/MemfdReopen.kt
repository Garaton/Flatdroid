package com.garathon.flatdroid.launcher

/**
 * Whether Android's SELinux refuses this app to reopen its own memfd read-only through
 * `/proc/self/fd` (`native/fdwalk/fdreopen.c`). It depends on the phone, not the Android version:
 * refused on every emulator image from Android 8 to 13 and on an Android 11 phone, allowed on an
 * Android 13 phone. Apps under proot run in Flatdroid's SELinux domain, so they get the same
 * answer. Checked once, in Flatdroid's process.
 */
object MemfdReopen {
    private const val REFUSED = 1

    val refused: Boolean by lazy {
        System.loadLibrary("fdwalk")
        check() == REFUSED
    }

    @JvmStatic private external fun check(): Int
}
