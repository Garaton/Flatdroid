package com.garathon.flatdroid.session.helpers

import android.net.LocalServerSocket
import com.garathon.flatdroid.proot.GuestPaths
import java.io.File
import java.io.IOException

/**
 * X display numbers. Each is a socket file, which only the session has, and the same name as an
 * abstract socket, which all apps on the device share. X clients try the abstract one first, and
 * don't go on to the file when Android refuses it to them, as it does another app's. So the session
 * needs a number nobody else has: any app that runs an X server takes one, another copy of Flatdroid too.
 */
object XDisplays {
    private const val FIRST = 1
    private const val LAST = 63
    private val SOCKET = Regex("X(\\d+)")

    /** For Flatdroid's own X server, which makes no abstract socket itself: the first number nobody has. */
    fun free(taken: (name: String) -> Boolean = ::taken): Int =
        (FIRST..LAST).firstOrNull { !taken("${GuestPaths.X11_DIR}/X$it") } ?: FIRST

    /** The number the session's display has, from its socket file in [dir]. The compositor takes the first free one for Xwayland. */
    fun offered(dir: File): Int? = dir.list().orEmpty().mapNotNull { SOCKET.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }.minOrNull()

    private fun taken(name: String): Boolean = try {
        LocalServerSocket(name).close()
        false
    } catch (_: IOException) {
        true
    }
}
