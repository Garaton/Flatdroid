package com.garathon.flatdroid.proot

/**
 * Libraries an app's processes load first, through `/etc/ld.so.preload`: glibc's loader reads it at
 * every start, so it reaches programs started with an empty environment too, which `LD_PRELOAD`
 * wouldn't (GNOME's image loader starts its loaders that way). Only glibc reads that file; musl
 * programs (Alpine's) don't get them.
 */
object AppPreload {
    /** The `/etc` file glibc's loader reads the libraries to preload from. */
    const val FILE = "ld.so.preload"

    /** [FILE]'s text for [libraries] (host path to path in the app's root): one path a line, in order. */
    fun list(libraries: List<Pair<String, String>>): String = libraries.joinToString("") { it.second + "\n" }

    /** [binds] with each of [libraries] bound at its path in the app's root and [listFile] (holding [list]) as `/etc/ld.so.preload`. */
    fun withLibraries(binds: FlatpakBinds, libraries: List<Pair<String, String>>, listFile: String): FlatpakBinds =
        if (libraries.isEmpty()) binds
        else binds.copy(extra = binds.extra + libraries, etc = binds.etc + (FILE to listFile))
}
