package com.garathon.flatdroid.util.debug

import com.garathon.flatdroid.BuildConfig
import com.garathon.flatdroid.viewer.input.ScrollChain
import com.garathon.flatdroid.viewer.input.ScrollLearner
import java.io.File
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Debug builds, while `cache/scroll-recordings/on` exists: each measured drag that gives no value
 * is kept in `cache/scroll-recordings/<n>-<down|across>/`, to look at later: its frames as they were
 * profiled (`<i>.raw`, [width] x [height] pixels of 4 bytes, no padding; 0 the drag's first) and
 * `drag.txt` (the frame's size and the pointer, then each notch and frame with its time in
 * nanoseconds, then the result). Drags with a value are deleted, unless `scroll-recordings/all`
 * exists. At most [MAX_FRAMES] frames a drag
 * and [MAX_KEPT] drags; copying a frame costs the reading thread about a millisecond, writing it
 * runs on a thread of its own.
 *
 * [pixels]: the latest frame into the array, false when it can't (its last argument: take the
 * frame's lock). [size]: the frame's width and height now; [pointer]: the pointer's position.
 * Each orientation records through its own [axis], as both can measure at once.
 */
class ScrollRecorder private constructor(
    private val root: File,
    private val size: () -> Pair<Int, Int>?,
    private val pointer: () -> Pair<Int, Int>,
    private val pixels: (ByteArray, Boolean) -> Boolean,
) {
    private class Drag(val dir: File, val width: Int, val height: Int) {
        var frames = 0
        val text = StringBuilder()
    }

    private val lock = Any()
    private val down = Axis()
    private val across = Axis()

    /** The recorder of the drags down, or across. */
    fun axis(across: Boolean): ScrollLearner.Recorder = if (across) this.across else down

    private inner class Axis : ScrollLearner.Recorder {
        /** Drags started and not finished yet, oldest first; frames go to the newest. */
        private val open = ArrayDeque<Drag>()

        override fun started(across: Boolean, lines: Int, at: Long, lock: Boolean) {
            val (width, height) = size() ?: return
            val n = synchronized(Companion) { ++count }
            val drag = Drag(File(root, "%04d-%s".format(Locale.ROOT, n, if (across) "across" else "down")), width, height)
            val (x, y) = pointer()
            drag.text.append("width=$width height=$height lines=$lines across=$across x=$x y=$y start=$at\n")
            synchronized(this@ScrollRecorder.lock) {
                while (open.size >= MAX_OPEN) open.removeFirst().also { delete(it) }
                open.addLast(drag)
            }
            copy(drag, at, lock)
        }

        override fun notch(count: Int, at: Long) {
            synchronized(lock) { open.peekLast()?.text?.append("notch $at $count\n") }
        }

        override fun frame(at: Long, late: Boolean) {
            val drag = synchronized(lock) { open.peekLast() } ?: return
            copy(drag, at, false, late)
        }

        override fun finished(result: ScrollChain.Result) {
            val drag = synchronized(lock) { open.pollFirst() } ?: return
            val keep = result.moved == null && result.skipped == null || File(root, "all").exists()
            synchronized(lock) {
                drag.text.append("result units=${result.units} moved=${result.moved} skipped=${result.skipped} frames=${result.frames} wide=${result.wide}\n")
            }
            val text = synchronized(lock) { drag.text.toString() }
            writer.execute {
                if (!keep) return@execute delete(drag)
                File(drag.dir, "drag.txt").writeText(text)
                val kept = root.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }
                kept.dropLast(MAX_KEPT).forEach { it.deleteRecursively() }
                DebugLog.i { "Viewer: scroll drag kept in ${drag.dir.name}" }
            }
        }
    }

    private fun copy(drag: Drag, at: Long, lock: Boolean, late: Boolean = false) {
        if (drag.frames >= MAX_FRAMES) return
        val out = ByteArray(drag.width * drag.height * 4)
        if (!pixels(out, lock)) return
        val i = drag.frames++
        synchronized(this.lock) { drag.text.append("frame $at $i${if (late) " late" else ""}\n") }
        writer.execute {
            drag.dir.mkdirs()
            runCatching { File(drag.dir, "$i.raw").writeBytes(out) }
        }
    }

    private fun delete(drag: Drag) {
        writer.execute { drag.dir.deleteRecursively() }
    }

    companion object {
        const val MAX_FRAMES = 40
        const val MAX_KEPT = 12
        private const val MAX_OPEN = 2
        private var count = 0
        private val writer by lazy { Executors.newSingleThreadExecutor { Thread(it, "scroll-recorder").apply { isDaemon = true } } }

        /** A recorder, in debug builds while `<cacheDir>/scroll-recordings/on` exists; else null. */
        fun create(
            cacheDir: File,
            size: () -> Pair<Int, Int>?,
            pointer: () -> Pair<Int, Int>,
            pixels: (ByteArray, Boolean) -> Boolean,
        ): ScrollRecorder? {
            if (!BuildConfig.DEBUG) return null
            val root = File(cacheDir, "scroll-recordings")
            if (!File(root, "on").exists()) return null
            synchronized(Companion) { count = root.listFiles().orEmpty().mapNotNull { it.name.substringBefore('-').toIntOrNull() }.maxOrNull() ?: 0 }
            return ScrollRecorder(root, size, pointer, pixels)
        }
    }
}
