package com.garathon.flatdroid.ui.theme

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every animation in Flatdroid's own code follows Reduce motion: it goes through [motion] and the
 * other helpers in Motion.kt, or checks the setting itself. A new animation that doesn't fails
 * here, with its place. Kept on purpose, and so not looked for: flings (`animateDecay`), progress
 * indicators, Material's own ripples and component animations.
 */
class ReduceMotionTest {
    /** Functions whose animations run only where reduce motion was already checked (each used only in such a place). */
    private val checkedFunctions = mapOf("SettingsShell.kt" to listOf("pageTransition"))

    /** One kind of animation: where [call] is, [needs] must be within [around] of it. */
    private class Rule(val call: Regex, val needs: Regex, val why: String, val around: Around)

    private enum class Around {
        /** The call's own arguments. */
        ARGUMENTS,
        /** The first lines of its trailing lambda, after its arguments. */
        FIRST_LINES,
        /** The lines before it, and its own. */
        LINES_BEFORE,
    }

    private val rules = listOf(
        Rule(Regex("""\bAnimatedContent\("""), Regex("""instantChange\(\)"""), "an AnimatedContent's transitionSpec returns instantChange() with reduce motion", Around.ARGUMENTS),
        Rule(Regex("""\bAnimatedVisibility\("""), Regex("""motionIn\([\s\S]*motionOut\("""), "AnimatedVisibility's enter and exit go through motionIn and motionOut", Around.ARGUMENTS),
        Rule(Regex("""\bCrossfade\("""), Regex("""\bmotion\("""), "a Crossfade's spec goes through motion()", Around.ARGUMENTS),
        Rule(Regex("""\banimate\w+AsState\("""), Regex("""\bmotion\("""), "an animate…AsState spec goes through motion()", Around.ARGUMENTS),
        Rule(Regex("""\banimateContentSize\("""), Regex("""\bmotion\("""), "animateContentSize's spec goes through motion()", Around.ARGUMENTS),
        Rule(Regex("""\.animateTo\("""), Regex(""","""), "an Animatable's animateTo gets a spec from motion()", Around.ARGUMENTS),
        Rule(Regex("""\banimateScroll(To|By|ToItem|ToPage)\("""), Regex("""reduceMotion"""), "a scroll animation scrolls at once with reduce motion", Around.LINES_BEFORE),
        Rule(Regex("""\b(Horizontal|Vertical)Pager\("""), Regex("""instantSwipes\([\s\S]*pagerScrolls\(\)"""), "a pager swipes through instantSwipes and pagerScrolls", Around.ARGUMENTS),
        Rule(Regex("""(?<![\w.])Dialog\("""), Regex("""DialogMotion\(\)"""), "a Dialog calls DialogMotion() first", Around.FIRST_LINES),
        Rule(Regex("""\b(ValueAnimator|ObjectAnimator)\.of\w+\("""), Regex("""reduceMotion"""), "a view animation checks reduce motion before it starts", Around.LINES_BEFORE),
        Rule(Regex("""\b(updateTransition|rememberInfiniteTransition)\("""), Regex("""(?!)"""), "a transition goes through the helpers in Motion.kt (add one there)", Around.ARGUMENTS),
    )

    /** Specs: inside motion(), an AnimatedContent that checks, or a checked function. */
    private val spec = Regex("""\b(tween|spring|keyframes|repeatable|infiniteRepeatable)(<[^>]*>)?\(""")

    @Test
    fun everyAnimationFollowsReduceMotion() {
        val problems = mutableListOf<String>()
        val files = sources().filter { it.parentFile.name != "theme" || it.name !in OWN }
        assertTrue("no sources found", files.size > 50)
        for (file in files) {
            val text = code(file.readText())
            for (rule in rules) for (m in rule.call.findAll(text)) {
                if (!follows(rule, text, m)) problems += "${file.name}:${line(text, m.range.first)}: ${rule.why}"
            }
            val allowed = allowedRanges(file.name, text)
            for (m in spec.findAll(text)) {
                if (allowed.none { m.range.first in it }) problems += "${file.name}:${line(text, m.range.first)}: an animation spec goes through motion()"
            }
        }
        assertEquals("Animations that don't follow Reduce motion:\n" + problems.joinToString("\n"), emptyList<String>(), problems)
    }

    @Test
    fun aCheckedFunctionIsUsedOnlyWhereReduceMotionWasChecked() {
        for ((name, functions) in checkedFunctions) {
            val file = sources().single { it.name == name }
            val text = code(file.readText())
            for (function in functions) {
                val uses = Regex("""\b$function\(""").findAll(text).filter { !text.substring(0, it.range.first).trimEnd().endsWith("fun") }.toList()
                assertTrue("$name: $function is used", uses.isNotEmpty())
                for (use in uses) assertTrue("$name: $function used outside an AnimatedContent that checks", inCheckedContent(text, use.range.first))
            }
        }
    }

