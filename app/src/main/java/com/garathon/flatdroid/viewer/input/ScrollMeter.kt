package com.garathon.flatdroid.viewer.input

import kotlin.math.abs

/**
 * How far an app's content moved between two frames, for learning its scroll speed
 * ([ScrollSpeed], [ScrollChain]): each frame is reduced to a profile ([profile]: per row, the
 * summed green of each of [BANDS] bands of columns), and the move is the shift that lines the two
 * up best ([shift]). Lined up by difference rather than equality, so content the compositor
 * resampled (at a fractional interface size, text moved by part of a pixel comes out slightly
 * different) still matches, and searched only among the moves given. The search's sums run in
 * [search]: fdview's (NEON) once the viewer loaded it, this file's own before Android 10.
 */
object ScrollMeter {
    /** The width is cut into this many bands of columns, compared each on its own (a still sidebar is left out). */
    const val BANDS = 16
    /**
     * A drag is measured from one notch: a wheel notch (the standalone X server) moves the content
     * a whole amount, so one measures exactly. Small steps are held to [MIN_STEPS].
     */
    const val MIN_NOTCHES = 1
    /** Fewer notches than this measure too coarsely when they move little each (Wayland's 1 pixel steps). */
    const val MIN_STEPS = 2
    /** At most this share of the scrolling rows may move: the rest must still be on screen to line up. */
    const val MAX_MOVE = 0.75f
    /** Measurements a speed is the median of. */
    const val HISTORY = 6
    /** The best move's difference must be at most this share of the best other match's (or, without one, of the unmoved one's). */
    private const val MATCH = 0.75f
    /** The best move's difference must be at most this share of how much the content varies ([Area.contrast]). */
    private const val FIT = 0.25f
    /**
     * The first search takes every this many rows, or more in a taller frame, so it looks at about
     * [COARSE_LINES] (its cost grows with the frame's lines twice: once for the moves, once for the rows).
     */
    private const val COARSE_ROWS = 4
    private const val COARSE_LINES = 256
    /** [shiftWithout] leaves out bands differing more than this many times the bands' median at the best move. */
    private const val OUTLIER = 3f
    /** [shiftWithout] leaves out at most this share of the bands that scroll. */
    private const val MAX_LEFT_OUT = 0.25f
    /** A band that changed this share of the lines beyond where the others did doesn't move with them ([shiftWithout]). */
    private const val STRAY_SHARE = 0.05f
    /**
     * A sideways profile sums every this many rows of a frame [ACROSS_ROWS] tall, more in a taller
     * one ([acrossStep]): the content moves along the rows, so the rows left out are the same in
     * every frame, and a move is still found to the column.
     */
    private const val ACROSS_ROWS = 512
    /** At most this share of the lines differing is something drawn over still content ([drawnOver]). */
    private const val DRAWN_OVER = 0.1f
    /** A profile varying less than this share of its level is blank ([blank]). */
    private const val BLANK = 0.008f
    /** Frames differing less than this share of their level are the same frame (nothing scrolled, a cursor blinked). */
    private const val UNCHANGED = 0.002f

    /** The rows a sideways profile of a frame [height] rows tall takes one of ([ACROSS_ROWS]). */
    fun acrossStep(height: Int): Int = maxOf(1, (height + ACROSS_ROWS / 2) / ACROSS_ROWS)

