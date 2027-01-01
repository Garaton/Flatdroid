package com.garathon.flatdroid.viewer.input

import android.os.Build
import android.os.SystemClock
import android.text.Editable
import android.text.Selection
import android.text.SpannableStringBuilder
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.SurroundingText
import android.view.inputmethod.TextAttribute
import androidx.annotation.RequiresApi
import com.garathon.flatdroid.util.debug.DebugLog
import java.text.BreakIterator
import kotlin.math.max
import kotlin.math.min

/**
 * Android's keyboard on an app's text field ([TextField]), as a desktop input method: the keyboard
 * reads the text around the cursor from a copy kept here (so it can suggest, correct and capitalize),
 * and its edits go to the app ([edit]): composing text is shown in the app as it is typed, then
 * committed. The copy follows the app's reports ([appChanged]) that tell its state now ([FieldSync]):
 * not the answers to edits still on their way, and not, after a tap, the state from before it.
 *
 * What the protocol can't do goes as keys: Enter, and moving the cursor (arrow keys, as many as
 * the move). An app that doesn't tell its text ([TextField.textKnown]) gets every edit as keys
 * ([byKeys]): without its text it can't place the protocol's deletions, and so does one whose
 * reports don't follow the edits ([distrusted]). Key events from the
 * keyboard reach the view as a hardware keyboard's do. The keyboard is told where the selection
 * and the composing text are once per batch of its edits, so it never sees a state between two
 * of them (it would act on it).
 */
