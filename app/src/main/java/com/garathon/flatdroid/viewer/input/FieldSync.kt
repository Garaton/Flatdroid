package com.garathon.flatdroid.viewer.input

/**
 * Which of an app's reports of its text field ([TextBridge]) tell its state now. Apps report
 * differently, and nothing in a report says which kind it is:
 * - GTK 3 answers each edit (a replacement in two steps), tells nothing of a tap or key by itself,
 *   and as it takes one reports its state from before it ("by other").
 * - Qt applies edits without answering them, and reports every change a tap or key makes.
 * - Firefox answers edits and reports taps.
 * - Chromium reports late: after an edit, often the state from before it.
 *
 * So a report is the app's state unless it is one the copy went through lately ([sent]: a late
 * answer), or, after a tap or key ([letGo]), the state from before it.
 *
 * Some apps answer an edit with a state no app following the protocol reaches ([Verdict.WRONG]):
 * the composing text counted as their text, or a deletion left out. Their reports can't be
 * followed, so their field gets the keyboard's edits as keys.
 */
class FieldSync {
    /** The app's side of the field: its text and cursor (a composing text isn't the app's yet). */
    data class State(val text: String, val cursor: Int) {
        /**
         * [other] is the same place, told with more or less of the lines around it. GTK 4 tells the cursor's
         * line and as far as three words to each side, so where its text begins and ends changes as words are
         * typed. Only whole lines may be missing: an app that leaves out part of the cursor's own line tells something else.
         */
        fun sameAs(other: State): Boolean {
            if (this == other) return true
            val at = cursor.coerceIn(0, text.length)
            val otherAt = other.cursor.coerceIn(0, other.text.length)
            val long = if (at >= otherAt) text.substring(0, at) else other.text.substring(0, otherAt)
            val short = if (at >= otherAt) other.text.substring(0, otherAt) else text.substring(0, at)
            if (long.length != short.length && (short.isEmpty() || long.length - short.length > long.lastIndexOf('\n') + 1)) return false
            if (!long.endsWith(short)) return false
            val after = text.substring(at)
            val otherAfter = other.text.substring(otherAt)
            val longAfter = if (after.length >= otherAfter.length) after else otherAfter
            val shortAfter = if (after.length >= otherAfter.length) otherAfter else after
            return longAfter.startsWith(shortAfter) && (longAfter.length == shortAfter.length || longAfter.indexOf('\n') in 0..shortAfter.length)
        }
    }

    /** What a tap or key may do in the app ([letGo]). */
    enum class Press {
        /** Moves the cursor, with nothing selected before or after: the app may be asked as soon as it has taken it. */
        MOVE,
        /** Moves the cursor, but a selection may stay until the button is let go: the app is asked only later ([asked]). */
        MOVE_LATER,
        /** May select (a double tap, a hold or drag, a mouse, a modifier key): only a selection the app tells is sure. */
        SELECT,
    }

    /** What to do with a report ([report]). */
    enum class Verdict {
        /** It is the app's state: the copy becomes it. */
        ADOPT,
        /** The app reached a state the edit would leave only done wrong ([sent]'s `wrong`): its reports can't be followed. */
        WRONG,
        /** The app counts the composing text as its own ([sent]'s `counting`): its reports are right, read that way. */
        COUNTED,
        /** The copy shows it already. */
        IN_SYNC,
        /** It doesn't tell the app's state now: left out. */
        LATE,
        /** Left out, but the app has taken the tap or key now: asking it where its cursor is tells. */
        ASK,
        /**
         * The answer to asking says the cursor stayed, but the app may not have taken the tap yet
         * (it didn't tell as it took it): asked again a little later, that answer is taken.
         */
        ASK_AGAIN,
    }

    /** The states the copy went through with the keyboard's edits, with when: the app may still report them. */
    private val recent = ArrayDeque<Pair<State, Long>>()
    /** States the edits would leave only if the app did them wrong, with when. */
    private val wrongs = ArrayDeque<Pair<State, Long>>()
    /** What an app that counts the composing text as its own tells after the edits, with when. */
    private val counted = ArrayDeque<Pair<State, Long>>()

