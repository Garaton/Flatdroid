package com.garathon.flatdroid.viewer.input

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * One drag's scroll one way, measured frame to frame: each frame's profile ([ScrollMeter.profile])
 * against the last one that lined up, the moves summed. A frame's move is first looked for around
 * the one the frames before it predict, and among every plausible move only when nothing lines up
 * there. A frame that lines up with nothing (the content changed otherwise, a frame read halfway)
 * is passed over, and the next is compared with the last good one, up to [MAX_MISSED] in a row.
 * So is a frame drawn only in part yet ([torn]): an app may send one move in two pieces, each of which
 * lines up by itself and would count the move again.
 * Moves stay small from frame to frame, so a drag or fling of any length is measured, where one
 * comparison over the whole drag can only measure what stays on screen.
 *
 * One frame matched to lines that only look alike would skew the sum, so the sum must be
 * confirmed: by the first frame against the last ([ScrollMeter.shift] near the sum), where the
 * content stayed on screen; otherwise, and when that finds no match, by the drag's halves. A long
 * drag is split in two ([Result.halves]): halves that agree are two measurements. The notch that
 * ends the first half and the frame showing it are matched through the app's lag, taken from how
 * long the content took to start and to stop after the notches.
 *
 * A drag that loses the content before its end (frames that never line up again), or whose
 * content stopped at its end before the notches did, still counts up to the last frame that is
 * sure ([Result.partial]): the notches sent by then, less the app's lag at the start, against
 * what the content moved, confirmed the same way.
 *
 * A drag whose frames don't line up on the way (frames read while the app was still drawing them,
 * as X11 apps' can be during a smooth scroll) is measured once the content is still: the first
 * frame against the newest, over every move that can line up ([Result.settled]), when it moved at
 * least [MIN_HALF_LINES]: a small part that changed otherwise (a row lit under the pointer) lines
 * up a line or a few off.
 *
 * The app may answer the touch before the scroll: an item lit under the pointer as it arrives. The
 * frames after carry the light and the first doesn't, so the first against the last may not line
 * up: they are compared again without the bands that line up far worse than the rest
 * ([ScrollMeter.shiftWithout]).
 *
 * A frame's move is looked for only as far as the notches sent so far can have moved the content
 * at [perNotch] lines a notch at most (the fastest plausible speed, [ScrollSpeed.PLAUSIBLE]), less
 * what it moved already: at a drag's start that is a few lines, where every plausible move is a
 * third of the frame.
 *
 * [baseline]: the profile of [lines] lines the drag started from, at [startNanos]. One thread.
 */
