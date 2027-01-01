package com.garathon.flatdroid.viewer.input

import android.text.InputType

/**
 * The text field an app has focused, as the compositor's input method protocol tells it: the text
 * around the cursor ([text], which the app may cut to its paragraph), the cursor and the other end
 * of the selection ([cursor], [anchor], as indices into [text]'s chars), and what the field takes
 * ([hint], [purpose]: text-input's content hint bits and purpose). [byOther]: the app changed the
 * text itself, not as the keyboard's answer. [textKnown]: the app tells its text at all (some
 * never do, and then [text] is empty and [cursor] 0 whatever the field holds).
 */
data class TextField(
    val text: String = "",
    val cursor: Int = 0,
    val anchor: Int = 0,
    val hint: Int = 0,
    val purpose: Int = PURPOSE_NORMAL,
    val byOther: Boolean = false,
    val textKnown: Boolean = true,
) {
    /** Android's input type for the field, or null when the keyboard should only press keys (a terminal). */
    val inputType: Int? get() = inputType(hint, purpose)

    companion object {
        /** The field's [text] with [cursorByte] and [anchorByte] given in UTF-8 bytes, as the protocol counts. */
        fun fromProtocol(text: String, cursorByte: Int, anchorByte: Int, hint: Int, purpose: Int, byOther: Boolean, textKnown: Boolean = true) =
            TextField(text, charIndex(text, cursorByte), charIndex(text, anchorByte), hint, purpose, byOther, textKnown)

        /** The index of the char that starts at UTF-8 byte [byte] of [text] (the end past it; inside a character, the character's start). */
        fun charIndex(text: String, byte: Int): Int {
            var bytes = 0
            var i = 0
            while (i < text.length) {
                val codePoint = text.codePointAt(i)
                val size = utf8Size(codePoint)
                if (bytes + size > byte) return i
                bytes += size
                i += Character.charCount(codePoint)
            }
            return text.length
        }

        /** How many UTF-8 bytes [text] takes. */
        fun utf8Length(text: CharSequence): Int {
            var bytes = 0
            var i = 0
            while (i < text.length) {
                val codePoint = Character.codePointAt(text, i)
                bytes += utf8Size(codePoint)
                i += Character.charCount(codePoint)
            }
            return bytes
        }

        private fun utf8Size(codePoint: Int) = when {
            codePoint < 0x80 -> 1
            codePoint < 0x800 -> 2
            codePoint < 0x10000 -> 3
            else -> 4
        }

        /** What is typed there isn't for others to see or for the keyboard to learn. */
        fun isHidden(hint: Int, purpose: Int): Boolean =
            hint and (HINT_HIDDEN_TEXT or HINT_SENSITIVE_DATA) != 0 || purpose == PURPOSE_PASSWORD || purpose == PURPOSE_PIN
        /**
         * Android's input type for a field of text-input's [hint] and [purpose]: suggestions where
         * the field takes words, none for passwords and other hidden text, digits and phone
         * numbers on their own keyboards. Null for a terminal: it takes keys, not words.
         */
        fun inputType(hint: Int, purpose: Int): Int? {
            val hidden = isHidden(hint, purpose)
            return when (purpose) {
                PURPOSE_TERMINAL -> null
                PURPOSE_PASSWORD -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                PURPOSE_PIN -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                PURPOSE_DIGITS -> InputType.TYPE_CLASS_NUMBER or (if (hidden) InputType.TYPE_NUMBER_VARIATION_PASSWORD else 0)
                PURPOSE_NUMBER -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED or
                    (if (hidden) InputType.TYPE_NUMBER_VARIATION_PASSWORD else 0)
                PURPOSE_PHONE -> InputType.TYPE_CLASS_PHONE
                PURPOSE_DATE -> InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE
                PURPOSE_TIME -> InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME
                PURPOSE_DATETIME -> InputType.TYPE_CLASS_DATETIME
                else -> {
                    val variation = when {
                        hidden -> InputType.TYPE_TEXT_VARIATION_PASSWORD
                        purpose == PURPOSE_URL -> InputType.TYPE_TEXT_VARIATION_URI
                        purpose == PURPOSE_EMAIL -> InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                        purpose == PURPOSE_NAME -> InputType.TYPE_TEXT_VARIATION_PERSON_NAME
                        else -> InputType.TYPE_TEXT_VARIATION_NORMAL
                    }
                    var type = InputType.TYPE_CLASS_TEXT or variation
                    if (!hidden) {
                        if (hint and HINT_MULTILINE != 0) type = type or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        if (hint and HINT_AUTO_CAPITALIZATION != 0) type = type or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                        if (hint and HINT_SPELLCHECK != 0) type = type or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
                    }
                    type
                }
            }
        }

        // text-input's content hints (bits) and purposes.
        const val HINT_SPELLCHECK = 0x2
        const val HINT_AUTO_CAPITALIZATION = 0x4
        const val HINT_HIDDEN_TEXT = 0x40
        const val HINT_SENSITIVE_DATA = 0x80
        const val HINT_MULTILINE = 0x200
        const val PURPOSE_NORMAL = 0
        const val PURPOSE_DIGITS = 2
        const val PURPOSE_NUMBER = 3
        const val PURPOSE_PHONE = 4
        const val PURPOSE_URL = 5
        const val PURPOSE_EMAIL = 6
        const val PURPOSE_NAME = 7
        const val PURPOSE_PASSWORD = 8
        const val PURPOSE_PIN = 9
        const val PURPOSE_DATE = 10
        const val PURPOSE_TIME = 11
        const val PURPOSE_DATETIME = 12
        const val PURPOSE_TERMINAL = 13
    }
}