    /** A tap or key went to the app, which hasn't told yet where its cursor went. */
    var unsure = false
        private set
    /** The app's state before it, when known: a report of it doesn't tell the cursor moved. */
    var before: State? = null
        private set
    private var press = Press.MOVE
    /** How often the app was asked where its cursor is since. */
    var asks = 0
        private set
    val asked: Boolean get() = asks > 0
    /** The app told its state as it took the tap or key: it has taken it. */
    var took = false
        private set
    /** The keyboard edited meanwhile (on an empty copy): the app's answer tells its state. */
    private var edited = false
    /** Keys went meanwhile (the keyboard deleting): the app takes them before it can be asked. */
    private var keyed = false

    /**
     * The keyboard's edit took the app from [from] to [after], through [between] (GTK 3 answers a
     * replacement in two steps). Kept while [unsure] too, when the copy holds only what the
     * keyboard typed since: the answer may come after the next tap or key, and taken then for the
     * app's state, a word typed on the line before an Enter was replaced on the line after it,
     * deleting the Enter (typing a letter and Enter fast in a GTK 3 editor).
     *
     * [wrong]: the states the edit leaves when the app does it wrong (it leaves out the deletion).
     * [counting]: what an app tells that counts the composing text as its own. One the copy also
     * went through is neither.
     */
    fun sent(after: State, now: Long, between: State? = null, from: State? = null, wrong: List<State> = emptyList(), counting: State? = null) {
        if (unsure) edited = true
        val states = listOfNotNull(from, between, after)
        for (state in states) recent.addLast(state to now)
        wrongs.removeAll { (wrong, _) -> states.any(wrong::sameAs) }
        for (state in wrong) if (state !in states) wrongs.addLast(state to now)
        counted.removeAll { (told, _) -> states.any(told::sameAs) }
        if (counting != null && counting !in states) counted.addLast(counting to now)
    }

    /** The keyboard's keys went to the app (Backspace on an empty copy). */
    fun keysSent() {
        if (unsure) keyed = true
    }

    /** A tap or key goes to the app; [state] is what the copy showed (null: unknown). */
    fun letGo(state: State?, press: Press) {
        before = if (unsure) null else state
        unsure = true
        this.press = press
        asks = 0
        took = false
        edited = false
        keyed = false
    }

    /** The app is asked where its cursor is (an empty edit). */
    fun ask() {
        asks++
    }

    /** The app hasn't answered asking ([ask]): an app that tells every change has nothing to tell, so the cursor stayed. */
    fun stayed(): State? = before?.takeIf { unsure && asked }

    /** [state] is from before the last tap or key, or one the copy went through lately: it doesn't tell how the app takes the edits since. */
    fun known(state: State, now: Long): Boolean =
        before?.sameAs(state) == true || recent.any { (it, at) -> now - at <= ANSWER_MS && it.sameAs(state) }

    /** The copy now shows the app's state. */
    fun adopted() {
        unsure = false
        before = null
        asks = 0
        took = false
        edited = false
        keyed = false
        recent.clear()
    }

    /**
     * The app reports [state] ([selected]: with a selection; [byOther]: as its own change, not as
     * an answer; [inSync]: what the copy shows).
     */
    fun report(state: State, selected: Boolean, byOther: Boolean, inSync: Boolean, now: Long): Verdict =
        verdict(state, selected, byOther, inSync, now).also { if (it == Verdict.ADOPT) adopted() }

