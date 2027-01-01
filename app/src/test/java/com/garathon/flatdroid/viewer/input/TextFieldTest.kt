package com.garathon.flatdroid.viewer.input

import android.text.InputType
import com.garathon.flatdroid.viewer.input.TextField.Companion.HINT_AUTO_CAPITALIZATION
import com.garathon.flatdroid.viewer.input.TextField.Companion.HINT_HIDDEN_TEXT
import com.garathon.flatdroid.viewer.input.TextField.Companion.HINT_MULTILINE
import com.garathon.flatdroid.viewer.input.TextField.Companion.HINT_SENSITIVE_DATA
import com.garathon.flatdroid.viewer.input.TextField.Companion.HINT_SPELLCHECK
import com.garathon.flatdroid.viewer.input.TextField.Companion.PURPOSE_EMAIL
import com.garathon.flatdroid.viewer.input.TextField.Companion.PURPOSE_NORMAL
import com.garathon.flatdroid.viewer.input.TextField.Companion.PURPOSE_PASSWORD
import com.garathon.flatdroid.viewer.input.TextField.Companion.PURPOSE_PHONE
import com.garathon.flatdroid.viewer.input.TextField.Companion.PURPOSE_PIN
import com.garathon.flatdroid.viewer.input.TextField.Companion.PURPOSE_TERMINAL
import com.garathon.flatdroid.viewer.input.TextField.Companion.PURPOSE_URL
import com.garathon.flatdroid.viewer.protocol.textParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TextFieldTest {
    // "é" is 2 bytes, "€" 3, "😀" 4 (two chars).
    private val mixed = "aé€😀b"

    @Test
    fun bytesBecomeCharIndices() {
        assertEquals(listOf(0, 1, 2, 3, 5, 6, 6), listOf(0, 1, 3, 6, 10, 11, 99).map { TextField.charIndex(mixed, it) })
    }

    @Test
    fun aByteInsideACharacterGivesItsStart() {
        assertEquals(1, TextField.charIndex(mixed, 2))
        assertEquals(3, TextField.charIndex(mixed, 8))
    }

    @Test
    fun utf8LengthCountsEachCharactersBytes() {
        assertEquals(11, TextField.utf8Length(mixed))
        assertEquals(0, TextField.utf8Length(""))
    }

    @Test
    fun fromProtocolTurnsCursorAndAnchorIntoCharIndices() {
        val field = TextField.fromProtocol(mixed, 10, 1, 0, PURPOSE_NORMAL, byOther = true)
        assertEquals(TextField(mixed, cursor = 5, anchor = 1, byOther = true), field)
    }

    @Test
    fun anAppThatDoesntTellItsTextIsMarked() {
        val field = TextField.fromProtocol("", 0, 0, 0, PURPOSE_NORMAL, byOther = false, textKnown = false)
        assertEquals(TextField(textKnown = false), field)
    }

    @Test
    fun aTerminalTakesKeysNotWords() {
        assertNull(TextField(purpose = PURPOSE_TERMINAL).inputType)
    }

    @Test
    fun hintsBecomeTheKeyboardsFlags() {
        val type = TextField.inputType(HINT_MULTILINE or HINT_AUTO_CAPITALIZATION or HINT_SPELLCHECK, PURPOSE_NORMAL)
        assertEquals(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT,
            type,
        )
    }

    @Test
    fun hiddenTextIsAPasswordWithoutSuggestionFlags() {
        val password = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        assertEquals(password, TextField.inputType(HINT_HIDDEN_TEXT or HINT_SPELLCHECK, PURPOSE_NORMAL))
        assertEquals(password, TextField.inputType(HINT_SENSITIVE_DATA, PURPOSE_URL))
        assertEquals(password, TextField.inputType(0, PURPOSE_PASSWORD))
    }

    @Test
    fun purposesPickTheirKeyboards() {
        assertEquals(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, TextField.inputType(0, PURPOSE_URL))
        assertEquals(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, TextField.inputType(0, PURPOSE_EMAIL))
        assertEquals(InputType.TYPE_CLASS_PHONE, TextField.inputType(0, PURPOSE_PHONE))
        assertEquals(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD, TextField.inputType(0, PURPOSE_PIN))
    }

    @Test
    fun longTextIsSentInPartsThatDontCutACharacter() {
        assertEquals(listOf("aé", "€", "😀", "b"), textParts(mixed, limit = 4))
        assertEquals(listOf(mixed), textParts(mixed))
        assertEquals(emptyList<String>(), textParts(""))
    }

    @Test
    fun aSensitiveNumberIsntLearnt() {
        for (purpose in listOf(TextField.PURPOSE_DIGITS, TextField.PURPOSE_NUMBER)) {
            val type = TextField.inputType(TextField.HINT_SENSITIVE_DATA, purpose)!!
            assertEquals(InputType.TYPE_CLASS_NUMBER, type and InputType.TYPE_MASK_CLASS)
            assertEquals(InputType.TYPE_NUMBER_VARIATION_PASSWORD, type and InputType.TYPE_MASK_VARIATION)
            assertEquals(0, TextField.inputType(0, purpose)!! and InputType.TYPE_MASK_VARIATION)
        }
    }
}
