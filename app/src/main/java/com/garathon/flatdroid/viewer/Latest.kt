package com.garathon.flatdroid.viewer

import android.os.Handler
import java.util.concurrent.atomic.AtomicReference

/**
 * Hands the newest of the values given to [take] on [main]'s thread, one post at a time: what an
 * app can send faster than that thread takes it replaces what still waits instead of queueing up.
 */
internal class Latest<T>(private val main: Handler, private val take: (T) -> Unit) {
    private class Box<T>(val value: T)

    private val waiting = AtomicReference<Box<T>?>()

    fun give(value: T) {
        if (waiting.getAndSet(Box(value)) == null) main.post { waiting.getAndSet(null)?.let { take(it.value) } }
    }
}