    private fun verdict(state: State, selected: Boolean, byOther: Boolean, inSync: Boolean, now: Long): Verdict {
        while (recent.isNotEmpty() && now - recent.first().second > ANSWER_MS) recent.removeFirst()
        while (wrongs.isNotEmpty() && now - wrongs.first().second > ANSWER_MS) wrongs.removeFirst()
        while (counted.isNotEmpty() && now - counted.first().second > ANSWER_MS) counted.removeFirst()
        val late = recent.any { it.first.sameAs(state) }
        if (!late && wrongs.any { it.first.sameAs(state) }) return Verdict.WRONG
        if (!late && counted.any { it.first.sameAs(state) }) {
            // The ones before are the app's states too, and may still be told.
            recent.addAll(counted)
            counted.clear()
            return Verdict.COUNTED
        }
        if (!unsure) {
            return when {
                inSync -> Verdict.IN_SYNC
                late -> Verdict.LATE
                else -> Verdict.ADOPT
            }
        }
        if (byOther) {
            // GTK 3 tells its state as it takes a tap or key, before acting on it: asked now,
            // its answer tells. Another app telling where a tap went is taken.
            if (before?.sameAs(state) == false && press != Press.SELECT && !keyed) return Verdict.ADOPT
            if (!asked) took = true
            return when {
                // Told as the question was on its way: GTK leaves one unanswered that is older than what it last told.
                asked && asks < MAX_CROSSED -> Verdict.ASK
                (press == Press.MOVE || keyed) && !asked -> Verdict.ASK
                else -> Verdict.LATE
            }
        }
        // In a field that was empty before the tap, a report equal to the copy can only be its state.
        if (edited) return if (late && !(inSync && before?.text?.isEmpty() == true)) Verdict.LATE else Verdict.ADOPT
        val unmoved = before?.sameAs(state) == true
        return when {
            press == Press.SELECT -> if (selected) Verdict.ADOPT else Verdict.LATE
            // GTK 3 had taken the tap when it was asked: its answer is its state.
            asked && took -> Verdict.ADOPT
            asked && unmoved -> if (asks > 1) Verdict.ADOPT else Verdict.ASK_AGAIN
            // An answer to an edit before the tap, or the state from before it.
            late || unmoved -> Verdict.LATE
            else -> Verdict.ADOPT
        }
    }

    companion object {
        /**
         * [state] shows that the app has taken the keyboard's Enters and what was typed after the last one, [typed]:
         * [above] are the lines before it, the nearest last, as the keyboard typed them. The app may have put an
         * indentation in front. When it could as well be a state from an earlier line (the same letter on each), it shows nothing.
         */
        fun hasTaken(state: State, above: List<String>, typed: State): Boolean {
            val cursor = state.cursor.coerceIn(0, state.text.length)
            val told = state.text.substring(0, cursor).split('\n')
            val at = typed.cursor.coerceIn(0, typed.text.length)
            val line = typed.text.substring(0, at)
            if (told.last().trimStart() != line.trimStart() || state.text.substring(cursor).substringBefore('\n') != typed.text.substring(at)) return false
            // An app that tells the cursor's line alone (GTK 3).
            if (told.size == 1) return line.isNotBlank() && above.none { it.trimStart().startsWith(line.trimStart()) }
            return follows(told, above) && above.indices.none { above[it].trimStart().startsWith(line.trimStart()) && follows(told, above.subList(0, it)) }
        }

        /** The lines [told] above the cursor's are the last ones of [above]. The topmost of either may be a part. */
        private fun follows(told: List<String>, above: List<String>): Boolean {
            val count = minOf(told.size - 1, above.size)
            return (1..count).all { i ->
                val a = told[told.size - 1 - i].trim()
                val b = above[above.size - i].trim()
                a == b || i == count && (a.endsWith(b) || b.endsWith(a))
            }
        }

        /** How long an app may take to answer an edit: later, a report of the same state is the app's own. */
        const val ANSWER_MS = 1000L
        /** How long after asking an app that doesn't answer ([stayed]) its cursor is taken to have stayed. */
        const val STAYED_MS = 400L
        /** How long after an answer that may be early the app is asked again ([Verdict.ASK_AGAIN]). */
        const val ASK_AGAIN_MS = 300L
        /** How often it is asked when its own reports cross the question. */
        const val MAX_CROSSED = 3
        /** How long after typing on a new line the app is asked whether it has got there. */
        const val ASK_TYPED_MS = 150L
        /** An app that told its text this long after the last key has taken it, whatever it made of it. */
        const val TAKEN_MS = 1000L
        /** How often it is asked: an app may not answer. */
        const val MAX_ASKS = 8
    }
}
