package com.garathon.flatdroid.viewer.input

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/**
 * How far an app's scroll unit (a wheel notch, or a step on Wayland) moves its content, as a share
 * of the typical unit, learnt from drags ([ScrollChain]). An app has one layout, or several where
 * it [switchesLayouts] (Qt: its step follows the pane scrolled). Each layout has a speed for
 * portrait and one for landscape; one not learnt yet is guessed from the other. Kept between
 * sessions ([saved]). Not thread-safe: main thread.
 */
class ScrollSpeed(saved: String? = null) {
    /** [share] was measured in a frame of [rows] lines, by [drags] drags. */
    private class Speed(var share: Float, var rows: Int, var drags: Int)
    /** [first]: how often a session's first measured drag was in this layout, lately. */
    private class Layout(var portrait: Speed? = null, var landscape: Speed? = null, var first: Float = 0f) {
        operator fun get(landscape: Boolean) = if (landscape) this.landscape else portrait
        operator fun set(landscape: Boolean, speed: Speed?) { if (landscape) this.landscape = speed else portrait = speed }
        val drags get() = (portrait?.drags ?: 0) + (landscape?.drags ?: 0)
    }

    /** Most recently used first: the first one is live. */
    private val layouts = mutableListOf<Layout>()
    private var start: Speed? = null
    var switchesLayouts = false
    private var landscape = false
    private var rows = 0
    private var power = 0f
    /** A value far from every speed, until a second one agrees with it. */
    private var held: Float? = null
    /** A settled speed is measured once more: at a session's start and after a turn. */
    private var due = true
    private var skipped = 0
    private var fails = 0
    private var picked = false
    private var counted = false

    init {
        val lines = saved?.lines().orEmpty().map { line -> line.trim().split(' ').associate { it.substringBefore('=') to it.substringAfter('=', "") } }
        fun speed(f: Map<String, String>, o: String): Speed? {
            val share = f[o]?.toFloatOrNull()?.takeIf(::plausible) ?: return null
            return Speed(share, f["${o}r"]?.toIntOrNull() ?: 0, f["${o}d"]?.toIntOrNull() ?: 0)
        }
        for (f in lines.drop(1)) {
            Layout(speed(f, "p"), speed(f, "l"), f["first"]?.toFloatOrNull() ?: 0f)
                .takeIf { it.drags > 0 }?.let(layouts::add)
        }
    }

    private fun use(layout: Layout) { layouts.remove(layout); layouts.add(0, layout) }
    private fun of(layout: Layout?): Speed? = layout?.get(landscape) ?: layout?.get(!landscape)
    /** [speed] moved to this frame's height, for a toolkit whose step grows with it. */
    private fun here(speed: Speed): Float =
        if (power == 0f || rows <= 0 || speed.rows <= 0) speed.share
        else (speed.share * (rows.toFloat() / speed.rows).pow(power)).coerceIn(MIN, PLAUSIBLE)

    val share: Float get() = (of(layouts.firstOrNull()) ?: start)?.let(::here) ?: 1f
    /** A drag gave a value (now or in a session before): worth saving. */
    val learnt: Boolean get() = layouts.isNotEmpty()
    /** There is a speed to go by: learnt, or the toolkit's. */
    val known: Boolean get() = learnt || start != null

    /** The toolkit's usual speed, used until a drag gives a value. */
    fun start(share: Float, rows: Int = 0) { start = Speed(share, rows, 0) }

    /** Before each touch: the frame's lines, and the power of its height the app's step grows by (0: none). */
    fun setup(rows: Int, power: Float, landscape: Boolean) {
        if (rows != this.rows || landscape != this.landscape) { due = true; held = null }
        this.rows = rows; this.power = power; this.landscape = landscape
        if (picked) return
        picked = true
        layouts.filter { it.first > 0 }.maxByOrNull { it.first }?.let(::use)
    }

    /** Whether this drag is worth measuring. */
    fun measures(): Boolean {
        val speed = layouts.firstOrNull()?.get(landscape)
        if (switchesLayouts || ((speed == null || speed.drags < SETTLED || due) && fails < FAILS)) return true
        return ++skipped % EVERY == 0
    }

    /** A drag's value, or null when it gave none; [sure] when its two halves agreed. */
    fun measured(value: Float?, sure: Boolean) {
        val live = layouts.firstOrNull()
        val mine = live?.get(landscape)
        if (value == null || !plausible(value)) {
            // A speed one drag gave, at which nothing can be measured: probably wrong, so forgotten.
            if (++fails % 5 == 0 && mine != null && mine.drags < 2) {
                live[landscape] = null
                if (live.drags == 0) layouts.remove(live)
            }
            return
        }
        fails = 0
        val near = (if (switchesLayouts) layouts else layouts.take(1)).filter { layout ->
            of(layout)?.let { off(here(it), value) <= if (it.drags >= SETTLED) NEAR_SETTLED else NEAR } == true
        }.minByOrNull { off(here(of(it)!!), value) }
        val agreed = held?.takeIf { off(it, value) <= NEAR }
        held = null
        val to = near ?: when {
            mine == null -> live ?: Layout()
            agreed != null && !switchesLayouts -> live.also { it[landscape] = Speed(agreed, rows, 1) }
            agreed != null -> Layout().also { it[landscape] = Speed(agreed, rows, 1) }
            switchesLayouts && sure -> Layout()
            else -> { held = value; due = true; return }
        }
        due = false
        // A layout only one drag saw, left again: that drag was a fluke.
        if (to !== live && live != null && live.drags < 2) layouts.remove(live)
        use(to)
        while (layouts.size > MAX_LAYOUTS) layouts.removeAt(layouts.lastIndex)
        val speed = to[landscape]
        if (speed == null) to[landscape] = Speed(value, rows, 1)
        else {
            speed.drags++
            speed.share = here(speed) + (value - here(speed)) / minOf(speed.drags, WEIGHT)
            speed.rows = rows
        }
        if (!counted) { counted = true; for (layout in layouts) layout.first *= 0.9f; to.first += 1f }
    }

    fun saved(): String = (listOf("layouts=${layouts.size}") + layouts.map { layout ->
        fun text(o: String, s: Speed?) = if (s == null) "" else "%s=%.3f %sr=%d %sd=%d ".format(Locale.ROOT, o, s.share, o, s.rows, o, s.drags)
        text("p", layout.portrait) + text("l", layout.landscape) + "first=%.2f".format(Locale.ROOT, layout.first)
    }).joinToString("\n")

    private fun off(a: Float, b: Float) = abs(ln(a / b))
    private fun plausible(share: Float) = share in MIN..PLAUSIBLE

    companion object {
        /** Beyond this many times the typical unit, or less than one in as many, a measurement went wrong. */
        const val PLAUSIBLE = 16f
        private const val MIN = 1 / PLAUSIBLE
        /** Drags after which a speed counts as settled. */
        const val SETTLED = 4
        /** How far (as a natural logarithm) a value may be off a speed and still be that speed's. */
        private const val NEAR_SETTLED = 0.15f
        private const val NEAR = 0.25f
        /** A new value counts at least one in this many. */
        private const val WEIGHT = 6
        /** Of the drags not needed to learn the speed, one in this many is measured. */
        private const val EVERY = 10
        /** After this many drags in a row without a value too (content that can't be followed). */
        private const val FAILS = 20
        private const val MAX_LAYOUTS = 4
    }
}