    /**
     * The profile of [pixels] ([width] pixels of 4 bytes a row, rows [stride] bytes apart,
     * [height] rows) into [out]: for each row, each band of columns' summed green, row after row;
     * or, for [columns] (a sideways scroll), for each column, each band of rows' (every
     * [acrossStep]th), column after column. The rest of this object takes either as "lines". As
     * fdview's (scroll.h), which the viewer uses from Android 10.
     */
    fun profile(pixels: ByteArray, stride: Int, width: Int, height: Int, out: IntArray, columns: Boolean = false) {
        if (columns) {
            // Each band of rows summed into a running row, then written out once: every pixel read in order.
            val step = acrossStep(height)
            val acc = IntArray(width)
            for (band in 0 until BANDS) {
                var from = ((height.toLong() * band + BANDS - 1) / BANDS).toInt()
                val to = ((height.toLong() * (band + 1) + BANDS - 1) / BANDS).toInt()
                from += (step - from % step) % step
                acc.fill(0)
                for (y in from until to step step) {
                    var i = y * stride + 1
                    for (x in 0 until width) {
                        acc[x] += pixels[i].toInt() and 0xff
                        i += 4
                    }
                }
                for (x in 0 until width) out[x * BANDS + band] = acc[x]
            }
            return
        }
        for (y in 0 until height) {
            for (band in 0 until BANDS) {
                var i = y * stride + width * band / BANDS * 4 + 1
                val end = y * stride + width * (band + 1) / BANDS * 4
                var sum = 0
                while (i < end) {
                    sum += pixels[i].toInt() and 0xff
                    i += 4
                }
                out[y * BANDS + band] = sum
            }
        }
    }

    /**
     * The search's sums: for each move sign * m, m from min to max, how much `after` differs from
     * `before` moved by it (down: positive) within lines top to bottom, in the bands set in
     * `bands` (bit n: band n), on every step-th line, each band's difference at most cap; the
     * average into out[m - min], [Float.MAX_VALUE] where nothing overlaps. False when it couldn't
     * (the arguments don't fit the arrays): [KotlinSearch] then does it.
     */
    fun interface Search {
        fun errors(
            before: IntArray, after: IntArray, lines: Int, top: Int, bottom: Int, bands: Int, cap: Int,
            sign: Int, min: Int, max: Int, step: Int, out: FloatArray,
        ): Boolean
    }

    /** [Search] in Kotlin, as fdview's plain C path. */
    val KotlinSearch = Search { before, after, _, top, bottom, bands, cap, sign, min, max, step, out ->
        val active = Integer.bitCount(bands and 0xffff)
        for (m in min..max) {
            val move = sign * m
            val from = maxOf(top, top - move)
            val to = minOf(bottom, bottom - move)
            var sum = 0L
            var rows = 0
            for (y in from until to step step) {
                val b = y * BANDS
                val a = (y + move) * BANDS
                for (band in 0 until BANDS) if ((bands shr band) and 1 != 0) sum += minOf(abs(after[a + band] - before[b + band]), cap)
                rows++
            }
            val n = rows * active
            out[m - min] = if (n == 0) Float.MAX_VALUE else sum.toFloat() / n
        }
        true
    }

    /** The [Search] used: fdview's once loaded ([com.garathon.flatdroid.viewer.frames.NativeFrames]). */
    @Volatile var search: Search = KotlinSearch

    /** The two profiles of [rows] rows differ: something on screen changed. */
    fun changed(before: IntArray, after: IntArray, rows: Int): Boolean {
        var level = 0L
        var diff = 0L
        for (i in 0 until rows * BANDS) {
            level += before[i]
            diff += abs(after[i] - before[i])
        }
        return diff > UNCHANGED * (level + rows * BANDS)
    }

    /**
     * Only a few of the lines differ ([DRAWN_OVER] at most): something was drawn over content that
     * stayed (a tooltip, a lit link), as a move of even one line changes nearly every line.
     */
    fun drawnOver(before: IntArray, after: IntArray, rows: Int): Boolean {
        var differ = 0
        for (y in 0 until rows) {
            val at = y * BANDS
            for (band in 0 until BANDS) if (before[at + band] != after[at + band]) {
                differ++
                break
            }
        }
        return differ <= rows * DRAWN_OVER
    }

    /**
     * Either frame is nearly the same all over where the content scrolls ([Area]): a blank page,
     * nothing to follow (as after scrolling past the last lines).
     */
    fun blank(before: IntArray, after: IntArray, rows: Int): Boolean {
        val area = Area.of(before, after, rows)
        return area.flat(before) || area.flat(after)
    }