class TextBridge(
    private val view: View,
    private val keys: ViewerKeys,
    field: TextField,
    private val edit: WaylandClientEdit,
    /**
     * The connection this one replaces: while it was [waiting], this one goes on waiting, and when
     * it started the keyboard over itself, this one goes on from its copy.
     */
    previous: TextBridge? = null,
    /** The keyboard uses this connection now ([use]). Returns the one the view had in its place, if the keyboard never used that. */
    private val onUse: (TextBridge) -> TextBridge? = { null },
    /** Text longer than [MAX_TYPED] committed at once (a keyboard pasting) that would go as keys: not typed. */
    private val longText: (String) -> Unit = {},
) : BaseInputConnection(view, true) {
    private val mirror = SpannableStringBuilder()
    private val imm = view.context.getSystemService(InputMethodManager::class.java)
    /** Batches of edits open ([beginBatchEdit]): the keyboard is told only when the last ends. */
    private var batch = 0
    /**
     * The composing text is a word already typed that the keyboard took up again
     * ([setComposingRegion]): the app still shows it as plain text, until the keyboard changes it.
     */
    private var takenUp = false
    /** Keys sent by the bridge itself, whose answer it already waits for ([setSelection]). */
    private var ownKeys = false
    /** The keyboard's Enter is on its way to the app ([commitText]). */
    private var sendingEnter = false
    /**
     * What the app is unsure of came from the keyboard's own Enter: the cursor went to a line's
     * start, so the keyboard keeps its suggestions ([waiting]).
     */
    private var entered = false
    /**
     * The app tells its text ([TextField.textKnown]). When it doesn't, the copy holds only what the
     * keyboard typed since the cursor last moved, the app's answers are left out, and what is
     * being composed is the app's text already ([byKeys]).
     */
    private var textKnown: Boolean = field.textKnown && previous?.distrusted != true
    /**
     * The app answered an edit with a state it reaches only by doing it wrong ([FieldSync.Verdict.WRONG]):
     * its reports are left out, and the field gets the keyboard's edits as keys ([byKeys]), until
     * the app leaves it (a new field starts without [previous]).
     */
    private var distrusted: Boolean = previous?.distrusted == true
    /** The app's last report. While its text isn't followed it gets no composing text either, so the report is right about the word before its cursor. */
    private var told: TextField? = previous?.told
    /** The app left a deletion out: only keys delete in it. */
    private var skipsDeletions: Boolean = previous?.skipsDeletions == true
    /** The last edit sent deleted something. */
    private var lastDeletes = false
    /**
     * The app puts the text being composed into its own, and tells it as that (editors do that keep
     * one text for both). Its reports are right otherwise, so they are read that way ([toldState]).
     */
    private var countsComposing: Boolean = previous?.countsComposing == true
    /** What the keyboard was last told: selection start and end, composing start and end. */
    private var reported = IntArray(4) { -2 }
    /**
     * In an app that doesn't tell its text: a tap put the cursor somewhere unknown, and the
     * keyboard hasn't typed since ([waiting]).
     */
    private var tapped = false
    /**
     * Made while [waiting]: the keyboard was started without suggestions. Whenever that no longer
     * matches, the keyboard starts over ([report]).
     */
    private val quiet = previous?.waiting == true
    /** This connection started the keyboard over: the next one goes on from it. */
    private var restarting = false
    /** Goes on from [previous]: it was waiting, or started the keyboard over. */
    private val goesOn = previous != null && previous.textKnown == textKnown && (quiet || previous.restarting)
    /**
     * Which of the app's reports tell its state now. While it is unsure (a tap or key went to the
     * app, which hasn't told yet where its cursor went), the copy is empty, so the keyboard offers
     * nothing for a place that may be wrong, and no word is taken up.
     */
    private var sync: FieldSync = if (goesOn && previous != null) previous.sync else FieldSync()
    /** What the app showed before the edit just sent, and what its deletion leaves before the text that replaces it ([send]). */
    private var from: FieldSync.State? = null
    private var between: FieldSync.State? = null
    /** What the edit just sent leaves when the app does it wrong ([FieldSync.sent]). */
    private var wrong = emptyList<FieldSync.State>()
    /** With [countsComposing], what the app told before the edit just sent. */
    private var toldBefore: FieldSync.State? = null
    /** What the app tells after the edit just sent when it counts the composing text ([FieldSync.Verdict.COUNTED]). */
    private var counted: FieldSync.State? = null
    /**
     * The keyboard's Enter went to the app, which hasn't told yet that it is on the new line. GTK applies an edit as
     * it reads it, but a key only later: in an app that lags, the next letters would land before the Enter. They go
     * as keys too, which come after it ([byKeys]), until the app tells the line with them on it ([taken]).
     */
    private val onNewLine: Boolean get() = textKnown && sync.unsure && entered
    /** The lines above it as the copy had them, the nearest last. */
    private val linesAbove = ArrayDeque<String>()
    /** When the last key went to the new line, and how often the app was asked since. */
    private var keyedAt = 0L
    private var newLineAsks = 0
    private val askNewLine = Runnable {
        if (onNewLine && newLineAsks < FieldSync.MAX_ASKS) {
            newLineAsks++
            edit.editText(0, 0, "", null)
            askWhetherTaken(FieldSync.ASK_AGAIN_MS)
        }
    }
    /** Asked, an app that tells every change ([FieldSync.stayed]) has nothing to say when its cursor stayed. */
    private val stayed = Runnable {
        sync.stayed()?.let { (text, at) ->
            // What the keyboard typed since (the copy holds only that) is in the app too, where its cursor stayed.
            // After the keyboard's own Enter it is on a new line, though: GTK 3 doesn't tell until that line has text.
            val (typed, cursor) = appState()
            if (entered) {
                adopt(TextField(typed, cursor, cursor))
                // The line before may still be told, late.
                sync.sent(FieldSync.State(text, at), SystemClock.uptimeMillis())
            } else adopt(TextField(text.substring(0, at) + typed + text.substring(at), at + cursor, at + cursor))
        }
    }

    private val askAgain = Runnable { askCursor(again = true) }

    init {
        if (goesOn && previous != null) {
            tapped = previous.tapped
            // What the keyboard typed since the cursor moved, in an app that doesn't tell its text.
            if (!textKnown) {
                mirror.append(previous.mirror.toString())
                Selection.setSelection(mirror, Selection.getSelectionStart(previous.mirror).coerceIn(0, mirror.length), Selection.getSelectionEnd(previous.mirror).coerceIn(0, mirror.length))
            }
            if (sync.unsure && sync.asked) view.postDelayed(stayed, FieldSync.STAYED_MS)
        }
        if (!sync.unsure && textKnown) {
            // The connection before this one knows better than the app's last report, which can be from before what was typed since.
            show(if (goesOn && previous != null) previous.copied() else field)
        }
    }

    /** The keyboard has read or edited the copy of this connection. */
    var used = false
        private set

    /**
     * Before anything the keyboard does here. When the user switches keyboards, Android makes several connections in
     * a row and may give the new keyboard one that isn't the last, while the view tells the last of taps, keys
     * and the app's reports. The one the keyboard uses takes that one's place, and goes on from what it was told.
     */
    private fun use() {
        if (used) return
        used = true
        val other = onUse(this) ?: return
        DebugLog.i { "Text field: the keyboard uses an earlier connection than the last" }
        for (waiting in listOf(other.stayed, other.askAgain, other.askNewLine)) view.removeCallbacks(waiting)
        sync = other.sync
        told = other.told
        textKnown = other.textKnown
        distrusted = other.distrusted
        skipsDeletions = other.skipsDeletions
        countsComposing = other.countsComposing
        tapped = other.tapped
        entered = other.entered
        linesAbove.clear()
        linesAbove.addAll(other.linesAbove)
        // Nothing is being composed in either: no keyboard has used them.
        mirror.replace(0, mirror.length, other.mirror.toString())
        Selection.setSelection(mirror, Selection.getSelectionStart(other.mirror).coerceIn(0, mirror.length), Selection.getSelectionEnd(other.mirror).coerceIn(0, mirror.length))
        if (sync.unsure && sync.asked) view.postDelayed(stayed, FieldSync.STAYED_MS)
        if (onNewLine) keyedOnNewLine()
        // Not where it would start the keyboard over, in the middle of its call.
        if (waiting == quiet) report()
    }

    override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence? {
        use()
        return super.getTextBeforeCursor(length, flags)
    }

    override fun getTextAfterCursor(length: Int, flags: Int): CharSequence? {
        use()
        return super.getTextAfterCursor(length, flags)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText? {
        use()
        return super.getSurroundingText(beforeLength, afterLength, flags)
    }

    /** What the copy says the app's field holds. */
    private fun copied(): TextField {
        val (text, cursor) = appState()
        val selected = composingStart() < 0 || takenUp
        return TextField(text, cursor, if (selected) Selection.getSelectionStart(mirror).coerceIn(0, text.length) else cursor)
    }

    /**
     * The keyboard is to offer no suggestions, as any would be for a place that may be wrong: the
     * app hasn't told yet where its cursor went, or (in an app that doesn't tell its text) a tap
     * moved it and nothing was typed since. Not after the keyboard's own Enter ([entered]): a new
     * line starts a word, and restarting the keyboard there twice dropped the keys typed meanwhile
     * (Enters and letters, typed fast in a GTK 3 editor).
     */
    val waiting: Boolean get() = if (textKnown) sync.unsure && !entered else tapped

    /** The app told a selection, which the copy shows. */
    val selected: Boolean get() = textKnown && !sync.unsure && Selection.getSelectionStart(mirror) != Selection.getSelectionEnd(mirror)

    /** Where the copy's selection is, to start the keyboard with. */
    val selectionStart: Int get() = min(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror)).coerceAtLeast(0)
    val selectionEnd: Int get() = max(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror)).coerceAtLeast(0)

    override fun getEditable(): Editable = mirror

    /** No capitals while the app hasn't told where its cursor is: the empty copy would read as a field's start. */
    override fun getCursorCapsMode(reqModes: Int): Int = if (textKnown && sync.unsure) 0 else super.getCursorCapsMode(reqModes)

    /** The app reported its field: the copy follows when the report tells the app's state now ([FieldSync]). */
    fun appChanged(field: TextField) {
        told = field
        if (!field.textKnown || distrusted) return
        if (!textKnown) {
            // The app tells its text after all: the copy starts over from it.
            textKnown = true
            takenUp = false
            removeComposingSpans(mirror)
        }
        val state = FieldSync.State(field.text, field.cursor)
        if (onNewLine) return taken(state, field)
        val unsure = sync.unsure
        val v = sync.report(state, field.anchor != field.cursor, field.byOther, matches(field), SystemClock.uptimeMillis())
        if (v == FieldSync.Verdict.ADOPT && !unsure && tellsPart(state)) return distrust()
        when (v) {
            FieldSync.Verdict.ADOPT -> adopt(withoutComposing(field))
            FieldSync.Verdict.IN_SYNC -> {
                // Told with more or less of the lines around, the copy stays: the keyboard would take the change for a jump of its cursor.
                if (sameText(field)) show(withoutComposing(field))
                report()
            }
            FieldSync.Verdict.LATE -> {}
            FieldSync.Verdict.WRONG -> distrust()
            FieldSync.Verdict.COUNTED -> {
                DebugLog.i { "Text field: the app counts the composing text as its own" }
                countsComposing = true
                if (unsure) adopt(withoutComposing(field))
            }
            FieldSync.Verdict.ASK -> askCursor(again = sync.asked)
            FieldSync.Verdict.ASK_AGAIN -> {
                view.removeCallbacks(stayed)
                view.postDelayed(askAgain, FieldSync.ASK_AGAIN_MS)
            }
        }
    }

    /**
     * The app told [state] while what is typed on a new line goes as keys ([onNewLine]): its state from before them,
     * unless it shows them. Where that can't be told, time tells.
     */
    private fun taken(state: FieldSync.State, field: TextField) {
        val now = SystemClock.uptimeMillis()
        val typed = FieldSync.State(mirror.toString(), Selection.getSelectionEnd(mirror).coerceIn(0, mirror.length))
        val shown = !sync.known(state, now) && FieldSync.hasTaken(state, linesAbove, typed)
        if (!shown && now - keyedAt < FieldSync.TAKEN_MS) return
        view.removeCallbacks(askNewLine)
        val composed = composingStart() >= 0
        // Typed as keys, what the keyboard is composing is the app's text already.
        takenUp = composed && (shown || typed.sameAs(state))
        if (!takenUp) removeComposingSpans(mirror)
        adopt(field)
        if (composed && !takenUp && !restarting) {
            // The app made something else of it: the keyboard, still composing, would type it once more.
            restarting = true
            imm?.restartInput(view)
        }
    }

    private fun askWhetherTaken(delay: Long) {
        view.removeCallbacks(askNewLine)
        view.postDelayed(askNewLine, delay)
    }

    /**
     * The app's reports don't follow the edits ([distrusted]): what is being composed, which the
     * app shows, is committed, and the keyboard starts over on a copy holding only that, as for an
     * app that doesn't tell its text.
     */
    private fun distrust() {
        DebugLog.i { "Text field: the app's text doesn't follow the keyboard's edits, which go as keys until it leaves the field" }
        distrusted = true
        skipsDeletions = lastDeletes
        view.removeCallbacks(stayed)
        view.removeCallbacks(askAgain)
        val composing = if (takenUp) "" else composing()
        if (composing.isNotEmpty()) send(commit = composing)
        from = null
        between = null
        wrong = emptyList()
        textKnown = false
        takenUp = false
        removeComposingSpans(mirror)
        mirror.replace(0, mirror.length, composing)
        Selection.setSelection(mirror, mirror.length)
        // The keyboard read the old copy: it reads this one from the start.
        restarting = true
        imm?.restartInput(view)
    }

    /** As [distrust], where the copy is right up to the cursor and nothing is composed: the keyboard keeps its copy. */
    private fun goByKeys() {
        DebugLog.i { "Text field: the app doesn't tell all of its text, the edits go as keys until it leaves the field" }
        distrusted = true
        skipsDeletions = false
        textKnown = false
        takenUp = false
        view.removeCallbacks(stayed)
        view.removeCallbacks(askAgain)
    }

    /** The copy becomes the app's [field]. */
    private fun adopt(field: TextField) {
        sync.adopted()
        view.removeCallbacks(stayed)
        view.removeCallbacks(askAgain)
        show(field)
        report()
    }

    override fun beginBatchEdit(): Boolean {
        batch++
        return super.beginBatchEdit()
    }

    override fun endBatchEdit(): Boolean {
        batch = (batch - 1).coerceAtLeast(0)
        val open = super.endBatchEdit()
        report()
        return open
    }

    override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
        use()
        // Pasted onto a new line, it goes as text: the app has long taken the Enter.
        if (!textKnown || onNewLine && text.length <= MAX_TYPED && text.toString() != "\n") {
            // Typed, it would take minutes, as in [KeyInput].
            if (composingStart() < 0 && text.length > MAX_TYPED) {
                longText(text.toString())
                return true
            }
            return byKeys { super.commitText(text, newCursorPosition) }
        }
        val committed = text.toString()
        // A keyboard's Enter, as text: the app takes it as a key (a single-line field acts on it).
        if (committed == "\n" && (composing().isEmpty() || takenUp || onNewLine)) {
            finishComposing()
            sendingEnter = true
            keys.tap(Keysyms.RETURN)
            sendingEnter = false
            report()
            return true
        }
        val (before, after) = takeUpEdit()
        send(before, after, commit = committed)
        super.commitText(text, 1)
        sent()
        if (newCursorPosition != 1) {
            // Elsewhere than after the text: the app's cursor goes there by keys.
            val end = Selection.getSelectionEnd(mirror)
            val to = if (newCursorPosition > 0) end + newCursorPosition - 1 else end - committed.length + newCursorPosition
            return setSelection(to, to)
        }
        report()
        return true
    }

    override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
        use()
        if (!textKnown || onNewLine) return byKeys { super.setComposingText(text, newCursorPosition) }
        val (before, after) = takeUpEdit()
        send(before, after, preedit = text.toString())
        super.setComposingText(text, newCursorPosition)
        sent()
        report()
        return true
    }

    override fun finishComposingText(): Boolean {
        finishComposing()
        report()
        return true
    }

    /** What is being composed stays as typed text. */
    private fun finishComposing() {
        if (takenUp || !textKnown || onNewLine) {
            takenUp = false
            super.finishComposingText()
            return
        }
        val composing = composing()
        if (composing.isNotEmpty()) send(commit = composing)
        super.finishComposingText()
        if (composing.isNotEmpty()) sent()
    }

    /**
     * The keyboard takes up a word already typed again (to suggest for it or correct it): the
     * app's text stays as it is until the keyboard changes the word ([takeUpEdit]). Only around
     * the cursor, with nothing selected: the app can delete only around its cursor.
     */
    override fun setComposingRegion(start: Int, end: Int): Boolean {
        use()
        // Past the copy's end: the keyboard hasn't seen the copy start over yet (after its own
        // Enter, it marked its word where the line before would have put it). Finishing what is
        // composed there would type it twice, once here and once by the keyboard's next commit.
        if (max(start, end) > mirror.length) {
            report()
            return false
        }
        val from = min(start, end).coerceIn(0, mirror.length)
        val to = max(start, end).coerceIn(0, mirror.length)
        // Already what it composes.
        if (from == composingStart() && to == composingEnd()) return true
        finishComposing()
        // Typed as keys, what it composes is the app's text already.
        if ((!textKnown || onNewLine) && from != to) {
            super.setComposingRegion(from, to)
            report()
            return true
        }
        if (sync.unsure) {
            report()
            return false
        }
        val cursor = Selection.getSelectionStart(mirror)
        if (from == to || cursor != Selection.getSelectionEnd(mirror) || cursor !in from..to) {
            report()
            return from == to
        }
        super.setComposingRegion(from, to)
        takenUp = true
        report()
        return true
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        use()
        if (!textKnown || onNewLine) return deleteByKeys(beforeLength, afterLength)
        // As Android counts: around the selection and the composing text together.
        var a = min(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror))
        var b = max(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror))
        if (composingStart() >= 0) {
            a = min(a, composingStart())
            b = max(b, composingEnd())
        }
        a = a.coerceIn(0, mirror.length)
        b = b.coerceIn(0, mirror.length)
        val before = mirror.substring(a - beforeLength.coerceIn(0, a), a)
        // Kept from overflowing: a keyboard clears a field with the largest number.
        val after = mirror.substring(b, b + afterLength.coerceIn(0, mirror.length - b))
        // An app that hasn't told the space before the cursor (some leave it out at a sentence's end) would delete what is before it.
        if (countsComposing && composingStart() < 0 && a == b && b == mirror.length &&
            before.isNotEmpty() && before.last().isWhitespace() && told?.let(::matches) == false
        ) {
            goByKeys()
            return deleteByKeys(beforeLength, afterLength)
        }
        // More than the copy holds, around a cursor with nothing composed: the app's text goes on
        // past the copy (GTK 3 tells only the cursor's line, so a line's start is the copy's), or
        // the copy is empty while the cursor is unsure. The app's own Backspace and Delete keys
        // delete, as a hardware keyboard's: as many as the copy's characters, and one for each
        // character beyond it.
        if ((before.length < beforeLength || after.length < afterLength) && composingStart() < 0 && a == b) {
            val back = before.codePointCount(0, before.length) + (beforeLength - before.length).coerceIn(0, MAX_MOVES)
            val forward = after.codePointCount(0, after.length) + (afterLength - after.length).coerceIn(0, MAX_MOVES)
            // Unsure, the copy already waits for the app: the keys are the bridge's own. Otherwise
            // they go as any key does, and the copy waits for where the app's cursor went ([letGo]).
            val own = sync.unsure
            if (own) {
                sync.keysSent()
                ownKeys = true
            }
            repeat(back.coerceIn(0, MAX_MOVES)) { keys.tap(Keysyms.BACKSPACE) }
            repeat(forward.coerceIn(0, MAX_MOVES)) { keys.tap(Keysyms.DELETE) }
            if (own) ownKeys = false
            return true
        }
        if (before.isEmpty() && after.isEmpty()) return true
        // The composing text stays shown (an edit without it would end it). A word taken up is
        // deleted with the rest, then shown as composing.
        val (wordBefore, wordAfter) = takeUpEdit()
        send(before + wordBefore, after + wordAfter, preedit = composing())
        super.deleteSurroundingText(before.length, after.length)
        sent()
        report()
        return true
    }

    /** As [deleteSurroundingText], counted in whole characters (Android's own does it on the copy alone). */
    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
        use()
        var a = min(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror))
        var b = max(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror))
        if (composingStart() >= 0) {
            a = min(a, composingStart())
            b = max(b, composingEnd())
        }
        a = a.coerceIn(0, mirror.length)
        b = b.coerceIn(0, mirror.length)
        val text = mirror.toString()
        // Past what the copy holds, each counts as one.
        val back = beforeLength.coerceIn(0, MAX_DELETE)
        val held = text.codePointCount(0, a)
        val before = if (back <= held) a - text.offsetByCodePoints(a, -back) else a + (back - held)
        val forward = afterLength.coerceIn(0, MAX_DELETE)
        val heldAfter = text.codePointCount(b, text.length)
        val after = if (forward <= heldAfter) text.offsetByCodePoints(b, forward) - b else text.length - b + (forward - heldAfter)
        return deleteSurroundingText(before, after)
    }

    /**
     * The keyboard replaces the text from [start] to [end] in one call (Android 14). What lies between there
     * and the cursor is replaced by itself along with it: the cursor would move there by keys, which an app
     * may take later than the edit sent after them.
     */
    override fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean {
        use()
        val from = min(start, end).coerceIn(0, mirror.length)
        val to = max(start, end).coerceIn(0, mirror.length)
        beginBatchEdit()
        finishComposingText()
        val a = min(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror)).coerceIn(0, mirror.length)
        val b = max(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror)).coerceIn(a, mirror.length)
        val first = min(from, a)
        val last = max(to, b)
        val whole = mirror.substring(first, from) + text + mirror.substring(to, last)
        if (a > first || last > b) deleteSurroundingText(a - first, last - b)
        commitText(whole, 1)
        val cursor = if (newCursorPosition > 0) from + text.length + newCursorPosition - 1 else from + newCursorPosition
        if (cursor != first + whole.length) setSelection(cursor, cursor)
        endBatchEdit()
        return true
    }

    /**
     * The keyboard moves the cursor (a swipe on its space bar): as arrow keys, the app's own moves.
     * A selection is first let go of at the end the move goes towards (one arrow key does that). A
     * range is then selected from its start, Shift held.
     */
    override fun setSelection(start: Int, end: Int): Boolean {
        use()
        finishComposing()
        val target = (if (start == end) end else start).coerceIn(0, mirror.length)
        val selStart = min(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror))
        val selEnd = max(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror))
        var cursor = Selection.getSelectionEnd(mirror)
        // The app tells each place the keys take its cursor through (GTK 3 the one before each key).
        val text = appState().text
        val now = SystemClock.uptimeMillis()
        sync.sent(FieldSync.State(text, cursor), now)
        if (selStart != selEnd) {
            ownKeys = true
            keys.tap(if (target <= selStart) Keysyms.LEFT else Keysyms.RIGHT)
            ownKeys = false
            cursor = if (target <= selStart) selStart else selEnd
            sync.sent(FieldSync.State(text, cursor), now)
        }
        ownKeys = true
        for (place in places(text, cursor, target)) {
            keys.tap(if (place < cursor) Keysyms.LEFT else Keysyms.RIGHT)
            cursor = place
            sync.sent(FieldSync.State(text, cursor), now)
        }
        ownKeys = false
        super.setSelection(cursor, cursor)
        if (start != end) {
            val to = end.coerceIn(0, mirror.length)
            ownKeys = true
            keys.down(Keysyms.SHIFT_L)
            moveCursor(text, target, to)
            keys.up(Keysyms.SHIFT_L)
            ownKeys = false
            sync.sent(FieldSync.State(text, to), now)
            super.setSelection(target, to)
        }
        report()
        return true
    }

    override fun performContextMenuAction(id: Int): Boolean = keys.editingCommand(id)

    /**
     * A tap or a key goes to the app: what is being composed is typed where it is first, as in an
     * Android text field. The app would otherwise show it at the cursor's new place, and the
     * keyboard would type it there. The cursor may move, or text be selected ([press]): the copy
     * is empty until the app tells ([sync]), so the keyboard offers nothing meanwhile.
     *
     * In an app that doesn't tell its text, what is around the cursor's new place isn't known: the
     * copy starts empty. After a [tap] the keyboard offers nothing until it types ([waiting]): its
     * suggestions were for the old place, and the word at the new one isn't known.
     */
    fun letGo(tap: Boolean, press: FieldSync.Press) {
        if (ownKeys) return
        if (composingStart() >= 0) finishComposing()
        if (!sendingEnter) linesAbove.clear()
        else {
            if (!onNewLine) linesAbove.clear()
            val (text, cursor) = appState()
            linesAbove += text.substring(0, cursor).split('\n')
            while (linesAbove.size > MAX_LINES) linesAbove.removeFirst()
        }
        entered = sendingEnter
        view.removeCallbacks(askNewLine)
        if (textKnown) {
            sync.letGo(appState(), press)
            view.removeCallbacks(stayed)
            view.removeCallbacks(askAgain)
        }
        mirror.clear()
        Selection.setSelection(mirror, 0)
        if (!textKnown && tap) tapped = true
        if (onNewLine) keyedOnNewLine()
        report()
    }

    /** The app told its text as it took the last tap, so that went into the text, not to a button or menu beside it. */
    val tookPress: Boolean get() = !sync.unsure || sync.took

    /**
     * The app hasn't told where its cursor went (GTK 3 tells only when an edit comes): an empty
     * edit asks it. Only once nothing can be selected (a lone tap, after the app took it,
     * [ViewerView]), as GTK 3's answer doesn't tell.
     */
    fun askCursor(again: Boolean = false) {
        if (!textKnown || !sync.unsure || sync.asked != again || composingStart() >= 0) return
        sync.ask()
        edit.editText(0, 0, "", null)
        view.removeCallbacks(stayed)
        view.postDelayed(stayed, FieldSync.STAYED_MS)
    }

    /** The keyboard leaves the field (another field, or the keyboard closed): what it was composing stays typed. */
    override fun closeConnection() {
        finishComposing()
        // A connection going on from this one waits for the answer itself.
        view.removeCallbacks(stayed)
        view.removeCallbacks(askAgain)
        super.closeConnection()
    }

    private fun composingStart() = getComposingSpanStart(mirror).let { s -> if (s < 0) -1 else min(s, getComposingSpanEnd(mirror)) }

    private fun composingEnd() = getComposingSpanEnd(mirror).let { e -> if (e < 0) -1 else max(e, getComposingSpanStart(mirror)) }

    private fun composing(): String {
        val start = composingStart()
        val end = composingEnd()
        return if (start < 0 || end < 0) "" else mirror.substring(start, end)
    }

    /**
     * The first edit to a word taken up ([takenUp]): the text the app deletes before and after
     * its cursor, so the word's new form replaces it. Nothing to delete otherwise.
     */
    private fun takeUpEdit(): Pair<String, String> {
        // What the app shows before the edit, the word taken up with it ([send]).
        from = appState()
        if (!takenUp) return "" to ""
        takenUp = false
        val cursor = Selection.getSelectionEnd(mirror)
        return mirror.substring(composingStart(), cursor) to mirror.substring(cursor, composingEnd())
    }

    /** The app's [field] already shows what the copy holds: nothing is still on its way. */
    private fun matches(field: TextField): Boolean = toldState().sameAs(FieldSync.State(field.text, field.cursor))

    private fun sameText(field: TextField): Boolean = toldState() == FieldSync.State(field.text, field.cursor)

    /** What the app tells when it shows what the copy holds: with the composing text when it counts that ([countsComposing]). */
    private fun toldState(): FieldSync.State =
        if (countsComposing) FieldSync.State(mirror.toString(), Selection.getSelectionEnd(mirror).coerceIn(0, mirror.length)) else appState()

    /** [field] as an app tells it that doesn't count the composing text. */
    private fun withoutComposing(field: TextField): TextField {
        val composing = if (!countsComposing || takenUp) "" else composing()
        val cursor = field.cursor.coerceIn(0, field.text.length)
        if (composing.isEmpty() || !field.text.substring(0, cursor).endsWith(composing)) return field
        val start = cursor - composing.length
        return TextField(field.text.removeRange(start, cursor), start, start)
    }

    /**
     * The app told [state], where the copy holds more before its cursor: it tells only the cursor's
     * sentence, or not the spaces that end one. Edits around such a cursor can't be counted.
     */
    private fun tellsPart(state: FieldSync.State): Boolean {
        val composing = if (takenUp) "" else composing()
        val held = appState().let { it.text.substring(0, it.cursor) }
        val shown = state.text.substring(0, state.cursor.coerceIn(0, state.text.length))
        if (composing.isNotEmpty() && shown.endsWith(composing)) {
            val before = shown.removeSuffix(composing)
            if (before != held && before.trimEnd() == held.trimEnd()) return true
            return countsComposing && before.length < held.length && held.trimEnd().endsWith(before.trimEnd())
        }
        if (!countsComposing || composing.isNotEmpty() || held.isEmpty()) return false
        val spaceLeftOut = held.last().isWhitespace() && state.cursor == state.text.length && shown.lastOrNull()?.isWhitespace() != true
        return spaceLeftOut || shown.isNotEmpty() && shown.length < held.length && held.endsWith(shown)
    }

    /** What the copy holds as the app shows it: a composing text isn't the app's yet (unless it is a word taken up). */
    private fun appState(): FieldSync.State {
        val start = composingStart()
        if (start < 0 || takenUp) return FieldSync.State(mirror.toString(), Selection.getSelectionEnd(mirror).coerceIn(0, mirror.length))
        return FieldSync.State(mirror.substring(0, start) + mirror.substring(composingEnd()), start)
    }

    /** Deletes [deleteBefore] and [deleteAfter] around the app's cursor, then commits [commit] and shows [preedit]. */
    private fun send(deleteBefore: String = "", deleteAfter: String = "", commit: String? = null, preedit: String? = null) {
        lastDeletes = deleteBefore.isNotEmpty() || deleteAfter.isNotEmpty()
        val (text, cursor) = from ?: appState().also { from = it }
        if (countsComposing) toldBefore = toldState()
        // An app may answer a deletion and the text that replaces it one at a time (GTK 3 does).
        if (deleteBefore.isNotEmpty() || deleteAfter.isNotEmpty()) {
            val start = (cursor - deleteBefore.length).coerceIn(0, text.length)
            val end = (cursor + deleteAfter.length).coerceIn(start, text.length)
            between = FieldSync.State(text.removeRange(start, end), start)
        }
        // The app shows the composing text as its text, or leaves the deletion out.
        val deleted = between ?: FieldSync.State(text, cursor)
        counted = if (preedit.isNullOrEmpty() || countsComposing) null else deleted.inserted(preedit)
        wrong = listOfNotNull((preedit ?: commit)?.takeIf { between != null && it.isNotEmpty() }?.let { FieldSync.State(text, cursor).inserted(it) })
        edit.editText(TextField.utf8Length(deleteBefore), TextField.utf8Length(deleteAfter), commit, preedit)
    }

    /** The edit just sent took the app to what the copy shows now. */
    private fun sent() {
        val now = SystemClock.uptimeMillis()
        // The composing text goes from the app's text before what replaces it comes: that is told too.
        if (countsComposing) sync.sent(toldState(), now, between ?: from, toldBefore, wrong)
        else sync.sent(appState(), now, between, from, wrong, counted)
        toldBefore = null
        counted = null
        between = null
        from = null
        wrong = emptyList()
    }

    /**
     * In an app that doesn't tell its text: [change] edits the copy, and the app gets the same
     * change as keys, in the order typed (the protocol's edits could overtake keys). The cursor goes
     * to the changed part's end, Backspace deletes it, its new form is typed, and the cursor goes
     * where the copy has it.
     */
    private inline fun byKeys(change: () -> Unit): Boolean {
        val old = mirror.toString()
        val oldCursor = Selection.getSelectionEnd(mirror).coerceIn(0, old.length)
        change()
        val new = mirror.toString()
        val newCursor = Selection.getSelectionEnd(mirror).coerceIn(0, new.length)
        // Typed: the keyboard knows its own word now.
        if (new != old) tapped = false
        var same = 0
        while (same < old.length && same < new.length && old[same] == new[same]) same++
        if (same > 0 && Character.isHighSurrogate(old[same - 1])) same--
        // The part after the change, kept: not past either cursor, so the change ends at the cursor when it can.
        var kept = 0
        val keptMax = min(old.length - max(same, oldCursor), new.length - max(same, newCursor))
        while (kept < keptMax && old[old.length - 1 - kept] == new[new.length - 1 - kept]) kept++
        if (kept > 0 && Character.isLowSurrogate(old[old.length - kept])) kept--
        ownKeys = true
        moveCursor(old, oldCursor, old.length - kept)
        val removed = old.substring(same, old.length - kept)
        val added = new.substring(same, new.length - kept)
        if (added.isNotEmpty() && oldCursor == old.length - kept && replaces(old.substring(0, oldCursor), removed)) {
            // In one edit: an app that runs Backspace as a command takes it later than the letters typed
            // after it, and would delete the new word instead of the old one.
            edit.editText(TextField.utf8Length(removed), 0, added, null)
        } else {
            repeat(min(removed.codePointCount(0, removed.length), MAX_MOVES)) { keys.tap(Keysyms.BACKSPACE) }
            keys.type(added)
        }
        moveCursor(new, new.length - kept, newCursor)
        ownKeys = false
        if (onNewLine) keyedOnNewLine()
        report()
        return true
    }

    /** The app can delete [removed] in an edit: it is in the word [before] the cursor, and the app has told that word, so no key is still on its way. */
    private fun replaces(before: String, removed: String): Boolean {
        val field = told ?: return false
        if (!distrusted || skipsDeletions || field.anchor != field.cursor) return false
        val word = before.takeLastWhile { !it.isWhitespace() }
        return removed.isNotEmpty() && removed.length <= word.length &&
            word == field.text.take(field.cursor).takeLastWhile { !it.isWhitespace() }
    }

    private fun keyedOnNewLine() {
        keyedAt = SystemClock.uptimeMillis()
        newLineAsks = 0
        askWhetherTaken(FieldSync.ASK_TYPED_MS)
    }

    /**
     * Deleting in an app that doesn't tell its text: what the copy holds as keys ([byKeys]), and
     * what the keyboard deletes beyond it with more Backspace and Delete keys.
     */
    private fun deleteByKeys(beforeLength: Int, afterLength: Int): Boolean {
        // As Android counts: around the selection and the composing text together.
        var start = min(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror))
        var end = max(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror))
        if (composingStart() >= 0) {
            start = min(start, composingStart())
            end = max(end, composingEnd())
        }
        val beyondBefore = (beforeLength - start).coerceIn(0, MAX_MOVES)
        val beyondAfter = (afterLength - (mirror.length - end)).coerceIn(0, MAX_MOVES)
        byKeys { super.deleteSurroundingText(beforeLength, afterLength) }
        ownKeys = true
        repeat(beyondBefore) { keys.tap(Keysyms.BACKSPACE) }
        repeat(beyondAfter) { keys.tap(Keysyms.DELETE) }
        ownKeys = false
        return true
    }

    /** Arrow keys from [from] to [to] in [text], one per character. */
    private fun moveCursor(text: String, from: Int, to: Int) {
        repeat(places(text, from, to).size) { keys.tap(if (to < from) Keysyms.LEFT else Keysyms.RIGHT) }
    }

    /**
     * Where each arrow key takes a cursor on its way from [from] to [to] in [text], at most
     * [MAX_MOVES]: by whole characters, as toolkits count them (an emoji with its skin tone is one).
     */
    private fun places(text: String, from: Int, to: Int): List<Int> {
        val characters = BreakIterator.getCharacterInstance().apply { setText(text) }
        val places = ArrayList<Int>()
        var at = from.coerceIn(0, text.length)
        while (places.size < MAX_MOVES && (if (to < from) at > to else at < to)) {
            at = if (to < from) characters.preceding(at) else characters.following(at)
            if (at == BreakIterator.DONE) break
            places += at
        }
        return places
    }

    /** The copy becomes [field]'s text, with what is being composed (the app doesn't count it) at its cursor. */
    private fun show(field: TextField) {
        if (takenUp) {
            // The word taken up is still the app's own text, unless the app changed it.
            if (matches(field)) return
            takenUp = false
            removeComposingSpans(mirror)
        }
        val composing = composing()
        removeComposingSpans(mirror)
        val cursor = field.cursor.coerceIn(0, field.text.length)
        if (composing.isEmpty()) {
            mirror.replace(0, mirror.length, field.text)
            Selection.setSelection(mirror, field.anchor.coerceIn(0, mirror.length), cursor)
        } else {
            mirror.replace(0, mirror.length, field.text.substring(0, cursor) + composing + field.text.substring(cursor))
            // BaseInputConnection's own span, which getComposingSpanStart reads back.
            super.setComposingRegion(cursor, cursor + composing.length)
            Selection.setSelection(mirror, cursor + composing.length)
        }
    }

    /** Tells the keyboard where the selection and the composing text are now, once its batch of edits is over, and only a change. */
    private fun report() {
        if (batch > 0) return
        if (waiting != quiet) {
            // Suggestions off while waiting, on again once the app has told. Once: restarting
            // closes this connection, which reports again.
            if (restarting) return
            restarting = true
            imm?.restartInput(view)
            return
        }
        val now = intArrayOf(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror), composingStart(), composingEnd())
        if (now.contentEquals(reported)) return
        reported = now
        imm?.updateSelection(view, now[0], now[1], now[2], now[3])
    }

    private companion object {
        /** The most arrow keys one move of the cursor sends. */
        const val MAX_MOVES = 500
        /** More characters than any field's text has around its cursor. */
        const val MAX_DELETE = 1 shl 20
        /** Lines kept to tell where a lagging app is ([linesAbove]). */
        const val MAX_LINES = 40
    }
}

/** Where [TextBridge]'s edits go ([com.garathon.flatdroid.viewer.ViewerConnection.editText]). */
/** [this] with [added] typed at its cursor. */
private fun FieldSync.State.inserted(added: String): FieldSync.State {
    val at = cursor.coerceIn(0, text.length)
    return FieldSync.State(text.substring(0, at) + added + text.substring(at), at + added.length)
}

fun interface WaylandClientEdit {
    fun editText(deleteBefore: Int, deleteAfter: Int, commit: String?, preedit: String?)
}
