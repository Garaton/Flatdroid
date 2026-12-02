package com.garathon.flatdroid.util

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.FileDescriptor
import java.io.IOException
import java.io.OutputStream

/**
 * Writes all of each write to [fd], also when the descriptor is non-blocking (Xwayland's pastes
 * come on one): a full pipe is waited for, up to [timeoutMs] at a time, instead of failing with
 * EAGAIN. Doesn't close [fd].
 */
class PipeOutputStream(private val fd: FileDescriptor, private val timeoutMs: Int = 10_000) : OutputStream() {
    private val poll = arrayOf(StructPollfd().apply { this.fd = this@PipeOutputStream.fd; events = OsConstants.POLLOUT.toShort() })

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        var at = off
        val end = off + len
        while (at < end) {
            try {
                at += Os.write(fd, b, at, end - at)
            } catch (e: ErrnoException) {
                when (e.errno) {
                    OsConstants.EINTR -> {}
                    OsConstants.EAGAIN -> waitWritable()
                    else -> throw IOException(e.message, e)
                }
            }
        }
    }

    private fun waitWritable() {
        poll[0].revents = 0
        val ready = try {
            Os.poll(poll, timeoutMs)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EINTR) return else throw IOException(e.message, e)
        }
        if (ready == 0) throw IOException("the reader stopped reading")
        if (poll[0].revents.toInt() and (OsConstants.POLLERR or OsConstants.POLLHUP) != 0) throw IOException("the reader closed its end")
    }
}