    /** The part of a frame that scrolls: its rows (or columns) from [top] until [bottom], in [bands]. */
    class Part(val top: Int, val bottom: Int, val bands: BooleanArray) {
        /** Both parts, and what lies between them. */
        fun with(other: Part) = Part(minOf(top, other.top), maxOf(bottom, other.bottom), BooleanArray(BANDS) { bands[it] || other.bands[it] })

        /** [other] lies within it. */
        fun holds(other: Part): Boolean = top <= other.top && bottom >= other.bottom && (0 until BANDS).all { bands[it] || !other.bands[it] }
    }

    /** The part that changed from [before] to [after]. */
    fun part(before: IntArray, after: IntArray, rows: Int): Part = Area.of(before, after, rows).let { Part(it.top, it.bottom, it.bands) }

    /**
     * How much of [part] stayed as it was from [before] to [after], of what a move by [move] ([shift]'s)
     * would have changed: near 0 for a whole frame, and a large share for one drawn only in part yet.
     */
    fun stayed(before: IntArray, after: IntArray, rows: Int, move: Int, part: Part): Float {
        var stayed = 0
        var moving = 0
        for (y in maxOf(part.top, part.top + move) until minOf(part.bottom, rows + minOf(move, 0))) for (band in 0 until BANDS) if (part.bands[band]) {
            val at = y * BANDS + band
            if (before[at - move * BANDS] == before[at]) continue
            moving++
            if (after[at] == before[at]) stayed++
        }
        return if (moving == 0) 0f else stayed.toFloat() / moving
    }

    /**
     * How many rows (or columns) the content moved from [before] to [after] (profiles of [rows]
     * lines): up (or left) when [up] (scrolled down or right), by [min] to [max] lines. Null when a
     * move of [max] couldn't line up (too much of the content would be gone; with [fit], [max] is
     * cut to what can line up instead, for moves predicted to stay well below it), or when no move in
     * that range lines the two up clearly better than any other (the content changed otherwise, or
     * repeats itself, as lines that look alike do), so a doubtful match never counts.
     *
     * Only the part that scrolls is compared ([Area]). First every move on every fourth row; then, on
     * every row, around the best and around the best other match.
     */
    fun shift(before: IntArray, after: IntArray, rows: Int, up: Boolean, min: Int, max: Int, fit: Boolean = false): Int? =
        Area.of(before, after, rows).shift(up, min, max, fit)

    /**
     * [shift] without the bands that don't move with the rest, at most [MAX_LEFT_OUT] of them, as
     * an item an app lit under the pointer is in a sideways profile, or a still sidebar whose focus
     * changed: first those that changed where the others stayed the same (the sidebar, which would
     * otherwise count as content, in every band), then those that line up far worse than the rest
     * at the best move ([OUTLIER]). What is left must line up as [shift] asks. Null as well when no
     * band stands out. For confirming a move [shift] didn't: the search runs about three times more.
     */
    fun shiftWithout(before: IntArray, after: IntArray, rows: Int, up: Boolean, min: Int, max: Int, fit: Boolean = false): Int? {
        val whole = Area.of(before, after, rows)
        val active = (0 until BANDS).filter { whole.bands[it] }
        val most = (active.size * MAX_LEFT_OUT).toInt()
        if (most == 0) return null
        val stray = Area.stray(before, after, rows, active, most)
        val area = if (stray.isEmpty()) whole else Area.of(before, after, rows, stray)
        val left = most - stray.size
        val worse = if (left == 0) emptyList() else {
            val (from, to) = area.range(min, max, fit) ?: return null
            val sign = if (up) -1 else 1
            val best = area.best(sign, from, to)
            val each = active.filter { it !in stray }.associateWith { area.only(it).errors(sign, best, best)[0] }
            val middle = median(each.values.toList())
            each.filter { it.value > OUTLIER * middle }.entries.sortedByDescending { it.value }.take(left).map { it.key }
        }
        if (stray.isEmpty() && worse.isEmpty()) return null
        return area.without(worse).shift(up, min, max, fit)
    }

