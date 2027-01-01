package com.garathon.flatdroid.viewer.input

import android.os.Handler
import com.garathon.flatdroid.util.debug.DebugLog
import java.util.concurrent.Executor
import kotlin.math.abs

/**
 * Measures drags one way (down, or [across]: rows or columns) for an app's scroll speed
 * ([ScrollSpeed]), frame to frame ([ScrollChain]). A drag's first notch asks [decide] whether to
 * measure it and takes the frame as it is (main thread). Every frame read after that is profiled
 * on the thread that read it, before it is shown, once the drag's notches are [ready] to count (a
 * drag down that wiggles sideways profiles nothing sideways), and the search runs on [worker], so
 * neither the main thread nor the reading waits for it. A notch moves the content at most
 * [perNotch] lines ([ScrollChain]). The drag is measured once the content is still: the
 * app answered the last notch and no frame changed for twice the longest gap between the drag's
 * changes ([MIN_QUIET_MS] to [MAX_QUIET_MS]: an app animating its scroll slowly draws fewer
 * frames), or the app answered nothing for [NO_ANSWER_MS], at most [MAX_SETTLE_MS] after the
 * last notch. [measured] gets the drag's [ScrollChain.Result] on the main thread, with the time
 * its frames took to profile (nanoseconds, for the log).
 *
 * [profile]: the current frame's profile of the given lines into the array, false when there is
 * no whole frame of that size to read now; its last argument says whether to take the frame's
 * lock (the main thread does, the reading thread writes the frame itself).
 */
