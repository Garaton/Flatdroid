package com.garathon.flatdroid.viewer.input

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * An app's touch scroll speed: how far its scroll unit (a wheel notch, or a step on Wayland)
 * moves its content, as a share of the typical unit (1 until measured). Learnt from drags
 * ([ScrollChain]) until [SETTLE_COUNT] of the latest [ScrollMeter.HISTORY] measurements agree
 * (a drag the app scrolled late or partly is outvoted), then settled, in later
 * sessions too ([saved]). A settled speed is checked on one drag in [RECHECK_EVERY], and learnt
 * again when that drag is more than [RECHECK_OFF] off. It is also learnt again from where it was
 * when the typical unit (the interface size) changed since, or the frame's height for apps that
 * scroll by a share of their window ([setup]). A drag that scrolled nothing measurable (the end of a
 * page, nothing scrollable under the finger, content that changed as it scrolled) leaves the
 * speed as it is; after [MAX_FAILURES] of those in a row only one drag in [RETRY_EVERY] is measured,
 * until one gives a value or the orientation changes. A speed that [switchesLayouts] measures every
 * drag, settled or not: which of its layouts is scrolled shows only in a measurement.
 *
 * The speed is kept as profiles, one for each layout the app scrolls by: each holds a speed for
 * portrait and one for landscape, learnt apart where the app's step follows its window
 * ([setup]'s byHeight), so a rotation goes back to the speed that orientation had. One not learnt
 * yet starts from the other orientation's, moved by the power the step follows the size with
 * (the toolkit's, else the one the app's own profiles show, else none). Apps keep one profile;
 * those that [switchesLayouts] keep up to [MAX_PROFILES]. One object is one session: it starts in the
 * profile that most often held a session's first measured drag in its orientation ([FIRST_HALF_LIFE]),
 * else the one last used.
 *
 * The first measurement replaces a starting guess (the typical unit, the toolkit's, a step back,
 * the other orientation's), so one drag already gives a speed, which later drags improve. For a
 * speed that [switchesLayouts], a drag more than [LAYOUT_OFF] off ([RECHECK_OFF] once settled: a
 * settled speed is right for its layout, so it is never learnt again from drags) is another layout.
 * So is one nearer another profile's settled speed than one still learnt. One that matches another
 * profile's speed for this orientation (a split pane say, or the toolkit's [knowLayouts]) switches
 * to it at once, and one that matches none fills a profile still without this orientation whose
 * guess is within [LAYOUT_OFF], or else starts a new profile, within [FAR_OFF] or when the drag was
 * sure. A new speed is used at once, but on trial until it settles:
 * switching to another drops it, and it isn't copied to other displays (a drag that reached the
 * content's end measures too little, once). The least used profile goes past [MAX_PROFILES]: uses
 * halve every [USES_HALF_LIFE] drags.
 *
 * A measurement more than [FAR_OFF] times away from a measured speed moves nothing alone: it is
 * held until the next one is far off the same way too (one drag can line up wrongly; two seldom
 * do, and the speed, or the new layout's, is the middle of them and later ones). Against a guess
 * (the start, the toolkit's, the other orientation's, a step back) any measurement counts at once:
 * it is closer, and a wrong one is stepped back from. A speed being learnt that
 * gives no value [STEP_BACK_AFTER] times in a row may be far too fast or slow to measure (content
 * moving too far between frames): it moves halfway back toward [lastGood], kept between sessions too.
 * Not thread-safe: main thread.
 */
class ScrollSpeed(saved: String? = null) {
    /**
     * A profile's speed in one orientation, settled or not, learnt in a frame of [rows] lines;
     * [guessed]: copied from another display ([seed]), until a drag measures it. Counted for it:
     * the drags that measured it ([drags]), those that gave no value ([fails]), and how often it
     * held a session's first measured drag ([first], fading).
     */
    private class Slot(
        var share: Float, var settled: Boolean, var rows: Int, val guessed: Boolean = false,
        var drags: Int = 0, var fails: Int = 0, var first: Float = 0f,
        /** Not settled yet since its first drag: a drag at another speed puts [before] back. */
        var trial: Boolean = false,
        /** The copy from another display a trial took the place of. */
        val before: Slot? = null,
    ) {
        /** How close a drag must be to count as this speed: a guess is only near. */
        val near: Float get() = if (guessed) LAYOUT_OFF else if (settled) RECHECK_OFF else AGREE

        /** [other]'s counts added to these (two profiles found to be one). */
        fun add(other: Slot) {
            drags += other.drags
            fails += other.fails
            first += other.first
            trial = trial && other.trial
        }
    }

    /** A layout's speed in portrait and in landscape, and how much it was used lately. */
    private class Profile(var portrait: Slot? = null, var landscape: Slot? = null, var uses: Float = 0f) {
        fun slot(landscape: Boolean) = if (landscape) this.landscape else portrait
        /** Only copied from another display, not measured on this one. */
        val seeded: Boolean get() = portrait?.guessed != false && landscape?.guessed != false
        fun put(landscape: Boolean, slot: Slot?) {
            if (landscape) this.landscape = slot else portrait = slot
        }
    }

    var share = 1f
        private set
    var settled = false
        private set
    /** The measurements so far (the saved share first), of which [share] is the median. */
    private val shares = mutableListOf<Float>()
    /** Drags in a row without a value (or an implausible one), for [MAX_FAILURES]. */
    private var failures = 0
    /** Drags passed over since [failures] reached [MAX_FAILURES], for [RETRY_EVERY]. */
    private var passed = 0
    /** Drags since the speed settled, for [RECHECK_EVERY]. */
    private var settledDrags = 0
    /** The speed when a drag last gave a value (1 until one did). */
    var lastGood = 1f
        private set
    /** [shares] holds only a starting guess, which the first measurement replaces. */
    private var guess = true
    /**
     * For apps whose step follows the size of the view scrolled (a pane), which Flatdroid can't
     * see: every drag is measured, and one at another speed switches to that layout's profile.
     */
    var switchesLayouts = false
    /** A measurement far from the speed, waiting for another far off the same way. */
    private var held: Float? = null
    /** Drags in a row that gave no value, for [STEP_BACK_AFTER]. */
    private var failedInRow = 0
    /** The app's layouts, [current] the one [share] is live for, in [landscape] or portrait. */
    private val profiles = mutableListOf(Profile())
    private var current = profiles[0]
    private var landscape = false
    /** What the live speed was learnt for: the frame's lines, and the typical unit's pixels. */
    private var rows = 0
    private var unit = 0f
    /** The frame's lines at the last [setup], and the power a guess for another size is moved by. */
    private var frameRows = 0
    private var power = 0f
    /** The first [setup] chose the profile the session starts in. */
    private var started = false
    /** This session's first measured drag was counted ([Slot.first]). */
    private var firstCounted = false

    init {
        saved?.let(::load)
    }

    /**
     * The kept form ([saved]): a line `unit=<pixels> good=<lastGood> o=<p|l> last=<n>`, then a
     * line for each profile, the `last`th (from 1) the one used last. A profile's line: for each
     * orientation it has a speed in, `p` (portrait) or `l` (landscape) followed by one letter
     * names a field of that speed (`p=<share>` itself, `r` its lines, `s` settled, `g` copied
     * from another display, `d` drags, `n` drags without a value, `f` first drags, `t` on trial); other names
     * are the profile's (`u` its uses), so never begin with `p` or `l`. A name without `=` is
     * on. Unknown names are skipped and missing ones take their defaults, so fields can be added
     * without changing how older ones read.
     */
    private fun load(saved: String) {
        val lines = saved.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val head = fields(lines.firstOrNull() ?: return)
        val read = lines.drop(1).mapNotNull { line ->
            val f = fields(line)
            Profile(slot(f, PORTRAIT), slot(f, LANDSCAPE), f["u"]?.toFloatOrNull()?.coerceAtLeast(0f) ?: 0f)
                .takeIf { it.portrait != null || it.landscape != null }
        }.take(MAX_PROFILES)
        if (read.isEmpty()) return
        profiles.clear()
        profiles += read
        unit = head["unit"]?.toFloatOrNull() ?: 0f
        lastGood = head["good"]?.toFloatOrNull()?.takeIf(::plausible) ?: 1f
        landscape = head["o"] == LANDSCAPE
        current = profiles[(head["last"]?.toIntOrNull() ?: 1).minus(1).takeIf { it in profiles.indices } ?: 0]
        live()
    }

    /** A line's fields by name; a name without a value is there as an empty one. */
    private fun fields(line: String): Map<String, String> = line.split(' ').filter { it.isNotEmpty() }.associate { token ->
        val at = token.indexOf('=')
        if (at < 0) token to "" else token.substring(0, at) to token.substring(at + 1)
    }

    /** The speed in orientation [o] (`p` or `l`) of a profile's fields, or null without one. */
    private fun slot(f: Map<String, String>, o: String): Slot? {
        val share = f[o]?.toFloatOrNull()?.takeIf(::plausible) ?: return null
        return Slot(
            share, "${o}s" in f, f["${o}r"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0, "${o}g" in f,
            drags = f["${o}d"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            fails = f["${o}n"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            first = f["${o}f"]?.toFloatOrNull()?.coerceAtLeast(0f) ?: 0f,
            trial = "${o}t" in f,
        )
    }

    /** The live speed from [current]'s slot for this orientation, or a guess from its other one. */
    private fun live() {
        held = null
        shares.clear()
        val slot = current.slot(landscape)
        if (slot != null && slot.guessed) {
            // Copied from another display: the first drag replaces it.
            share = slot.share
            rows = slot.rows
            settled = false
            guess = true
            shares += share
            return
        }
        if (slot != null) {
            share = slot.share
            settled = slot.settled
            rows = slot.rows
            guess = false
            shares += share
            return
        }
        settled = false
        guess = true
        val other = current.slot(!landscape) ?: return
        share = other.share
        rows = other.rows
        shares += share
    }

    /** The live speed into [current]'s slot, once measured (its counts kept; a copy's start again). */
    private fun store() {
        if (guess || shares.isEmpty()) return
        val slot = current.slot(landscape)
        if (slot != null && !slot.guessed) {
            slot.share = share
            slot.settled = settled
            if (settled) slot.trial = false
            slot.rows = rows
        } else {
            current.put(landscape, Slot(share, settled, rows, trial = switchesLayouts && !settled, before = slot))
        }
    }

    /** [profile]'s guess for this orientation, from its other one moved to [frameRows]. */
    private fun guessed(profile: Profile): Float? {
        val other = profile.slot(!landscape) ?: return null
        if (other.rows <= 0 || frameRows <= 0) return other.share
        return (other.share * (frameRows.toFloat() / other.rows).pow(power)).coerceIn(MIN_PLAUSIBLE, PLAUSIBLE)
    }

    /**
     * The power the app's step follows its size with, from its profiles that know both
     * orientations (their middle, 0 to 1), or null without one.
     */
    private fun ownPower(): Float? {
        val powers = profiles.mapNotNull { p ->
            val a = p.portrait ?: return@mapNotNull null
            val b = p.landscape ?: return@mapNotNull null
            if (a.rows <= 0 || b.rows <= 0 || abs(a.rows - b.rows) < a.rows / 10) return@mapNotNull null
            (ln(b.share / a.share) / ln(b.rows.toFloat() / a.rows)).coerceIn(0f, 1f)
        }
        return if (powers.isEmpty()) null else ScrollMeter.median(powers)
    }

    /** [knowLayouts] ran this session. */
    private var layoutsKnown = false

    /**
     * The speeds apps of this one's toolkit move by in their layouts (measured on this display in
     * a frame of [rows] lines in portrait), once a session: each the app has no profile for yet is
     * added, and one copied from another display near it gives way to it (measured here).
     */
    fun knowLayouts(layouts: List<Float>, rows: Int = 0) {
        if (layoutsKnown) return
        layoutsKnown = true
        for (v in layouts.filter(::plausible)) {
            if (profiles.any { p -> p.portrait?.let { !it.guessed && abs(it.share - v) <= it.share * AGREE } == true }) continue
            val copy = profiles.filter { it.seeded }.firstOrNull { p -> p.portrait?.let { abs(it.share - v) <= it.share * LAYOUT_OFF } == true }
            if (copy != null) {
                copy.portrait = Slot(v, false, rows)
                if (copy === current && !landscape) live()
                continue
            }
            if (profiles.size >= MAX_PROFILES) profiles.filter { it !== current && it.seeded }.minByOrNull { it.uses }?.let { profiles.remove(it) } ?: break
            profiles += Profile(Slot(v, false, rows))
        }
    }

    /**
     * The app's profiles on another display ([from]), each speed times [factor] (the toolkit's
     * between the two displays), as guesses this one learns from: replaces what was copied before,
     * and leaves out what this display already has near (learnt, or the toolkit's own).
     */
    fun seed(from: ScrollSpeed, factor: Float) {
        from.store()
        val wasCurrent = current.seeded
        profiles.removeAll { it.seeded && it !== current }
        for (theirs in from.profiles.filter { !it.seeded }) {
            fun copied(slot: Slot?) = slot?.takeIf { !it.guessed && !it.trial }?.let {
                Slot((it.share * factor).coerceIn(MIN_PLAUSIBLE, PLAUSIBLE), false, it.rows, guessed = true)
            }
            val copy = Profile(copied(theirs.portrait), copied(theirs.landscape))
            if (copy.portrait == null && copy.landscape == null) continue
            val near = profiles.any { p ->
                listOf(false, true).any { o ->
                    val a = p.slot(o)
                    val b = copy.slot(o)
                    a != null && b != null && !a.guessed && abs(a.share - b.share) <= a.share * LAYOUT_OFF
                }
            }
            if (near) continue
            if (profiles.size >= MAX_PROFILES) break
            profiles += copy
        }
        if (wasCurrent) {
            // The live guess was a copy: start again from the first copy, or the first profile.
            profiles.remove(current)
            if (profiles.isEmpty()) profiles += Profile()
            current = profiles.firstOrNull { it.seeded } ?: profiles[0]
            live()
        }
    }

    /** Switches to [profile], the live speed kept in the one before unless it was only on trial ([Slot.trial]). */
    private fun switchTo(profile: Profile) {
        store()
        for (p in profiles) if (p !== profile) for (o in listOf(false, true)) {
            p.slot(o)?.takeIf { it.trial }?.let { p.put(o, it.before) }
        }
        profiles.removeAll { it !== profile && it.portrait == null && it.landscape == null }
        current = profile
        live()
    }

    /** A drag was measured for [current]: uses counted, the speed kept, profiles alike merged, the least used dropped past [MAX_PROFILES]. */
    private fun used() {
        for (p in profiles) p.uses *= USES_DECAY
        current.uses += 1f
        store()
        val mine = current.slot(landscape) ?: return
        mine.drags++
        if (!firstCounted) {
            firstCounted = true
            for (p in profiles) p.slot(landscape)?.let { it.first *= FIRST_DECAY }
            mine.first += 1f
        }
        profiles.removeAll { p ->
            if (p === current) return@removeAll false
            val same = p.slot(landscape)?.let { abs(it.share - mine.share) <= mine.share * it.near } ?: return@removeAll false
            val otherMine = current.slot(!landscape)
            val otherTheirs = p.slot(!landscape)
            val fits = otherMine == null || otherTheirs == null || abs(otherMine.share - otherTheirs.share) <= otherMine.share * AGREE
            (same && fits).also {
                if (it) {
                    p.slot(landscape)?.let(mine::add)
                    if (otherMine == null) current.put(!landscape, otherTheirs) else otherTheirs?.let(otherMine::add)
                    current.uses += p.uses
                }
            }
        }
        while (profiles.size > MAX_PROFILES) profiles.remove(profiles.filter { it !== current }.minBy { it.uses })
    }

    /**
     * The profile a session in [landscape] (or portrait) starts in: the one most often first there,
     * else the one last used; and whether it was the first.
     */
    private fun startProfile(landscape: Boolean): Pair<Profile, Boolean> {
        val best = profiles.filter { p -> p.slot(landscape)?.let { !it.guessed && !it.trial } == true }.maxByOrNull { it.slot(landscape)!!.first }
        val most = best?.slot(landscape)?.first ?: 0f
        val mine = current.slot(landscape)?.takeIf { !it.guessed && !it.trial }?.first ?: 0f
        return when {
            best == null || most <= 0f -> current to false
            mine >= most -> current to true
            else -> best to true
        }
    }

    /**
     * The session's frame has [rows] lines (in the app's own pixels: the framebuffer's over the
     * Interface size, as its steps follow), in [landscape] (null: as before) and a typical unit of
     * [unit] pixels. Where the app's step depends on its size ([byHeight], [Toolkit.scrollsByHeight])
     * each orientation has its own speed: a rotation goes to the other's, learnt or guessed. Within
     * one, a settled speed learnt for another unit is learnt again, and for another size where
     * [byHeight]: where the step grows as the size to the [power] ([Toolkit.heightPower], else the
     * app's own), the speed is first moved by as much, so the new size is learnt from close by.
     * What changed, for the log, or null.
     */
    fun setup(rows: Int, unit: Float, byHeight: Boolean = true, power: Float? = null, landscape: Boolean? = null): String? {
        val now = byHeight && (landscape ?: this.landscape)
        frameRows = rows
        this.power = if (byHeight) power ?: ownPower() ?: 0f else 0f
        var change: String? = null
        if (!started) {
            started = true
            val (pick, first) = startProfile(now)
            if (pick !== current) {
                switchTo(pick)
                this.landscape = now
                live()
            }
            if (profiles.size > 1) {
                change = "%s: profile %d of %d (%s): %.2f".format(
                    Locale.ROOT, if (now) "landscape" else "portrait", profiles.indexOf(current) + 1, profiles.size,
                    if (first) "most often first" else "last used", share,
                )
            }
        }
        if (now != this.landscape) {
            store()
            this.landscape = now
            live()
            failures = 0
            val name = if (now) "landscape" else "portrait"
            change = if (!guess) "%s: %.2f, as learnt".format(Locale.ROOT, name, share)
                else if (shares.isEmpty()) "$name: not learnt yet"
                else "$name: from the other's %.2f".format(Locale.ROOT, share)
        }
        if ((rows == this.rows || !byHeight) && abs(unit - this.unit) < 0.01f) {
            this.rows = rows
            return change
        }
        if (byHeight && this.power != 0f && rows > 0 && this.rows > 0 && rows != this.rows) {
            val factor = (rows.toFloat() / this.rows).pow(this.power)
            share = (share * factor).coerceIn(MIN_PLAUSIBLE, PLAUSIBLE)
            lastGood = (lastGood * factor).coerceIn(MIN_PLAUSIBLE, PLAUSIBLE)
            for (i in shares.indices) shares[i] = (shares[i] * factor).coerceIn(MIN_PLAUSIBLE, PLAUSIBLE)
            held = null
            change = change?.let { "$it, moved to %.2f for %d lines".format(Locale.ROOT, share, rows) }
        }
        if (settled) {
            settled = false
            shares.clear()
            shares += share
        }
        this.rows = rows
        this.unit = unit
        return change
    }

    /** Measured at least once (or saved). */
    val known: Boolean get() = shares.isNotEmpty()

    /**
     * Not measured or saved: starts from [share] (the app's toolkit's, measured in a frame of
     * [rows] rows, 0 for unknown), learnt from there.
     */
    fun start(share: Float, rows: Int = 0) {
        if (known || !plausible(share)) return
        if (this.rows == 0) this.rows = rows
        this.share = share
        lastGood = share
        shares += share
    }

    /** Every drag is still worth measuring to learn the speed. */
    val measuring: Boolean get() = !settled && (switchesLayouts || failures < MAX_FAILURES)

    /** A drag starts: whether to measure it (while learning, for its layout, or to check a settled speed). */
    fun measures(): Boolean {
        if (measuring || switchesLayouts) return true
        if (!settled) return ++passed % RETRY_EVERY == 0
        settledDrags++
        return settledDrags % RECHECK_EVERY == 0
    }

    /**
     * A measurement: the unit moved the content [measured] times the typical unit, or null when it
     * gave no value; [halves], each half of the drag's, when they agree (two measurements); [sure]:
     * confirmed by the drag's ends or halves, not only where the content settled. What came of it,
     * for the log.
     */
    fun measured(measured: Float?, halves: Pair<Float, Float>? = null, sure: Boolean = halves != null): String {
        if (measured == null) {
            failures++
            current.slot(landscape)?.takeIf { !it.guessed }?.let { it.fails++ }
            if (settled || ++failedInRow < STEP_BACK_AFTER || abs(share - lastGood) <= lastGood * AGREE) return "no value"
            failedInRow = 0
            held = null
            share = sqrt(share * lastGood)
            shares.clear()
            shares += share
            guess = true
            return "no value, %d in a row: back to %.2f, toward %.2f".format(Locale.ROOT, STEP_BACK_AFTER, share, lastGood)
        }
        if (!plausible(measured)) {
            failures++
            current.slot(landscape)?.takeIf { !it.guessed }?.let { it.fails++ }
            return "dropped (far from what apps move)"
        }
        failedInRow = 0
        failures = 0
        lastGood = share
        // A drag's halves are one measurement, however well they agree.
        val value = halves?.takeIf { plausible(it.first) && plausible(it.second) }?.let { (it.first + it.second) / 2 } ?: measured
        if (switchesLayouts && (guess || abs(value - share) > share * (if (settled) RECHECK_OFF else LAYOUT_OFF) || nearerSettled(value))) {
            // Another layout: one seen before in this orientation at once; else one only seen in the
            // other whose guess is close, or a new one, from this drag (far off, only when the drag
            // was sure or a second one agrees: a fluke costs one drag, as the old layout comes back
            // as one seen before). A guess the drag replaces anyway, unless another profile knows the speed.
            val others = profiles.filter { it !== current }
            // Profiles alike in this orientation may differ in the other: the most used of them.
            val known = others.mapNotNull { p -> p.slot(landscape)?.let { p to it } }
                .filter { (_, slot) -> abs(slot.share - value) <= slot.share * slot.near }.maxByOrNull { it.first.uses }
            val unlearnt = if (known != null || guess) null else others.filter { it.slot(landscape) == null }
                .mapNotNull { p -> guessed(p)?.let { p to it } }
                .filter { (_, v) -> abs(v - value) <= v * LAYOUT_OFF }.minByOrNull { abs(it.second - value) }
            val near = value <= share * FAR_OFF && value >= share / FAR_OFF
            val waited = held?.takeIf { !near && (it > share) == (value > share) }
            if (known != null || (!guess && (unlearnt != null || sure || near || waited != null))) {
                switchTo(known?.first ?: unlearnt?.first ?: Profile().also { profiles += it })
                // A settled speed stays as it is; one still learnt takes the drag in.
                if (!settled) {
                    shares.clear()
                    if (known != null) known.second.takeIf { !it.guessed }?.let { shares += it.share } else waited?.let { shares += it }
                    shares += value
                    share = ScrollMeter.median(shares)
                }
                guess = false
                // Measured in this frame, whatever the one the other orientation's was.
                if (frameRows > 0) rows = frameRows
                used()
                return when {
                    known?.second?.guessed == true -> "another layout, from another display: %.2f".format(Locale.ROOT, share)
                    known != null -> "another layout, seen before: %.2f".format(Locale.ROOT, share)
                    unlearnt != null -> "another layout, seen in the other orientation: %.2f".format(Locale.ROOT, share)
                    else -> "another layout: from %.2f".format(Locale.ROOT, share)
                }
            }
        }
        // Far off a measured speed: held until another is far off the same way, then both count.
        // Any measurement replaces a guess at once (the start, the other orientation's, a step
        // back, the toolkit's): it is closer than the guess, and drags without a value in a row
        // step back toward the guess ([STEP_BACK_AFTER]).
        val agreed = if (!guess && (value > share * FAR_OFF || value < share / FAR_OFF)) {
            val waiting = held
            if (waiting == null || (waiting > share) != (value > share)) {
                held = value
                return "held: %.2f is far from %.2f, until another is too".format(Locale.ROOT, value, share)
            }
            waiting
        } else {
            null
        }
        held = null
        if (settled) {
            if (abs(value - share) <= share * RECHECK_OFF) {
                if (switchesLayouts) used()
                return "checked: %.2f still holds".format(Locale.ROOT, share)
            }
            // Learnt again: the old speed stays until measurements outvote it.
            settled = false
            shares.clear()
            shares += share
            agreed?.let { shares += it }
            shares += value
            share = ScrollMeter.median(shares)
            used()
            return "checked: was off, learning again from %.2f".format(Locale.ROOT, share)
        }
        if (guess) shares.clear()
        guess = false
        agreed?.let { shares += it }
        shares += value
        while (shares.size > ScrollMeter.HISTORY) shares.removeAt(0)
        share = ScrollMeter.median(shares)
        settled = shares.count { abs(it - share) <= share * AGREE } >= SETTLE_COUNT
        if (settled) settledDrags = 0
        used()
        return "using %.2f%s".format(Locale.ROOT, share, if (settled) ", settled" else "")
    }

    /** Not settled itself, the speed is further from [value] than another layout's settled one that it fits. */
    private fun nearerSettled(value: Float) = !settled && profiles.any { p ->
        val slot = p.slot(landscape)
        p !== current && slot != null && slot.settled && abs(slot.share - value) <= slot.share * slot.near &&
            abs(slot.share - value) < abs(share - value)
    }

    /** How much the profiles were used lately, all told. */
    val uses: Float get() = profiles.fold(0f) { sum, p -> sum + p.uses }

    /** Layouts kept (one unless it [switchesLayouts], or the toolkit's are known). */
    internal val profileCount: Int get() = profiles.size

    /** The speed as kept between sessions ([load]'s form). */
    fun saved(): String {
        store()
        val kept = profiles.filter { it.portrait != null || it.landscape != null }
        fun text(o: String, slot: Slot?): String {
            slot ?: return ""
            val f = StringBuilder("%s=%.3f %sr=%d".format(Locale.ROOT, o, slot.share, o, slot.rows))
            if (slot.settled) f.append(" ${o}s")
            if (slot.guessed) f.append(" ${o}g")
            if (slot.trial) f.append(" ${o}t")
            if (slot.drags > 0) f.append(" ${o}d=${slot.drags}")
            if (slot.fails > 0) f.append(" ${o}n=${slot.fails}")
            if (slot.first >= 0.005f) f.append(" %sf=%.2f".format(Locale.ROOT, o, slot.first))
            return f.append(' ').toString()
        }
        val head = "unit=%.2f good=%.3f o=%s last=%d".format(
            Locale.ROOT, unit, lastGood, if (landscape) LANDSCAPE else PORTRAIT, kept.indexOf(current).coerceAtLeast(0) + 1,
        )
        return (listOf(head) + kept.map { "${text(PORTRAIT, it.portrait)}${text(LANDSCAPE, it.landscape)}u=%.2f".format(Locale.ROOT, it.uses) })
            .joinToString("\n")
    }

    private fun plausible(share: Float) = share in MIN_PLAUSIBLE..PLAUSIBLE

    companion object {
        /**
         * Measurements among the latest [ScrollMeter.HISTORY] that settle the speed when they agree
         * within [AGREE] of it (a share of it), as close as another layout's speed not settled must be to be switched to.
         */
        const val SETTLE_COUNT = 4
        const val AGREE = 0.1f
        /**
         * A drag this far off (a share of the speed) is another layout for a speed that switches
         * layouts and isn't settled: one app's drags vary by up to about 16% (a text editor's lines).
         */
        const val LAYOUT_OFF = 0.25f
        /** Layouts a speed that switches between them keeps (each way, on each display). */
        const val MAX_PROFILES = 10
        /** A profile's uses halve every this many measured drags, so one used a lot long ago gives way. */
        const val USES_HALF_LIFE = 50
        private val USES_DECAY = 0.5f.pow(1f / USES_HALF_LIFE)
        /** A speed's count of first drags halves every this many sessions in its orientation, so a habit that changed wins soon. */
        const val FIRST_HALF_LIFE = 10
        private val FIRST_DECAY = 0.5f.pow(1f / FIRST_HALF_LIFE)
        /** A settled speed is measured again on one drag in this many. */
        const val RECHECK_EVERY = 10
        /** A check this far off (a share of the speed) learns the speed again, or is another layout ([switchesLayouts]). */
        const val RECHECK_OFF = 0.15f
        /** A measurement this many times above or below the speed waits for another that agrees. */
        const val FAR_OFF = 2f
        /** Drags in a row without a value after which a speed being learnt moves back halfway. */
        const val STEP_BACK_AFTER = 5
        /**
         * Beyond this many times the typical unit a measurement went wrong. Most apps move at most
         * three times it, but one whose step is a share of its view moved over nine times it
         * sideways, in a view 1580 pixels wide.
         */
        const val PLAUSIBLE = 16f
        /**
         * The least: a wheel notch can move far less than the typical unit (a Gecko browser's
         * picture row on X11 moved 10 pixels a notch against 100), beyond this a measurement went wrong.
         */
        const val MIN_PLAUSIBLE = 1 / 16f
        /**
         * Drags in a row without a value after which a session measures only one in [RETRY_EVERY]
         * (sparse or repetitive content fails often; a try costs little). One with a value counts
         * again from 0.
         */
        const val MAX_FAILURES = 20
        const val RETRY_EVERY = 5
        private const val PORTRAIT = "p"
        private const val LANDSCAPE = "l"
    }
}