    @Test
    fun theRulesCatchAnAnimationLeftOut() {
        val text = code(
            """
            val a by animateFloatAsState(1f, tween(300))
            AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut()) {}
            Dialog(onDismissRequest = {}) {
                Text("x")
            }
            """.trimIndent(),
        )
        val caught = rules.count { rule -> rule.call.findAll(text).any { !follows(rule, text, it) } }
        assertEquals(3, caught)
        assertTrue(spec.findAll(text).any { m -> allowedRanges("x.kt", text).none { m.range.first in it } })
    }

    /** Whether the [rule]'s call at [m] has what it needs around it. */
    private fun follows(rule: Rule, text: String, m: MatchResult): Boolean {
        val open = m.range.last
        val span = when (rule.around) {
            Around.ARGUMENTS -> text.substring(open + 1, closing(text, open))
            Around.FIRST_LINES -> lines(text, closing(text, open), after = 2)
            Around.LINES_BEFORE -> lines(text, m.range.first, before = 16)
        }
        // animate…AsState: its spec may be a value made by motion() above.
        return rule.needs.containsMatchIn(span) || (rule.call.pattern.contains("AsState") && specFromMotion(text, span))
    }

    // Where the spec may be: inside motion()'s arguments, an AnimatedContent that checks, a checked function.
    private fun allowedRanges(name: String, text: String): List<IntRange> = buildList {
        for (m in Regex("""\bmotion(<[^>]*>)?\(""").findAll(text)) add(m.range.last..closing(text, m.range.last))
        for (m in Regex("""\bAnimatedContent\(""").findAll(text)) {
            val end = closing(text, m.range.last)
            if (text.substring(m.range.last, end).contains("instantChange()")) add(m.range.last..end)
        }
        for (function in checkedFunctions[name].orEmpty()) {
            val start = Regex("""\bfun $function\(""").find(text)?.range?.first ?: continue
            val end = text.indexOf("\n\n", start).takeIf { it >= 0 } ?: text.length
            add(start..end)
        }
    }

    private fun inCheckedContent(text: String, at: Int): Boolean = Regex("""\bAnimatedContent\(""").findAll(text).any {
        val end = closing(text, it.range.last)
        at in it.range.last..end && text.substring(it.range.last, end).contains("instantChange()")
    }

    /** An argument that is a value assigned from motion() earlier in the file. */
    private fun specFromMotion(text: String, arguments: String): Boolean =
        Regex("""(?:^|,)\s*(\w+)\s*(?=,|$)""").findAll(arguments).any { arg ->
            Regex("""val\s+${arg.groupValues[1]}\s*=\s*motion""").containsMatchIn(text)
        }

    private fun sources(): List<File> {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    /** [source] with comments and string literals blanked out (offsets kept), so their brackets don't count. */
    private fun code(source: String): String {
        val out = StringBuilder(source)
        var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> while (i < source.length && source[i] != '\n') out.setCharAt(i++, ' ')
                source.startsWith("/*", i) -> {
                    val end = source.indexOf("*/", i + 2).let { if (it < 0) source.length else it + 2 }
                    while (i < end) { if (source[i] != '\n') out.setCharAt(i, ' '); i++ }
                }
                source.startsWith("\"\"\"", i) -> {
                    val end = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                    while (i < end) { if (source[i] != '\n') out.setCharAt(i, ' '); i++ }
                }
                source[i] == '"' -> {
                    i++
                    while (i < source.length && source[i] != '"' && source[i] != '\n') {
                        if (source[i] == '\\') out.setCharAt(i++, ' ')
                        if (i < source.length) out.setCharAt(i++, ' ')
                    }
                    i++
                }
                source[i] == '\'' && i + 2 < source.length && (source[i + 2] == '\'' || source[i + 1] == '\\') -> {
                    val end = source.indexOf('\'', i + 2) + 1
                    i++
                    while (i < end - 1) out.setCharAt(i++, ' ')
                    i = end
                }
                else -> i++
            }
        }
        return out.toString()
    }

    /** The index of the bracket closing the one at [open]. */
    private fun closing(text: String, open: Int): Int {
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return i
            }
        }
        return text.length
    }

    private fun lines(text: String, at: Int, before: Int = 0, after: Int = 0): String {
        var start = at
        repeat(before + 1) { start = text.lastIndexOf('\n', start - 1).coerceAtLeast(0) }
        var end = at
        repeat(after + 1) { end = text.indexOf('\n', end + 1).let { if (it < 0) text.length else it } }
        return text.substring(start, end)
    }

    private fun line(text: String, at: Int) = text.substring(0, at).count { it == '\n' } + 1

    private companion object {
        /** The helpers themselves. */
        val OWN = setOf("Motion.kt", "WindowMotion.kt")
    }
}