class ScrollLearner(
    private val across: Boolean,
    private val main: Handler,
    private val worker: Executor,
    private val lines: () -> Int,
    private val profile: (out: IntArray, across: Boolean, lines: Int, lock: Boolean) -> Boolean,
    private val decide: () -> Boolean,
    private val ready: (units: Int) -> Boolean,
    private val perNotch: () -> Float,
    private val measured: (ScrollChain.Result, Long) -> Unit,
    /** Debug builds: what a measured drag saw, to look at later ([com.garathon.flatdroid.util.debug.ScrollRecorder]). */
    private val recorders: () -> Recorder? = { null },
    /** While a drag goes on: the lines a notch moves, each time that is known better (main thread). */
    private val soFar: (Float) -> Unit = {},
) {
    /** Told a measured drag's frames and notches as they come, each on the thread [ScrollLearner] handles it on. */
    interface Recorder {
        /** Main thread: the drag started from the frame as it is now ([lock]: take the frame's lock to read it). */
        fun started(across: Boolean, lines: Int, at: Long, lock: Boolean)
        fun notch(count: Int, at: Long)
        /** Reading thread: a frame was profiled. */
        fun frame(at: Long, late: Boolean)
        /** Main thread: the drag's result. */
        fun finished(result: ScrollChain.Result)
    }

    private sealed class Event(val generation: Int) {
        class Start(generation: Int, val lines: Int, val baseline: IntArray, val at: Long, val perNotch: Float) : Event(generation)
        class Notch(generation: Int, val count: Int, val at: Long) : Event(generation)
        /** [nanos]: the time taken to profile it (and the frames it took the place of). */
        class Frame(generation: Int, var profile: IntArray, var at: Long, var late: Boolean, var nanos: Long) : Event(generation)
        class Broken(generation: Int, val reason: String) : Event(generation)
        /** [epoch]: [ScrollLearner.epoch] as the drag ended. */
        class Finish(generation: Int, val epoch: Int) : Event(generation)
    }

    // Main thread: the drag.
    /** Raised by [cancel]: a result still on its way then belongs to a session or speed that is gone. */
    private var epoch = 0
    private var dragging = false
    private var wanted = false
    private val settle = Runnable { finish() }
    /** When the last notch was sent (nanoseconds). */
    private var lastNotchAt = 0L
    /** The measured drag's recorder ([recorders] as it started). */
    @Volatile private var recorder: Recorder? = null
    /** A new touch came during a drag ([touched]). */
    private var touchedAgain = false
    /** When the reading thread last read an update (nanoseconds). */
    @Volatile private var lastFrameAt = 0L
    /** The measured drag's notches so far (signed). */
    private var units = 0

    // Main thread and the reading thread: what is measured now.
    @Volatile private var generation = 0
    /** While measuring: the lines a frame's profile has. 0 otherwise. */
    @Volatile private var measuring = 0
    /** While measuring: frames are profiled ([ready]); else passed over, and the next one profiled is [late]. */
    @Volatile private var profiling = false
    /** Reading thread: frames were passed over since the drag started. */
    @Volatile private var passedOver = false

    // Every thread, under [lock]: what waits for the worker, and arrays to reuse.
    private val lock = Any()
    private val events = ArrayDeque<Event>()
    private val spare = ArrayDeque<IntArray>()
    private var frames = 0
    private var draining = false

    /** Written by the worker: when the measured drag's frames last changed, and the longest gap between changes (nanoseconds). */
    @Volatile private var changedAt = 0L
    @Volatile private var longestGap = 0L

    // Worker.
    private var chain: ScrollChain? = null
    private var chainGeneration = -1
    /** The measured drag's time spent profiling its frames. */
    private var profileNanos = 0L
    /** What [soFar] was told last in this drag. */
    private var told = 0f
    /** How many values in a row agreed with it. */
    private var steady = 0
    /** Main thread: the drag is only followed until its speed is steady ([enough]): it needs no measuring. */
    @Volatile private var following = false

    /** Main thread: [count] notches sent this way (signed). */
    fun sent(count: Int) {
        if (count == 0) return
        if (touchedAgain) split("a new touch came before the content settled")
        else if (measuring != 0 && units != 0 && (count > 0) != (units > 0)) split("the drag turned back before the content settled")
        if (!dragging) {
            dragging = true
            wanted = decide()
            following = !wanted
            wanted = true
        }
        if (wanted && measuring == 0) {
            // Started from a later notch, the ones before would move the content uncounted.
            if (!start(count)) {
                wanted = false
                DebugLog.i { "Viewer: scroll ${if (across) "across" else "down"} not measured: no whole frame as it started" }
            }
        } else if (measuring != 0) {
            val at = System.nanoTime()
            post(Event.Notch(generation, count, at))
            recorder?.notch(count, at)
            units += count
            if (!profiling && ready(abs(units))) profiling = true
        }
        lastNotchAt = System.nanoTime()
        main.removeCallbacks(settle)
        main.postDelayed(settle, if (measuring != 0) CHECK_MS else IDLE_MS)
    }

    /**
     * From the frame as it is now; the notch goes in before any frame can (the reading thread waits
     * for [measuring]). False when there is no whole frame now (an update is being read).
     */
    private fun start(count: Int): Boolean {
        val lines = lines()
        if (lines <= 0) return false
        val baseline = take(lines * ScrollMeter.BANDS)
        val at = System.nanoTime()
        if (!profile(baseline, across, lines, true)) {
            give(baseline)
            return false
        }
        val generation = ++generation
        post(Event.Start(generation, lines, baseline, at, perNotch()))
        post(Event.Notch(generation, count, at))
        recorder = recorders()
        recorder?.let {
            it.started(across, lines, at, true)
            it.notch(count, at)
        }
        units = count
        profiling = ready(abs(count))
        passedOver = false
        measuring = lines
        return true
    }

    /** Main thread: the drag ended; measured once the content is still. */
    private fun finish() {
        if (measuring != 0) {
            val now = System.nanoTime()
            val behind = synchronized(lock) { frames > 0 }
            val quiet = quiet()
            val answered = changedAt > lastNotchAt
            val still = !behind && ((answered && now - changedAt >= quiet) || now - lastNotchAt >= NO_ANSWER_MS * MS)
            if (!still && now - lastNotchAt < MAX_SETTLE_MS * MS) {
                main.postDelayed(settle, CHECK_MS)
                return
            }
        }
        dragging = false
        wanted = false
        touchedAgain = false
        if (measuring == 0) return
        measuring = 0
        post(Event.Finish(generation, epoch))
    }

    /** Main thread: a new touch; the drag before it ends at the touch's first notch ([split]), a tap leaves it. */
    fun touched() {
        if (dragging) touchedAgain = true
    }

    /**
     * Main thread: the drag ended in a fling: it isn't measured, nor what the fling scrolls (its
     * notches are still this drag's).
     */
    fun flung() {
        if (measuring != 0) {
            measuring = 0
            profiling = false
            post(Event.Broken(generation, "it ended in a fling"))
            post(Event.Finish(generation, epoch))
        }
        dragging = true
        wanted = false
        main.removeCallbacks(settle)
        main.postDelayed(settle, IDLE_MS)
    }

    /**
     * A new touch's first notch, or a notch the other way, can't be told from the drag before's, so
     * that drag ends. What follows is a drag of its own when the content is still: then the
     * measured one is measured, and else dropped ([reason]), what follows not measured either (it
     * starts from content that moves). A drag that stops at the content's end would otherwise wait
     * for the app's answer and take in the next swipes, or the way back, and turn back.
     */
    private fun split(reason: String) {
        touchedAgain = false
        main.removeCallbacks(settle)
        val now = System.nanoTime()
        // The least quiet time, not the drag's own ([quiet]): an app that moves in coarse steps
        // pauses between them for a long time while the notches go on, and the finger has moved on.
        val still = if (measuring != 0) {
            // Frames waiting for the worker changed lately; [changedAt] doesn't have them yet.
            synchronized(lock) { frames == 0 } && now - changedAt >= MIN_QUIET_MS * MS && now - lastNotchAt >= MIN_QUIET_MS * MS
        } else {
            now - lastFrameAt >= MIN_QUIET_MS * MS && now - lastNotchAt >= MIN_QUIET_MS * MS
        }
        if (measuring != 0) {
            if (!still) post(Event.Broken(generation, reason))
            measuring = 0
            profiling = false
            post(Event.Finish(generation, epoch))
        }
        dragging = !still
        wanted = false
    }

    /** How long without a changed frame counts as still: twice the drag's longest gap between changes, within bounds. */
    private fun quiet() = (2 * longestGap).coerceIn(MIN_QUIET_MS * MS, MAX_QUIET_MS * MS)

    /** Main thread: a drag that is only followed showed its speed; the rest of it costs nothing. */
    private fun enough() {
        measuring = 0
        profiling = false
        wanted = false
        post(Event.Broken(generation, "its speed was steady"))
        post(Event.Finish(generation, epoch))
    }

    /** Main thread: the connection closed; a drag being measured is dropped. */
    fun cancel() {
        main.removeCallbacks(settle)
        epoch++
        dragging = false
        wanted = false
        touchedAgain = false
        measuring = 0
        profiling = false
        generation++
        // Up to a megabyte of frames' profiles, and the drag cut short.
        synchronized(lock) { spare.clear() }
        worker.execute { chain = null }
    }

    /** The reading thread: an update was read, and isn't shown yet. */
    fun frameRead() {
        lastFrameAt = System.nanoTime()
        val lines = measuring
        if (lines == 0) return
        if (!profiling) {
            passedOver = true
            return
        }
        val late = passedOver
        passedOver = false
        val generation = generation
        val out = take(lines * ScrollMeter.BANDS)
        val t0 = System.nanoTime()
        if (!profile(out, across, lines, false)) {
            give(out)
            return post(Event.Broken(generation, "the frame was resized"))
        }
        val at = System.nanoTime()
        post(Event.Frame(generation, out, at, late, at - t0))
        recorder?.frame(at, late)
    }

    private fun post(event: Event) {
        val start = synchronized(lock) {
            if (event is Event.Frame && frames >= MAX_WAITING) {
                // The worker is behind: the newest waiting frame gives way to this one (the next
                // one is compared over the gap), so the last frame of a drag is always measured.
                val newest = events.last { it is Event.Frame } as Event.Frame
                if (newest.generation != event.generation) return spare.addLast(event.profile)
                spare.addLast(newest.profile)
                newest.profile = event.profile
                newest.at = event.at
                newest.late = newest.late || event.late
                newest.nanos += event.nanos
                return
            }
            if (event is Event.Frame) frames++
            events.addLast(event)
            !draining.also { draining = true }
        }
        if (start) worker.execute(::drain)
    }

    private fun drain() {
        while (true) {
            val event = synchronized(lock) {
                events.removeFirstOrNull().also {
                    if (it == null) draining = false
                    if (it is Event.Frame) frames--
                }
            } ?: return
            try {
                handle(event)
            } catch (e: RuntimeException) {
                chain = null
                DebugLog.w { "Viewer: scroll measuring failed: $e" }
            }
        }
    }

    private fun handle(event: Event) {
        if (event is Event.Start) {
            chain = ScrollChain(event.lines, event.baseline, event.at, event.perNotch)
            chainGeneration = event.generation
            profileNanos = 0L; told = 0f; steady = 0
            changedAt = event.at
            longestGap = 0L
            return
        }
        val chain = chain.takeIf { event.generation == chainGeneration }
        when (event) {
            is Event.Frame -> if (chain == null) give(event.profile) else {
                profileNanos += event.nanos
                chain.frame(event.profile, event.at, event.late)?.let(::give)
                longestGap = chain.longestGap
                changedAt = chain.changedAt
                chain.soFar()?.let { now ->
                    val off = abs(now - told) / now
                    steady = if (off > STEADY_OFF) 0 else steady + 1
                    if (off > TOLD) {
                        told = now
                        main.post { if (event.generation == generation && measuring != 0) soFar(now) }
                    }
                    if (steady == STEADY && following) {
                        main.post { if (event.generation == generation && measuring != 0) enough() }
                    }
                }
            }
            is Event.Notch -> chain?.notch(event.count, event.at)
            is Event.Broken -> chain?.broken(event.reason)
            is Event.Finish -> if (chain != null) {
                this.chain = null
                val result = chain.finish()
                val profiling = profileNanos
                val recorder = recorder
                main.post {
                    recorder?.finished(result)
                    if (event.epoch == epoch) measured(result, profiling)
                }
            }
            is Event.Start -> Unit
        }
    }

    private fun take(size: Int): IntArray = synchronized(lock) {
        while (spare.isNotEmpty()) spare.removeLast().takeIf { it.size == size }?.let { return it }
        IntArray(size)
    }

    private fun give(array: IntArray) = synchronized(lock) {
        if (spare.size < MAX_SPARE) spare.addLast(array)
    }

    companion object {
        /** How often a measured drag looks whether the content is still. */
        const val CHECK_MS = 50L
        /** The least and most time without a changed frame that counts as still. */
        const val MIN_QUIET_MS = 150L
        const val MAX_QUIET_MS = 1_000L
        /** A last notch the app hasn't answered by then moved nothing (the content was at its end). */
        const val NO_ANSWER_MS = 1_000L
        /** The longest wait after the last notch: content that never stops (a video) is measured as it is. */
        const val MAX_SETTLE_MS = 3_000L
        /** A drag that isn't measured has ended this long after its last notch. */
        const val IDLE_MS = 300L
        private const val MS = 1_000_000L
        /** Frames waiting for the worker at most. */
        private const val MAX_WAITING = 4
        private const val MAX_SPARE = MAX_WAITING + 2
        /** How much a drag's speed must differ from the last one told, to be told ([soFar]). */
        private const val TOLD = 0.02f
        /** So many frames in a row that agree are enough for a drag that is only followed. */
        private const val STEADY = 8
        private const val STEADY_OFF = 0.05f
    }
}
