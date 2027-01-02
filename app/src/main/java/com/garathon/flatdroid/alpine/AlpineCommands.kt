package com.garathon.flatdroid.alpine

import com.garathon.flatdroid.flatpak.tasks.FlatpakTasks
import java.util.concurrent.atomic.AtomicInteger

/**
 * When Alpine may run commands besides a session's helpers. Every process of Flatdroid's runs as
 * one user, so a running app sees them all in /proc, and proot keeps them dumpable: only the
 * helpers that run when the app starts are hidden from it. A command started during a session
 * (a Flatpak task, applying settings) could have its memory opened by the app and run the app's
 * code in Alpine, with Alpine's files and network. So none starts while an app runs, and no app
 * starts while one runs.
 */
object AlpineCommands {
    private val holds = AtomicInteger()
    /** Commands besides a Flatpak task's run (settings being applied): no app and no task starts. */
    val held: Boolean get() = holds.get() > 0

    /** Whether an app may start now: neither a Flatpak task nor other commands run. */
    fun sessionMayStart(): Boolean = FlatpakTasks.ui.value.running == null && !held

    /** Runs [block]'s commands with starts held off. What ran already is the block's to look for, once it is held. */
    suspend fun <T> hold(block: suspend () -> T): T {
        holds.incrementAndGet()
        try {
            return block()
        } finally {
            holds.decrementAndGet()
        }
    }
}
