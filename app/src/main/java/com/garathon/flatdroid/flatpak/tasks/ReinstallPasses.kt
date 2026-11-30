package com.garathon.flatdroid.flatpak.tasks

import java.io.IOException

/**
 * The file check's reinstall, in up to two passes. The first downloads the changed files again
 * (`flatpak install --reinstall`); packages that still differ after it are uninstalled and
 * installed again, which downloads every file only they use. Before each pass: a network the task
 * may download on, and the app still in Flathub's catalog. [T] is a package that differs or is
 * missing.
 */
class ReinstallPasses<T>(private val steps: Steps<T>) {
    /** What the passes do, apart from Android and Flatpak for tests. */
    interface Steps<T> {
        /** Waits until the task may download (a metered network, a network that is just changing); false with no network. */
        fun online(): Boolean
        /** Whether Flathub still offers [ref], as far as Flatdroid can tell. */
        fun offered(ref: String): Boolean
        /** The packages that differ from their baseline or aren't deployed, among [refs] and what the task checks besides. */
        fun check(refs: Collection<String>): List<T>
        fun ref(item: T): String
        /** Notes [items] as unfinished, before anything of them changes. */
        fun begin(items: List<T>)
        /** The first pass over [refs]; [items] are those of them known to differ. */
        fun reinstall(refs: List<String>, items: List<T>)
        /** The second pass: [items] uninstalled and installed again. */
        fun installAfresh(items: List<T>)
        /** Whether [e] says the network failed rather than the package. */
        fun connectionLost(e: IOException): Boolean
    }

    /**
     * How it ended: [left] still differ or are missing; [offline]: for lack of a network, so trying
     * again later may do it; [error]: the last command's failure.
     */
    data class Result<T>(val handled: Set<String>, val left: List<T>, val offline: Boolean = false, val error: IOException? = null) {
        val succeeded: Boolean get() = left.isEmpty() && !offline && error == null
    }

    /**
     * Reinstalls [refs], of which [found] differ or are missing now. A command's failure leads to
     * the second pass as a failed check does, unless the network failed; a cancel passes through.
     */
    fun run(refs: List<String>, found: List<T>): Result<T> {
        val handled = LinkedHashSet(refs).apply { found.forEach { add(steps.ref(it)) } }
        if (!steps.online()) return Result(handled, found, offline = true)
        val first = refs.filter(steps::offered)
        steps.begin(found)
        var error: IOException? = null
        if (first.isNotEmpty()) {
            try {
                steps.reinstall(first, found.filter { steps.ref(it) in first })
            } catch (e: IOException) {
                error = e
            }
        }
        var left = steps.check(handled)
        if (error != null && steps.connectionLost(error)) return Result(handled, left, offline = true, error = error)
        // Nothing differs, so there is nothing for a second pass; a failure is still told (an
        // extra-data script's, say).
        if (left.isEmpty()) return Result(handled, left, error = error)
        handled += left.map(steps::ref)
        val second = left.filter { steps.offered(steps.ref(it)) }
        if (second.isEmpty()) return Result(handled, left, error = error)
        if (!steps.online()) return Result(handled, left, offline = true, error = error)
        steps.begin(left)
        error = null
        try {
            steps.installAfresh(second)
        } catch (e: IOException) {
            error = e
        }
        left = steps.check(handled)
        val offline = error != null && steps.connectionLost(error)
        return Result(handled, left, offline = offline, error = error)
    }
}
