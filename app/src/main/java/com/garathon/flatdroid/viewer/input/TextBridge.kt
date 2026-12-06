package com.garathon.flatdroid.viewer.input

import android.text.Editable
import android.text.Selection
import android.text.SpannableStringBuilder
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Android's keyboard on an app's text field ([TextField]), as a desktop input method: the keyboard
 * reads the text around the cursor from a copy kept here (so it can suggest, correct and capitalize),
 * and its edits go to the app ([edit]): composing text is shown in the app as it is typed, then
 * committed. The copy follows the app's own answers ([appChanged]); while edits are still on their
 * way it keeps what they made of it, unless the app's text already matches.
 *
 * What the protocol can't do goes as keys: Enter, and moving the cursor (arrow keys, as many as
 * the move). An app that doesn't tell its text ([TextField.textKnown]) gets every edit as keys
 * ([byKeys]): without its text it can't place the protocol's deletions. Key events from the
 * keyboard reach the view as a hardware keyboard's do. The keyboard is told where the selection
 * and the composing text are once per batch of its edits, so it never sees a state between two
 * of them (it would act on it).
 */
class TextBridge(
    private val view: View,
    private val keys: ViewerKeys,
    field: TextField,
    private val edit: WaylandClientEdit,
) : BaseInputConnection(view, true) {
    private val mirror = SpannableStringBuilder()
    private val imm = view.context.getSystemService(InputMethodManager::class.java)
    /** Edits sent that the app hasn't answered yet. */
    private var unanswered = 0
    /** Batches of edits open ([beginBatchEdit]): the keyboard is told only when the last ends. */
    private var batch = 0
    /**
     * The composing text is a word already typed that the keyboard took up again
     * ([setComposingRegion]): the app still shows it as plain text, until the keyboard changes it.
     */
    private var takenUp = false
    /** Keys sent by the bridge itself, whose answer it already waits for ([setSelection]). */
    private var ownKeys = false
    /**
     * A tap or a key went to the app, which hasn't told yet where its cursor went (GTK 3 tells only
     * when the keyboard's next edit comes): the copy's cursor may be wrong, so no word is taken up.
     */
    private var cursorUnsure = false
    /**
     * The app tells its text ([TextField.textKnown]). When it doesn't, the copy holds only what the
     * keyboard typed since the cursor last moved, the app's answers are left out, and what is
     * being composed is the app's text already ([byKeys]).
     */
    private var textKnown = field.textKnown
    /** What the keyboard was last told: selection start and end, composing start and end. */
    private var reported = IntArray(4) { -2 }

    init {
        show(field)
    }

    override fun getEditable(): Editable = mirror

    /** The app's field changed: the copy follows, unless the change answers one of several edits still on their way. */
    fun appChanged(field: TextField) {
        if (!field.textKnown) {
            unanswered = 0
            return
        }
        if (!textKnown) {
            // The app tells its text after all: the copy starts over from it.
            textKnown = true
            takenUp = false
            removeComposingSpans(mirror)
        }
        cursorUnsure = false
        when {
            field.byOther || matches(field) -> unanswered = 0
            unanswered > 0 -> if (--unanswered > 0) return
        }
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
            keys.tap(Keysyms.RETURN)
            report()
            return true
        }
        val (before, after) = takeUpEdit()
        send(before, after, commit = committed)
        super.commitText(text, newCursorPosition)
        report()
        return true
    }

    override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
        if (!textKnown) return byKeys { super.setComposingText(text, newCursorPosition) }
        val (before, after) = takeUpEdit()
        send(before, after, preedit = text.toString())
        super.setComposingText(text, newCursorPosition)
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
    }

    /**
     * The keyboard takes up a word already typed again (to suggest for it or correct it): the
     * app's text stays as it is until the keyboard changes the word ([takeUpEdit]). Only around
     * the cursor, with nothing selected: the app can delete only around its cursor.
     */
    override fun setComposingRegion(start: Int, end: Int): Boolean {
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
        if (cursorUnsure) {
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
        if (before.isEmpty() && after.isEmpty()) return true
        // The composing text stays shown (an edit without it would end it). A word taken up is
        // deleted with the rest, then shown as composing.
        val (wordBefore, wordAfter) = takeUpEdit()
        send(before + wordBefore, after + wordAfter, preedit = composing())
        super.deleteSurroundingText(beforeLength, afterLength)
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
        if (selStart != selEnd) {
            ownKeys = true
            keys.tap(if (target <= selStart) Keysyms.LEFT else Keysyms.RIGHT)
            ownKeys = false
            cursor = if (target <= selStart) selStart else selEnd
        }
        val moves = (target - cursor).coerceIn(-MAX_MOVES, MAX_MOVES)
        ownKeys = true
        repeat(abs(moves)) { keys.tap(if (moves < 0) Keysyms.LEFT else Keysyms.RIGHT) }
        ownKeys = false
        if (moves != 0 || selStart != selEnd) unanswered++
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
     * keyboard would type it there. The cursor may move ([cursorUnsure]).
     *
     * In an app that doesn't tell its text, what is around the cursor's new place isn't known: the
     * copy starts empty. After a [tap] the keyboard starts over too, as on a new field (its
     * suggestions were for the old place, and a copy empty before as well tells it nothing new).
     */
    fun letGo(tap: Boolean) {
        if (ownKeys) return
        cursorUnsure = true
        if (composingStart() >= 0) finishComposing()
        if (!textKnown) {
            mirror.clear()
            Selection.setSelection(mirror, 0)
            cursorUnsure = false
            if (tap) return imm?.restartInput(view) ?: Unit
        }
        report()
    }

    /**
     * After a lone tap ([ViewerView]): the app hasn't told where its cursor went (GTK 3 tells only
     * when an edit comes), so an empty edit asks it. It would replace a selection: only when none
     * can be there.
     */
    fun askCursor() {
        if (cursorUnsure && textKnown && composingStart() < 0) edit.editText(0, 0, "", null)
    }

    /** The keyboard leaves the field (another field, or the keyboard closed): what it was composing stays typed. */
    override fun closeConnection() {
        finishComposing()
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
        if (!takenUp) return "" to ""
        takenUp = false
        val cursor = Selection.getSelectionEnd(mirror)
        return mirror.substring(composingStart(), cursor) to mirror.substring(cursor, composingEnd())
    }

    /** The app's [field] already shows what the copy holds, the composing text aside: nothing is still on its way. */
    private fun matches(field: TextField): Boolean {
        if (takenUp) return field.text == mirror.toString() && field.cursor == Selection.getSelectionEnd(mirror)
        val start = composingStart()
        val text = if (start < 0) mirror.toString() else mirror.substring(0, start) + mirror.substring(composingEnd())
        val cursor = if (start < 0) Selection.getSelectionEnd(mirror) else start
        return field.text == text && field.cursor == cursor
    }

    /** Deletes [deleteBefore] and [deleteAfter] around the app's cursor, then commits [commit] and shows [preedit]. */
    private fun send(deleteBefore: String = "", deleteAfter: String = "", commit: String? = null, preedit: String? = null) {
        val deletes = deleteBefore.isNotEmpty() || deleteAfter.isNotEmpty()
        // An app may answer a deletion and the text that replaces it one at a time (GTK 3 does):
        // the state between them would look to the keyboard like the cursor moved.
        val replaces = deletes && (!commit.isNullOrEmpty() || !preedit.isNullOrEmpty())
        unanswered += if (replaces) 2 else 1
        edit.editText(TextField.utf8Length(deleteBefore), TextField.utf8Length(deleteAfter), commit, preedit)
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
fun interface WaylandClientEdit {
    fun editText(deleteBefore: Int, deleteAfter: Int, commit: String?, preedit: String?)
}
