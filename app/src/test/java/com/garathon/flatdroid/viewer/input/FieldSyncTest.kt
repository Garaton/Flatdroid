package com.garathon.flatdroid.viewer.input

import com.garathon.flatdroid.viewer.input.FieldSync.Press
import com.garathon.flatdroid.viewer.input.FieldSync.State
import com.garathon.flatdroid.viewer.input.FieldSync.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FieldSyncTest {
    private val typed = State("previous another", 16)
    private val picked = State("previously another", 10)
    /** GTK 3's answer to the deletion before the suggestion's text. */
    private val deleted = State(" another", 0)
    private val tapped = State("previously another", 14)

    private fun FieldSync.reportOf(state: State, byOther: Boolean = false, selected: Boolean = false, inSync: Boolean = false, now: Long = 0) =
        report(state, selected, byOther, inSync, now)

    /** A suggestion picked for a word taken up: the word deleted, then the suggestion committed. */
    private fun FieldSync.pick() = sent(picked, now = 0, between = deleted)

    @Test
    fun answersToEditsBeforeTheLastAreLeftOut() {
        val sync = FieldSync()
        sync.pick()
        assertEquals(Verdict.LATE, sync.reportOf(deleted))
        assertEquals(Verdict.IN_SYNC, sync.reportOf(picked, inSync = true))
    }

    @Test
    fun chromiumsLateStateFromBeforeAnEditIsLeftOut() {
        val sync = FieldSync()
        // "previous" composed (not the app's text yet), then "previously" committed.
        sync.sent(State("", 0), now = 0)
        assertEquals(Verdict.IN_SYNC, sync.reportOf(State("", 0), inSync = true))
        sync.sent(picked.copy(text = "previously", cursor = 10), now = 0, from = State("", 0))
        assertEquals(Verdict.LATE, sync.reportOf(State("", 0)))
        assertEquals(Verdict.IN_SYNC, sync.reportOf(State("previously", 10), inSync = true))
        assertEquals(Verdict.LATE, sync.reportOf(State("", 0)))
    }

    @Test
    fun aChangeOfTheAppsOwnIsTaken() {
        val sync = FieldSync()
        assertEquals(Verdict.ADOPT, sync.reportOf(State("undone", 0), byOther = true))
    }

    @Test
    fun anAnswerLaterThanAppsTakeIsTheAppsOwnState() {
        val sync = FieldSync()
        sync.sent(typed, now = 0)
        assertEquals(Verdict.ADOPT, sync.reportOf(typed, now = FieldSync.ANSWER_MS + 1))
    }

    @Test
    fun gtk3TapRightAfterAPick() {
        val sync = FieldSync()
        sync.pick()
        sync.letGo(picked, Press.MOVE)
        assertTrue(sync.unsure)
        // Its answers to the pick, then its state as it takes the tap.
        assertEquals(Verdict.LATE, sync.reportOf(deleted))
        assertEquals(Verdict.LATE, sync.reportOf(picked))
        assertEquals(Verdict.ASK, sync.reportOf(picked, byOther = true))
        sync.ask()
        assertEquals(Verdict.ADOPT, sync.reportOf(tapped))
    }

    @Test
    fun gtk3TapWhereTheCursorWas() {
        val sync = FieldSync()
        sync.letGo(picked, Press.MOVE)
        assertEquals(Verdict.ASK, sync.reportOf(picked, byOther = true))
        sync.ask()
        assertEquals(Verdict.ADOPT, sync.reportOf(picked))
    }

    @Test
    fun anAnswerOfTheOldStateIsAskedAgainWhenTheAppDidntTellItTookTheTap() {
        val sync = FieldSync()
        sync.letGo(picked, Press.MOVE)
        sync.ask()
        // GTK 3 busy: asked before it took the tap.
        assertEquals(Verdict.ASK_AGAIN, sync.reportOf(picked))
        sync.ask()
        assertEquals(Verdict.ADOPT, sync.reportOf(picked))
    }

    @Test
    fun gtk3TapInASelectionIsAskedOnlyLater() {
        val sync = FieldSync()
        sync.letGo(picked, Press.MOVE_LATER)
        assertEquals(Verdict.LATE, sync.reportOf(picked, byOther = true))
        sync.ask()
        assertEquals(Verdict.ADOPT, sync.reportOf(tapped))
    }

    @Test
    fun gtk3DoubleTapTellsNothingSoTheCopyWaits() {
        val sync = FieldSync()
        sync.letGo(picked, Press.MOVE)
        sync.letGo(null, Press.SELECT)
        assertNull(sync.before)
        // The first tap's late answer and the second's state as it takes it.
        assertEquals(Verdict.LATE, sync.reportOf(tapped))
        assertEquals(Verdict.LATE, sync.reportOf(tapped, byOther = true))
        assertTrue(sync.unsure)
    }

    @Test
    fun qtTellsATapRightAfterAPickItDidntAnswer() {
        val sync = FieldSync()
        sync.pick()
        sync.letGo(picked, Press.MOVE)
        assertEquals(Verdict.ADOPT, sync.reportOf(State("another line", 6)))
        assertFalse(sync.unsure)
    }

    @Test
    fun qtTellsASelection() {
        val sync = FieldSync()
        sync.letGo(picked, Press.SELECT)
        assertEquals(Verdict.ADOPT, sync.reportOf(State("previously another", 18), selected = true))
    }

    @Test
    fun aSelectingPressWithoutASelectionToldWaits() {
        val sync = FieldSync()
        sync.letGo(picked, Press.SELECT)
        assertEquals(Verdict.LATE, sync.reportOf(tapped))
    }

    @Test
    fun anAppThatDoesntAnswerAskingHadNothingToTell() {
        val sync = FieldSync()
        sync.letGo(picked, Press.MOVE)
        assertNull(sync.stayed())
        sync.ask()
        assertEquals(picked, sync.stayed())
    }

    @Test
    fun anotherAppTellingWhereATapWentIsTaken() {
        val sync = FieldSync()
        sync.letGo(picked, Press.MOVE)
        assertEquals(Verdict.ADOPT, sync.reportOf(tapped, byOther = true))
    }

    @Test
    fun typingWhileUnsureIsAnsweredWithTheAppsState() {
        val sync = FieldSync()
        sync.sent(typed, now = 0)
        sync.letGo(typed, Press.SELECT)
        sync.sent(State("q", 1), now = 0)
        assertEquals(Verdict.LATE, sync.reportOf(typed))
        assertEquals(Verdict.ADOPT, sync.reportOf(State("previous qanother", 10)))
    }

    @Test
    fun keysWhileUnsureAreTakenBeforeAsking() {
        val sync = FieldSync()
        sync.letGo(picked, Press.SELECT)
        sync.keysSent()
        // GTK 3's state as it takes the Backspace: not yet deleted.
        assertEquals(Verdict.ASK, sync.reportOf(tapped, byOther = true))
    }

    @Test
    fun theKeyboardsOwnCursorMovesAreLeftOut() {
        val sync = FieldSync()
        for (cursor in 10 downTo 7) sync.sent(State("previously another", cursor), now = 0)
        // GTK 3 tells the place before each arrow key.
        assertEquals(Verdict.LATE, sync.reportOf(State("previously another", 10), byOther = true))
        assertEquals(Verdict.LATE, sync.reportOf(State("previously another", 9), byOther = true))
        assertEquals(Verdict.IN_SYNC, sync.reportOf(State("previously another", 7), inSync = true))
    }

    @Test
    fun anAnswerToTypingWhileUnsureIsLateAfterTheNextKeyToo() {
        val sync = FieldSync()
        // A letter and Enter, twice, faster than the app answers.
        sync.letGo(State("f", 1), Press.MOVE)
        sync.sent(State("f", 1), now = 0, from = State("", 0))
        sync.letGo(State("f", 1), Press.MOVE)
        // The answer to the second letter, from the line before the second Enter.
        assertEquals(Verdict.LATE, sync.reportOf(State("f", 1), now = 50))
        assertTrue(sync.unsure)
        // Once answers can no longer be on their way, a report is the app's state.
        assertEquals(Verdict.ADOPT, sync.reportOf(State("f", 1), now = FieldSync.ANSWER_MS + 100))
    }

    @Test
    fun anAppShowingTheComposingTextAsItsTextIsWrong() {
        val sync = FieldSync()
        // "a" composed after "abc": the app's text stays "abc" until it is committed.
        sync.sent(State("abc", 3), now = 0, wrong = listOf(State("abca", 4)))
        assertEquals(Verdict.WRONG, sync.reportOf(State("abca", 4)))
    }

    @Test
    fun anAppLeavingOutADeletionIsWrong() {
        val sync = FieldSync()
        // "abc" taken up and replaced by "abcd": "abcabcd" when the deletion is left out.
        sync.sent(State("abcd", 4), now = 0, between = State("", 0), from = State("abc", 3), wrong = listOf(State("abcabcd", 7)))
        assertEquals(Verdict.LATE, sync.reportOf(State("abc", 3)))
        assertEquals(Verdict.WRONG, sync.reportOf(State("abcabcd", 7)))
    }

    @Test
    fun aWrongStateTheCopyWentThroughToo() {
        val sync = FieldSync()
        sync.sent(State("abc", 3), now = 0, wrong = listOf(State("abca", 4)))
        // The keyboard commits the "a" it composed: the app's text is "abca" now.
        sync.sent(State("abca", 4), now = 0, from = State("abc", 3))
        assertEquals(Verdict.IN_SYNC, sync.reportOf(State("abca", 4), inSync = true))
    }

    @Test
    fun aWrongStateLongAfterTheEditIsTheAppsOwn() {
        val sync = FieldSync()
        sync.sent(State("abc", 3), now = 0, wrong = listOf(State("abca", 4)))
        assertEquals(Verdict.ADOPT, sync.reportOf(State("abca", 4), now = FieldSync.ANSWER_MS + 1))
    }

    @Test
    fun composingTextRightAfterTheKeyboardsEnterIsTheAppShowingItAsItsText() {
        assertTrue(FieldSync.countsComposingAfterEnter(State("one\nf\ntwo", 5), "f"))
        // An app following the protocol: its cursor starts the line.
        assertFalse(FieldSync.countsComposingAfterEnter(State("one\n\ntwo", 4), "f"))
        assertFalse(FieldSync.countsComposingAfterEnter(State("one\nff", 6), "f"))
        assertFalse(FieldSync.countsComposingAfterEnter(State("one\nf", 5), ""))
    }
}
