package com.garathon.flatdroid.viewer.input

import android.os.SystemClock
import android.text.Editable
import android.text.Selection
import android.text.SpannableStringBuilder
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import com.garathon.flatdroid.util.debug.DebugLog
import kotlin.math.abs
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
    private val sync: FieldSync = if (goesOn && previous != null) previous.sync else FieldSync()
    /** What the app showed before the edit just sent, and what its deletion leaves before the text that replaces it ([send]). */
    private var from: FieldSync.State? = null
    private var between: FieldSync.State? = null
    /** What the edit just sent leaves when the app does it wrong ([FieldSync.sent]). */
    private var wrong = emptyList<FieldSync.State>()
    /** Composing texts shown after the keyboard's Enter, before the app told its text ([FieldSync.countsComposingAfterEnter]). */
    private val composedAfterEnter = mutableListOf<String>()
    /** Asked, an app that tells every change ([FieldSync.stayed]) has nothing to say when its cursor stayed. */
    private val stayed = Runnable { sync.stayed()?.let { adopt(TextField(it.text, it.cursor, it.cursor)) } }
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
        if (!sync.unsure && textKnown) show(field)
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
        if (!field.textKnown || distrusted) return
        if (!textKnown) {
            // The app tells its text after all: the copy starts over from it.
            textKnown = true
            takenUp = false
            removeComposingSpans(mirror)
        }
        val state = FieldSync.State(field.text, field.cursor)
        if (sync.unsure && entered && composedAfterEnter.any { FieldSync.countsComposingAfterEnter(state, it) }) return distrust()
        val v = sync.report(state, field.anchor != field.cursor, field.byOther, matches(field), SystemClock.uptimeMillis())
        when (v) {
            FieldSync.Verdict.ADOPT -> adopt(field)
            FieldSync.Verdict.IN_SYNC -> {
                show(field)
                report()
            }
            FieldSync.Verdict.LATE -> {}
            FieldSync.Verdict.WRONG -> distrust()
            FieldSync.Verdict.ASK -> askCursor()
            FieldSync.Verdict.ASK_AGAIN -> {
                view.removeCallbacks(stayed)
                view.postDelayed(askAgain, FieldSync.ASK_AGAIN_MS)
            }
        }
    }

    /**
     * The app's reports don't follow the edits ([distrusted]): what is being composed, which the
     * app shows, is committed, and the keyboard starts over on a copy holding only that, as for an
     * app that doesn't tell its text.
     */
    private fun distrust() {
        DebugLog.i { "Text field: the app's text doesn't follow the keyboard's edits, which go as keys until it leaves the field" }
        distrusted = true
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

    /** The copy becomes the app's [field]. */
    private fun adopt(field: TextField) {
        sync.adopted()
        composedAfterEnter.clear()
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
        if (!textKnown) return byKeys { super.commitText(text, newCursorPosition) }
        val committed = text.toString()
        // A keyboard's Enter, as text: the app takes it as a key (a single-line field acts on it).
        if (committed == "\n" && (composing().isEmpty() || takenUp)) {
            finishComposing()
            sendingEnter = true
            keys.tap(Keysyms.RETURN)
            sendingEnter = false
            report()
            return true
        }
        val (before, after) = takeUpEdit()
        send(before, after, commit = committed)
        super.commitText(text, newCursorPosition)
        sent()
        report()
        return true
    }

    override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
        if (!textKnown) return byKeys { super.setComposingText(text, newCursorPosition) }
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
        if (takenUp || !textKnown) {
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
        if (!textKnown && from != to) {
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
        if (!textKnown) return deleteByKeys(beforeLength, afterLength)
        // As Android counts: around the selection and the composing text together.
        var a = min(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror))
        var b = max(Selection.getSelectionStart(mirror), Selection.getSelectionEnd(mirror))
        if (composingStart() >= 0) {
            a = min(a, composingStart())
            b = max(b, composingEnd())
        }
        a = a.coerceIn(0, mirror.length)
        b = b.coerceIn(0, mirror.length)
        val before = mirror.substring((a - beforeLength).coerceAtLeast(0), a)
        val after = mirror.substring(b, (b + afterLength).coerceAtMost(mirror.length))
        // More than the copy holds, around a cursor with nothing composed: the app's text goes on
        // past the copy (GTK 3 tells only the cursor's line, so a line's start is the copy's), or
        // the copy is empty while the cursor is unsure. The app's own Backspace and Delete keys
        // delete, as a hardware keyboard's: as many as the copy's characters, and one for each
        // character beyond it.
        if ((before.length < beforeLength || after.length < afterLength) && composingStart() < 0 && a == b) {
            val back = before.codePointCount(0, before.length) + (beforeLength - before.length).coerceAtLeast(0)
            val forward = after.codePointCount(0, after.length) + (afterLength - after.length).coerceAtLeast(0)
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
        super.deleteSurroundingText(beforeLength, afterLength)
        sent()
        report()
        return true
    }

    /**
     * The keyboard moves the cursor (a swipe on its space bar): as arrow keys, the app's own moves.
     * A selection is first let go of at the end the move goes towards (one arrow key does that).
     */
    override fun setSelection(start: Int, end: Int): Boolean {
        finishComposing()
        val target = end.coerceIn(0, mirror.length)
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
        val moves = (target - cursor).coerceIn(-MAX_MOVES, MAX_MOVES)
        ownKeys = true
        repeat(abs(moves)) {
            keys.tap(if (moves < 0) Keysyms.LEFT else Keysyms.RIGHT)
            cursor += if (moves < 0) -1 else 1
            sync.sent(FieldSync.State(text, cursor.coerceIn(0, text.length)), now)
        }
        ownKeys = false
        super.setSelection(target, target)
        report()
        return true
    }

    /** A keyboard's editing commands, done by the app with its own keys ([KeyInput]'s). */
    override fun performContextMenuAction(id: Int): Boolean {
        when (id) {
            android.R.id.copy -> keys.chord(Keysyms.COPY)
            android.R.id.cut -> keys.chord(Keysyms.CUT)
            android.R.id.paste -> keys.chord(Keysyms.PASTE)
            android.R.id.selectAll -> keys.chord(Keysyms.CONTROL_L to 'a'.code)
            else -> return false
        }
        return true
    }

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
        entered = sendingEnter
        if (composingStart() >= 0) finishComposing()
        composedAfterEnter.clear()
        if (textKnown) {
            sync.letGo(appState(), press)
            view.removeCallbacks(stayed)
            view.removeCallbacks(askAgain)
        }
        mirror.clear()
        Selection.setSelection(mirror, 0)
        if (!textKnown && tap) tapped = true
        report()
    }

    /**
     * The app hasn't told where its cursor went (GTK 3 tells only when an edit comes): an empty
     * edit asks it. It would replace a selection: only once none can be there (a lone tap, after
     * the app took it, [ViewerView]).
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

    /** The app's [field] already shows what the copy holds, the composing text aside: nothing is still on its way. */
    private fun matches(field: TextField): Boolean {
        val state = appState()
        return field.text == state.text && field.cursor == state.cursor
    }

    /** What the copy holds as the app shows it: a composing text isn't the app's yet (unless it is a word taken up). */
    private fun appState(): FieldSync.State {
        val start = composingStart()
        if (start < 0 || takenUp) return FieldSync.State(mirror.toString(), Selection.getSelectionEnd(mirror).coerceIn(0, mirror.length))
        return FieldSync.State(mirror.substring(0, start) + mirror.substring(composingEnd()), start)
    }

    /** Deletes [deleteBefore] and [deleteAfter] around the app's cursor, then commits [commit] and shows [preedit]. */
    private fun send(deleteBefore: String = "", deleteAfter: String = "", commit: String? = null, preedit: String? = null) {
        val (text, cursor) = from ?: appState().also { from = it }
        // An app may answer a deletion and the text that replaces it one at a time (GTK 3 does).
        if (deleteBefore.isNotEmpty() || deleteAfter.isNotEmpty()) {
            val start = (cursor - deleteBefore.length).coerceIn(0, text.length)
            val end = (cursor + deleteAfter.length).coerceIn(start, text.length)
            between = FieldSync.State(text.removeRange(start, end), start)
        }
        // Committed, the text is the app's own: a report with it is right.
        if (!commit.isNullOrEmpty()) composedAfterEnter.clear()
        if (sync.unsure && entered && !preedit.isNullOrEmpty()) composedAfterEnter += preedit
        // The app shows the composing text as its text, or leaves the deletion out.
        val deleted = between ?: FieldSync.State(text, cursor)
        wrong = buildList {
            if (!preedit.isNullOrEmpty()) add(deleted.inserted(preedit))
            if (between != null) (preedit ?: commit)?.takeIf { it.isNotEmpty() }?.let { add(FieldSync.State(text, cursor).inserted(it)) }
        }
        edit.editText(TextField.utf8Length(deleteBefore), TextField.utf8Length(deleteAfter), commit, preedit)
    }

    /** The edit just sent took the app to what the copy shows now. */
    private fun sent() {
        sync.sent(appState(), SystemClock.uptimeMillis(), between, from, wrong)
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
        repeat(min(removed.codePointCount(0, removed.length), MAX_MOVES)) { keys.tap(Keysyms.BACKSPACE) }
        keys.type(new.substring(same, new.length - kept))
        moveCursor(new, new.length - kept, newCursor)
        ownKeys = false
        report()
        return true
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
        val moves = if (to >= from) text.codePointCount(from, to) else -text.codePointCount(to, from)
        repeat(min(abs(moves), MAX_MOVES)) { keys.tap(if (moves < 0) Keysyms.LEFT else Keysyms.RIGHT) }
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