    /**
     * The part of two frames' profiles that scrolls: the rows between those that stayed the same
     * at the top and at the bottom (a toolbar, a prompt), in the bands that changed (not a still
     * sidebar). Counted in, what stayed differs alike for every move and hides the small
     * differences that tell lines which look alike apart.
     */
    private class Area(
        private val before: IntArray,
        private val after: IntArray,
        private val lines: Int,
        val top: Int,
        val bottom: Int,
        val bands: BooleanArray,
        private val capOf: Area? = null,
    ) {
        /** [bands] as bits, for [search]. */
        private val mask = bands.foldIndexed(0) { i, m, on -> if (on) m or (1 shl i) else m }
        /**
         * How much the content varies ([contrast]), and the most one part's difference counts:
         * something thin that stays put while the content moves (a scrollbar, a text cursor: a
         * whole column in a sideways profile) otherwise outweighs everything that lines up.
         */
        val cap: Float by lazy { capOf?.cap ?: contrast().first }

        /** The same area in [band] alone, with this one's [cap]. */
        fun only(band: Int) = Area(before, after, lines, top, bottom, BooleanArray(BANDS) { it == band }, this)

        /** The same area without [out]'s bands. */
        fun without(out: List<Int>) = Area(before, after, lines, top, bottom, BooleanArray(BANDS) { bands[it] && it !in out })

        /**
         * The moves [shift] looks at, [min] to [max] ([fit]: cut to what can line up); null when a
         * move beyond what can line up may have happened: a match below it would be a wrong one
         * (lines further on that look alike).
         */
        fun range(min: Int, max: Int, fit: Boolean): Pair<Int, Int>? {
            val limit = ((bottom - top) * MAX_MOVE).toInt()
            val to = if (fit) minOf(max, limit) else max
            return if (to > limit || min > to) null else min to to
        }

        /** The move from [min] to [max] (each [sign]ed) that lines up best: on every few rows, then on every row around it. */
        fun best(sign: Int, min: Int, max: Int): Int {
            val errors = errors(sign, min, max, maxOf(COARSE_ROWS, lines / COARSE_LINES))
            var best = 0
            for (k in errors.indices) if (errors[k] < errors[best]) best = k
            return refine(sign, min + best, min, max).first
        }

        /** [ScrollMeter.shift] within this area. */
        fun shift(up: Boolean, min: Int, max: Int, fit: Boolean): Int? {
            val (from, top) = range(min, max, fit) ?: return null
            val sign = if (up) -1 else 1
            val errors = errors(sign, from, top, maxOf(COARSE_ROWS, lines / COARSE_LINES))
            var best = 0
            for (k in errors.indices) if (errors[k] < errors[best]) best = k
            // The best's own dip (the difference rising either way from it) is the same match, a line
            // or a column off; another match lies beyond it.
            var left = best
            while (left > 0 && errors[left - 1] >= errors[left]) left--
            var right = best
            while (right < errors.size - 1 && errors[right + 1] >= errors[right]) right++
            var other = -1
            for (k in errors.indices) if ((k < left || k > right) && (other < 0 || errors[k] < errors[other])) other = k
            val (move, error) = refine(sign, from + best, from, top)
            // Clearly the best: another move lining up nearly as well (a line further on) leaves it in doubt.
            val against = if (other < 0) errors(sign, 0, 0)[0] else refine(sign, from + other, from, top).second
            // And close in itself: a wrong move lines up about as badly as the content varies.
            return if (error <= MATCH * against && against > 0f && error <= FIT * cap) sign * move else null
        }

        /**
         * How much the frame after differs from the one before moved by each of [sign] * [min] to
         * [max] rows (down: positive), within the area, on every [step]th row.
         */
        fun errors(sign: Int, min: Int, max: Int, step: Int = 1): FloatArray {
            val out = FloatArray(max - min + 1)
            val capped = maxOf(1, cap.toInt())
            if (!search.errors(before, after, lines, top, bottom, mask, capped, sign, min, max, step, out)) {
                KotlinSearch.errors(before, after, lines, top, bottom, mask, capped, sign, min, max, step, out)
            }
            return out
        }

        /** How much the content varies: how far the area's parts of [profile] lie from their average, on average; and that average. */
        fun contrast(profile: IntArray = before): Pair<Float, Float> {
            var sum = 0L
            var n = 0
            for (y in top until bottom) for (band in 0 until BANDS) if (bands[band]) {
                sum += profile[y * BANDS + band]
                n++
            }
            if (n == 0) return 0f to 0f
            val mean = sum.toFloat() / n
            var dev = 0f
            for (y in top until bottom) for (band in 0 until BANDS) if (bands[band]) dev += abs(profile[y * BANDS + band] - mean)
            return dev / n to mean
        }

        /** [profile] varies hardly at all within the area ([BLANK]). */
        fun flat(profile: IntArray): Boolean {
            val (dev, mean) = contrast(profile)
            return dev <= BLANK * (mean + 1)
        }

        /** Of the moves (each [sign]ed) [around] and a row either side, within [min] to [max], the one that lines up best, and its difference. */
        fun refine(sign: Int, around: Int, min: Int, max: Int): Pair<Int, Float> {
            val from = maxOf(min, around - 1)
            val errors = errors(sign, from, minOf(max, around + 1))
            var move = around
            var least = Float.MAX_VALUE
            for (k in errors.indices) if (errors[k] < least) {
                least = errors[k]
                move = from + k
            }
            return move to least
        }

        companion object {
            /** The area of [before] and [after] ([rows] lines), the bands in [out] left out. */
            fun of(before: IntArray, after: IntArray, rows: Int, out: List<Int> = emptyList()): Area {
                // Plain loops: every frame of a drag is read through here.
                val compared = BooleanArray(BANDS) { it !in out }
                fun same(y: Int): Boolean {
                    val at = y * BANDS
                    for (band in 0 until BANDS) if (before[at + band] != after[at + band] && compared[band]) return false
                    return true
                }
                var top = 0
                while (top < rows && same(top)) top++
                var bottom = rows
                while (bottom > top && same(bottom - 1)) bottom--
                fun changed(band: Int): Boolean {
                    for (at in top * BANDS + band until bottom * BANDS step BANDS) if (before[at] != after[at]) return true
                    return false
                }
                val bands = BooleanArray(BANDS) { compared[it] && changed(it) }
                return Area(before, after, rows, top, bottom, bands)
            }

            /**
             * Of [active]'s bands, at most [most] that changed well beyond where the others did (lines
             * the others kept the same at either end, more than [STRAY_SHARE] of them), farthest first.
             */
            fun stray(before: IntArray, after: IntArray, rows: Int, active: List<Int>, most: Int): List<Int> {
                fun differs(y: Int, band: Int) = before[y * BANDS + band] != after[y * BANDS + band]
                val tops = active.associateWith { band -> (0 until rows).firstOrNull { differs(it, band) } ?: rows }
                val bottoms = active.associateWith { band -> (rows - 1 downTo 0).firstOrNull { differs(it, band) }?.plus(1) ?: 0 }
                val top = median(tops.values.map(Int::toFloat))
                val bottom = median(bottoms.values.map(Int::toFloat))
                val beyond = (rows * STRAY_SHARE).toInt()
                return active.map { it to maxOf(top - tops.getValue(it), bottoms.getValue(it) - bottom) }
                    .filter { it.second > beyond }.sortedByDescending { it.second }.take(most).map { it.first }
            }
        }
    }

    /**
     * The middle of [values]; for an even count the mean of the two middle ones, so every
     * measurement counts at once ([ScrollSpeed] holds one far off until another agrees).
     */
    fun median(values: List<Float>): Float {
        val sorted = values.sorted()
        val half = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[half] else (sorted[half - 1] + sorted[half]) / 2
    }
}