class ScrollChain(
    private val lines: Int,
    private val baseline: IntArray,
    startNanos: Long,
    private val perNotch: Float = Float.MAX_VALUE,
) {
    /**
     * How a drag measured: [units] notches moved the content [moved] lines in all; null when it
     * gave no value, or with [skipped] when the drag couldn't teach anything (no reason: too short
     * to say). [halves]: each half's lines a notch, when they agree.
     */
    class Result(
        val units: Int,
        val moved: Int?,
        val skipped: String?,
        val halves: Pair<Float, Float>?,
        val frames: Int,
        val searchNanos: Long,
        /** Frames whose move was searched among every plausible one (none lined up near the prediction, or none was made). */
        val wide: Int,
        /** [moved] was confirmed by the first frame against the last (else by the halves). */
        val whole: Boolean = false,
        /** Measured up to a frame before the drag's end (the content was lost, or stopped at its end). */
        val partial: Boolean = false,
        /** Measured by the first frame against where the content settled alone (the frames between didn't line up). */
        val settled: Boolean = false,
    )

    private var last = baseline
    /** The good frame before [last], kept for a drag whose last move may have stopped short at the content's end. */
    private var before: IntArray? = null
    /** The newest frame, when it didn't line up with [last] (else [last] is the newest). */
    private var newest: IntArray? = null
    /** When the newest frame that differed from the one before it was read (at first, the start). */
    var changedAt = startNanos
        private set
    /** The longest time between two frames that changed, since the content first moved (0 before). */
    var longestGap = 0L
        private set
    private var changes = 0
    private var moved = 0
    /** The part of the frame that moved so far, in any of its good frames. */
    private var part: ScrollMeter.Part? = null
    /** The last good frame's move a frame (frames passed over count). */
    private var step = 0
    private var missed = 0
    private var notches = 0
    private var reversed = false
    private var broken: String? = null
    private var blank = false
    private var frames = 0
    private var searchNanos = 0L
    private var wide = 0
    private var firstNotchAt = Long.MIN_VALUE
    private var lastNotchAt = Long.MIN_VALUE
    private var firstMoveAt = Long.MIN_VALUE
    private var lastMoveAt = Long.MIN_VALUE
    /** The content had moved by the first frame looked at ([frame]'s late): when it started is unknown. */
    private var startUnknown = false
    /** Notches sent so far, with when: time, then the count (both ways' sum taken as it goes). */
    private val notchTimes = mutableListOf<Long>()
    private val notchCounts = mutableListOf<Int>()
    /** Lines moved so far at each frame that moved, from the start. */
    private val moveTimes = mutableListOf(startNanos)
    private val moveCounts = mutableListOf(0)

    /** [count] notches sent (signed, down or right positive) at [at]. */
    fun notch(count: Int, at: Long) {
        if (count == 0) return
        if (notches != 0 && (count > 0) != (notches > 0)) reversed = true
        notches += count
        if (firstNotchAt == Long.MIN_VALUE) firstNotchAt = at
        lastNotchAt = at
        notchTimes += at
        notchCounts += abs(notches)
    }

    /** The drag can't be measured any more ([reason]). */
    fun broken(reason: String) {
        if (broken == null) broken = reason
    }

    /**
     * The next frame's [profile], read at [at]; [late]: frames were read before it that weren't
     * profiled. Returns an array no longer needed ([profile] or the one before), if any.
     */
    fun frame(profile: IntArray, at: Long, late: Boolean = false): IntArray? {
        if ((broken != null && broken != NO_MATCH) || reversed || notches == 0) return profile
        if (ScrollMeter.changed(newest ?: last, profile, lines)) {
            if (changes++ > 0) longestGap = maxOf(longestGap, at - changedAt)
            changedAt = at
        }
        // Lost: only where the content settles still counts.
        if (broken != null) return newest(profile)
        frames++
        if (!ScrollMeter.changed(last, profile, lines)) {
            newest = null
            // Back where the last good frame was: nothing is missing.
            missed = 0
            return profile
        }
        val t0 = System.nanoTime()
        var found = find(profile)
        if (found != null) {
            val now = ScrollMeter.part(last, profile, lines)
            val all = part?.with(now) ?: now
            if (torn(last, profile, found, all)) found = null
            else {
                if (part?.holds(now) == false) fromBefore(profile, all)?.let { found = it }
                part = all
            }
        }
        searchNanos += System.nanoTime() - t0
        if (found == null) {
            // Something drawn over content that stayed (a tooltip, a lit link): no move.
            if (ScrollMeter.drawnOver(last, profile, lines)) {
                newest = null
                missed = 0
                return profile
            }
            if (ScrollMeter.blank(last, profile, lines)) blank = true
            if (++missed > MAX_MISSED) broken = NO_MATCH
            return newest(profile)
        }
        newest = null
        moved += found
        step = (found.toFloat() / (missed + 1)).roundToInt().coerceAtLeast(1)
        missed = 0
        if (firstMoveAt == Long.MIN_VALUE) {
            firstMoveAt = at
            startUnknown = late
        }
        lastMoveAt = at
        moveTimes += at
        moveCounts += moved
        val old = before
        before = last
        last = profile
        return old?.takeIf { it !== baseline }
    }

    private var lastSoFar = 0f

    /**
     * While the drag goes on: the lines a notch moves, from the notches the content has answered so
     * far; null while that isn't sure. Two in a row have to agree: an app that animates its scroll
     * answers a notch little by little.
     */
    fun soFar(): Float? {
        if (broken != null || reversed || missed > 0 || startUnknown || moveTimes.size < 3 || moved < MIN_HALF_LINES) return null
        // Wheel notches far apart: the content jumps by one at a time, so its usual jump counts them.
        // All but a few sent must be answered that way: an app answering several at once jumps far too.
        val jump = ScrollMeter.median(moveCounts.takeLast(FITTED).zipWithNext { a, b -> (b - a).toFloat() })
        val jumps = (moved / jump).roundToInt()
        val now = if (jump >= COARSE_LINES && jumps in maxOf(2, abs(notches) - UNANSWERED)..abs(notches)) moved.toFloat() / jumps else fitted() ?: return null
        val last = lastSoFar
        lastSoFar = now
        return now.takeIf { last > 0 && abs(now - last) <= 0.1f * now }
    }

    /** The slope of what the content moved by each of the last frames against the notches sent by then, less the lag that fits best. */
    private fun fitted(): Float? {
        val from = maxOf(1, moveTimes.size - FITTED)
        val n = moveTimes.size - from
        if (n < 4) return null
        var meanY = 0.0
        for (i in 0 until n) meanY += moveCounts[from + i]
        meanY /= n
        var best = Double.MAX_VALUE
        var slope = 0.0
        for (step in 0..LAGS) {
            val lag = step * LAG_NANOS
            var at = 0
            var sent = 0
            for (i in 0 until n) {
                val by = moveTimes[from + i] - lag
                while (at < notchTimes.size && notchTimes[at] <= by) sent = notchCounts[at++]
                sentBy[i] = sent.toDouble()
            }
            if (sentBy[n - 1] - sentBy[0] < PARTIAL_MIN_NOTCHES) continue
            var meanX = 0.0
            for (i in 0 until n) meanX += sentBy[i]
            meanX /= n
            var xx = 0.0
            var xy = 0.0
            for (i in 0 until n) {
                xx += (sentBy[i] - meanX) * (sentBy[i] - meanX)
                xy += (sentBy[i] - meanX) * (moveCounts[from + i] - meanY)
            }
            val k = xy / xx
            var rest = 0.0
            for (i in 0 until n) (moveCounts[from + i] - meanY - k * (sentBy[i] - meanX)).let { rest += it * it }
            if (k > 0 && rest < best) {
                best = rest
                slope = k
            }
        }
        val slack = moved * 0.05
        return if (slope > 0 && best / n < 36 + slack * slack) slope.toFloat() else null
    }

    private val sentBy = DoubleArray(FITTED)

    /** From [from] to [to], [move] lines on, much of [all] stayed: [to] is drawn only in part yet. */
    private fun torn(from: IntArray, to: IntArray, move: Int, all: ScrollMeter.Part): Boolean =
        ScrollMeter.stayed(from, to, lines, if (notches > 0) -move else move, all) > TORN

    /**
     * More of the frame scrolls ([all]) than was known when [last] was taken for a whole frame: when
     * it was drawn only in part, its move is taken back, and [profile]'s from the frame before it is
     * returned. Null when it was whole, or when [profile] doesn't line up with that frame either.
     */
    private fun fromBefore(profile: IntArray, all: ScrollMeter.Part): Int? {
        val from = before ?: return null
        val lastMove = moved - moveCounts[moveCounts.lastIndex - 1]
        if (!torn(from, last, lastMove, all)) return null
        val most = minOf((lines * MAX_STEP).toInt().toFloat(), abs(notches) * perNotch - (moved - lastMove)).toInt()
        val move = ScrollMeter.shift(from, profile, lines, notches > 0, 1, maxOf(1, most), fit = true)?.let(::abs) ?: return null
        if (torn(from, profile, move, all)) return null
        moved -= lastMove
        moveTimes.removeAt(moveTimes.lastIndex)
        moveCounts.removeAt(moveCounts.lastIndex)
        last = from
        return move
    }

    /** [profile] is the newest frame, not lined up: the one it replaces is returned. */
    private fun newest(profile: IntArray): IntArray? {
        val old = newest
        newest = profile
        return old
    }

    /** How far the content moved from the last good frame to [profile] (lines), or null. */
    private fun find(profile: IntArray): Int? {
        val up = notches > 0
        val reach = abs(notches) * perNotch - moved
        val widest = minOf((lines * MAX_STEP).toInt(), if (reach >= Int.MAX_VALUE) Int.MAX_VALUE else maxOf(1, reach.toInt()))
        if (step > 0) {
            val predicted = step * (missed + 1)
            // From one frame's move on: frames passed over as drawn only in part may hold no move of their own.
            val min = maxOf(1, step / 2 - SLACK)
            val max = minOf(widest, predicted * 2 + SLACK)
            val near = ScrollMeter.shift(last, profile, lines, up, min, max, fit = true)?.let(::abs)
            // At an end of the range, the best may lie beyond it.
            if (near != null && (near > min || min == 1) && (near < max || max == widest)) return near
        }
        wide++
        return ScrollMeter.shift(last, profile, lines, up, 1, widest, fit = true)?.let(::abs)
    }

    /** The drag has ended and the content settled. */
    fun finish(): Result {
        val units = abs(notches)
        fun skipped(reason: String?) = Result(units, null, reason, null, frames, searchNanos, wide)
        fun failed() = Result(units, null, null, null, frames, searchNanos, wide)
        return when {
            units < ScrollMeter.MIN_NOTCHES -> skipped(null)
            reversed -> skipped("the drag turned back")
            broken != null && broken != NO_MATCH -> skipped(broken)
            // The last frames didn't line up: where the content settled is unknown, but up to the last good frame it is known.
            broken != null || missed > 0 -> if (blank) skipped(BLANK) else partial(moveTimes.lastIndex, last) ?: settled() ?: failed()
            moved == 0 -> skipped(if (blank) BLANK else "nothing moved")
            // Notches went on after the content had stopped: it had reached its end, maybe partway through the last move.
            // The app's lag counts: one that animates its scroll moves on well after the notch it answers.
            lastNotchAt + maxOf(0L, firstMoveAt - firstNotchAt) - lastMoveAt > EDGE_NANOS ->
                steps(atEnd = true)?.let { (units, moved) -> Result(units, moved, null, null, frames, searchNanos, wide) }
                    ?: before?.let { partial(moveTimes.lastIndex - 1, it) } ?: skipped("the content stopped before the notches")
            else -> {
                val whole = whole()
                val halves = halves(units)
                if (whole == null && halves == null) {
                    settled() ?: steps()?.let { (units, moved) -> Result(units, moved, null, null, frames, searchNanos, wide) } ?: failed()
                }
                else Result(units, whole ?: moved, null, halves, frames, searchNanos, wide, whole != null)
            }
        }
    }

    /**
     * The drag up to the good frame at [index] of the moves ([frame], its profile): the notches sent
     * by then, less the lag the content started with, against what it had moved; null when too
     * short to be sure or not confirmed.
     */
    private fun partial(index: Int, frame: IntArray): Result? {
        // An app moving in steps: its lag is mostly the notches its first step took, so only its moves tell.
        steps(upTo = index)?.let { (units, moved) -> return Result(units, moved, null, null, frames, searchNanos, wide, partial = true) }
        if (inSteps(index)) return null
        // The notches sent by then follow from when the content started: unknown, a few notches off.
        if (index < 1 || firstMoveAt == Long.MIN_VALUE || startUnknown) return null
        val lag = maxOf(0L, firstMoveAt - firstNotchAt)
        val by = moveTimes[index] - lag
        val units = notchTimes.indexOfLast { it <= by }.let { if (it < 0) 0 else notchCounts[it] }
        val movedThen = moveCounts[index]
        if (units < PARTIAL_MIN_NOTCHES || movedThen < MIN_HALF_LINES) return null
        val whole = whole(frame, movedThen)
        val halves = halves(units, movedThen, lag)
        if (whole == null && halves == null) return null
        return Result(units, whole ?: movedThen, null, halves, frames, searchNanos, wide, whole != null, partial = true)
    }

    /**
     * An app that moves in steps of several notches ([STEP_NOTCHES] or more sent between its moves,
     * the median; a GTK2 app on an X server), from its first move to the one at [upTo]: a line
     * fitted through the notches sent by each move against what it had moved by then (the lag
     * before each move is the same, so it drops out; the frames' timing spreads them a few notches
     * either way), as the notches and the lines between those moves. Such an app's drags are too
     * long to confirm by their ends, its halves each end partway through a step, and its lag is
     * mostly the notches its first step took. Null when too short, or when the lines through each
     * half of the moves differ more than [STEPS_AGREE] (the speed changed). It also stops when the
     * last notches don't add up to a step, not only at the content's end: with [atEnd], null unless
     * the notches sent after the last move could have moved it less than its usual move.
     */
    /** The content moved once per [STEP_NOTCHES] or more (the median) up to the move at [upTo] ([steps]). */
    private fun inSteps(upTo: Int): Boolean {
        if (upTo < 2) return false
        fun sentBy(at: Long) = notchTimes.indexOfLast { it <= at }.let { if (it < 0) 0 else notchCounts[it] }
        val sent = moveTimes.subList(1, upTo + 1).map(::sentBy)
        return ScrollMeter.median(sent.zipWithNext { a, b -> (b - a).toFloat() }) >= STEP_NOTCHES
    }

    private fun steps(atEnd: Boolean = false, upTo: Int = moveTimes.lastIndex): Pair<Int, Int>? {
        // Index 0 is the start, not a move.
        if (upTo < STEPS_MIN_MOVES) return null
        fun sentBy(at: Long) = notchTimes.indexOfLast { it <= at }.let { if (it < 0) 0 else notchCounts[it] }
        val sent = moveTimes.subList(1, upTo + 1).map { sentBy(it).toDouble() }
        val counts = moveCounts.subList(1, upTo + 1).map(Int::toDouble)
        if (!inSteps(upTo)) return null
        val lines = moveCounts[upTo] - moveCounts[1]
        if (sent.last() - sent.first() < PARTIAL_MIN_NOTCHES || lines < MIN_HALF_LINES) return null
        // The least-squares line's slope through moves [from] until [to].
        fun slope(from: Int, to: Int): Double {
            val meanSent = (from until to).sumOf { sent[it] } / (to - from)
            val meanCount = (from until to).sumOf { counts[it] } / (to - from)
            val spread = (from until to).sumOf { (sent[it] - meanSent) * (sent[it] - meanSent) }
            return if (spread <= 0.0) 0.0 else (from until to).sumOf { (sent[it] - meanSent) * (counts[it] - meanCount) } / spread
        }
        val perNotch = slope(0, sent.size)
        val a = slope(0, sent.size / 2)
        val b = slope(sent.size / 2, sent.size)
        if (perNotch <= 0.0 || a <= 0.0 || b <= 0.0 || abs(a - b) > STEPS_AGREE * (a + b) / 2) return null
        if (atEnd) {
            val usual = ScrollMeter.median(counts.zipWithNext { a, b -> (b - a).toFloat() })
            if ((abs(notches) - sent.last()) * perNotch >= usual) return null
        }
        return (lines / perNotch).roundToInt() to lines
    }

    /**
     * The first frame against where the content settled (the newest frame), over every move that
     * can line up: the whole drag's notches against it, or null (also for a move too small to be sure).
     */
    private fun settled(): Result? {
        val end = newest ?: last
        if (end === baseline) return null
        val reach = abs(notches) * perNotch
        val most = if (reach >= lines) lines else maxOf(1, reach.toInt())
        val move = (
            ScrollMeter.shift(baseline, end, lines, notches > 0, 1, most, fit = true)
                ?: ScrollMeter.shiftWithout(baseline, end, lines, notches > 0, 1, most, fit = true)
            )?.let(::abs) ?: return null
        if (move < MIN_HALF_LINES) return null
        return Result(abs(notches), move, null, null, frames, searchNanos, wide, whole = true, settled = true)
    }

    /** The first frame against [frame] (the last), near [sum]: the move found there (more exact than the sum), or null. */
    private fun whole(frame: IntArray = last, sum: Int = moved): Int? {
        val slack = CONFIRM_SLACK + sum / CONFIRM_SHARE
        val (from, to) = maxOf(1, sum - slack) to sum + slack
        return (
            ScrollMeter.shift(baseline, frame, lines, notches > 0, from, to)
                ?: ScrollMeter.shiftWithout(baseline, frame, lines, notches > 0, from, to)
            )?.let(::abs)
    }

    /**
     * Each half's lines a notch, when the drag (its first [units] notches, [total] lines) is long
     * enough and they agree within [HALVES_AGREE]. [lag]: the app's, from the first notch to the
     * first move and from the last notch to the last move (the last alone when the start is unknown).
     */
    private fun halves(
        units: Int, total: Int = moved,
        lag: Long = maxOf(0L, if (startUnknown) lastMoveAt - lastNotchAt else ((firstMoveAt - firstNotchAt) + (lastMoveAt - lastNotchAt)) / 2),
    ): Pair<Float, Float>? {
        if (units < 2 * MIN_HALF_NOTCHES) return null
        val half = notchCounts.indexOfFirst { it >= units / 2 }
        val first = notchCounts[half]
        if (first < MIN_HALF_NOTCHES || units - first < MIN_HALF_NOTCHES) return null
        val firstMoved = movedAt(notchTimes[half] + lag)
        if (firstMoved < MIN_HALF_LINES || total - firstMoved < MIN_HALF_LINES) return null
        val a = firstMoved / first
        val b = (total - firstMoved) / (units - first)
        return if (abs(a - b) <= HALVES_AGREE * (a + b) / 2) a to b else null
    }

    /** Lines moved by [at], between the frames before and after it. */
    private fun movedAt(at: Long): Float {
        val next = moveTimes.indexOfFirst { it >= at }
        if (next < 0) return moved.toFloat()
        if (next == 0) return 0f
        val t0 = moveTimes[next - 1]
        val t1 = moveTimes[next]
        val m0 = moveCounts[next - 1]
        val m1 = moveCounts[next]
        return m0 + (m1 - m0) * ((at - t0).toFloat() / (t1 - t0).coerceAtLeast(1))
    }

    companion object {
        /** A frame's move is at most this share of the lines (measured: up to 18% in fast drags at 30 frames a second). */
        const val MAX_STEP = 0.3f
        /** Frames in a row that may line up with nothing before the drag gives no value. */
        const val MAX_MISSED = 3
        /** A frame is drawn only in part when more than this share of what scrolls stayed ([torn]). */
        private const val TORN = 0.15f
        /** Lines around the predicted move (half to twice it) also searched. */
        private const val SLACK = 2
        /** The first frame against the last is searched this many lines, and a 1/[CONFIRM_SHARE] of the sum, either side of it (rounding adds up over frames). */
        private const val CONFIRM_SLACK = 3
        private const val CONFIRM_SHARE = 50
        /**
         * Notches unanswered this long (sent after the content last moved, plus the lag it started
         * with): it had reached its end. A frame or two late is the app's own unevenness.
         */
        private const val EDGE_NANOS = 100_000_000L
        /** Each half has at least this many notches, and moved at least [MIN_HALF_LINES]: a line's error stays small. */
        const val MIN_HALF_NOTCHES = 4
        const val MIN_HALF_LINES = 60
        /** A drag counted only up to a frame before its end ([partial]) had at least this many notches by then. */
        const val PARTIAL_MIN_NOTCHES = 8
        /** An app moving once per this many notches or more moves in steps ([steps]). */
        private const val STEP_NOTCHES = 6f
        /** [fitted]: how many moves it looks at, and the app's lags it tries. */
        private const val FITTED = 12
        private const val LAGS = 20
        private const val LAG_NANOS = 8_000_000L
        /** A jump this large (lines) is a whole wheel notch's. */
        private const val COARSE_LINES = 12
        /** So many notches may still wait for their jump ([soFar]). */
        private const val UNANSWERED = 2
        /** A line through fewer moves than this tells too little ([steps]): 4, as a landscape phone's drag in a GTK2 text view gives 4 steps of 10 notches. */
        private const val STEPS_MIN_MOVES = 4
        /**
         * The lines through each half of the moves agree within this share ([steps]): wider than
         * [HALVES_AGREE], as the frames' timing spreads moves of several notches each by a few notches.
         */
        private const val STEPS_AGREE = 0.2
        /** Halves agreeing within this share of their average count twice. */
        const val HALVES_AGREE = 0.05f
        private const val NO_MATCH = "no match"
        private const val BLANK = "nothing to follow (a blank page)"
    }
}
