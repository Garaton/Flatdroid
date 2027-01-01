package com.garathon.flatdroid.ui.common

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.delete
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Output that keeps arriving (a task's log, a command's output), selectable for copying. A
 * read-only text field rather than a SelectionContainer: the text can change while part of it is
 * selected, and the selection stays where it was. The field scrolls itself with [scroll] (give
 * it a bounded height), so a long press selects in place. A selection's end dragged past the
 * top or bottom scrolls the log along with it, which the field doesn't do itself.
 *
 * The text is laid out and drawn whole: a few hundred thousand characters hold the main thread
 * for seconds on a slow phone, so a long log is shown by its end ([LogTail]). It isn't kept
 * through a restart of the screen (the log comes back from where it is kept).
 */
@Composable
fun LogText(text: String, scroll: ScrollState, modifier: Modifier = Modifier) {
    val state = remember { TextFieldState(text) }
    LaunchedEffect(text) {
        val shown = state.text
        if (shown.toString() == text) return@LaunchedEffect
        // A log grows at its end and loses lines at its start: the selection moves with the text it is on.
        val dropped = droppedLines(shown, text)
        state.edit {
            if (dropped != null) {
                delete(0, dropped)
                append(text, length, text.length)
            } else {
                val (start, end) = selection.start to selection.end
                replace(0, length, text)
                selection = TextRange(start.coerceAtMost(text.length), end.coerceAtMost(text.length))
            }
        }
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    LaunchedEffect(state, scroll) {
        var last = state.selection
        snapshotFlow { state.selection }.collect { selection ->
            val before = last
            last = selection
            if (selection.collapsed) return@collect
            // The end being dragged: the one that moved.
            val moved = when {
                selection.end != before.end -> selection.end
                selection.start != before.start -> selection.start
                else -> return@collect
            }
            val line = layout?.getCursorRect(moved.coerceIn(0, state.text.length)) ?: return@collect
            // Kept in view with a line to spare.
            val below = line.bottom + line.height - (scroll.value + scroll.viewportSize)
            val above = scroll.value - (line.top - line.height)
            when {
                below > 0 -> scroll.scrollBy(below)
                above > 0 -> scroll.scrollBy(-above)
            }
        }
    }
    BasicTextField(
        state = state,
        readOnly = true,
        lineLimits = TextFieldLineLimits.MultiLine(),
        scrollState = scroll,
        onTextLayout = { result -> layout = result() },
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, color = LocalContentColor.current),
        modifier = modifier,
    )
}

/**
 * Keeps [scroll] at the end of a log as it grows, until the reader scrolls up to read something:
 * the log follows again once they are back at the end, or nearly. Opens at the end.
 */
@Composable
fun FollowEnd(scroll: ScrollState) {
    val slack = with(LocalDensity.current) { END_SLACK.roundToPx() }
    LaunchedEffect(scroll, slack) {
        var following = true
        // Only moves tell, against the end as it is then: a log that grows under a finger resting at its end is still followed.
        launch {
            snapshotFlow { scroll.value }.collect { value -> if (scroll.isScrollInProgress) following = value >= scroll.maxValue - slack }
        }
        // The end as laid out: new text changes it a frame after it arrives. Never against the reader's own
        // scroll: that one wins, and its CancellationException would end the following for good.
        snapshotFlow { scroll.maxValue to scroll.isScrollInProgress }.collect { (end, moving) ->
            if (following && !moving && scroll.value != end) scroll.scrollTo(end)
        }
    }
}

/** How near the end a scroll must stop to follow it again: about three lines, as the log goes on while the finger moves. */
private val END_SLACK = 48.dp

/**
 * How many characters at the start of [shown], whole lines, [text] no longer has, when the rest of
 * [shown] starts [text] (lines went at the start and maybe came at the end); null when it doesn't.
 */
internal fun droppedLines(shown: CharSequence, text: String): Int? {
    val old = shown.toString()
    var start = 0
    while (true) {
        if (text.regionMatches(0, old, start, old.length - start)) return start
        val next = old.indexOf('\n', start)
        if (next < 0) return null
        start = next + 1
    }
}

/**
 * The end of a log, as much as [LogText] shows at once: its last lines, at most [maxLines] and
 * [maxChars] characters (a longer last line is cut at its start). [hidden] lines came before.
 */
class LogTail(val text: String, val hidden: Int) {
    companion object {
        /** Lines laid out in about a tenth of a second on a slow phone (verify). */
        const val MAX_LINES = 300
        const val MAX_CHARS = 16_000

        fun of(lines: List<String>, maxLines: Int = MAX_LINES, maxChars: Int = MAX_CHARS): LogTail {
            var first = lines.size
            var chars = 0
            while (first > 0 && lines.size - first < maxLines) {
                val next = lines[first - 1].length + 1
                if (chars + next > maxChars && first < lines.size) break
                chars += next
                first--
            }
            val text = lines.subList(first, lines.size).joinToString("\n")
            return LogTail(if (text.length > maxChars) text.substring(text.length - maxChars) else text, first)
        }
    }
}
