package com.garathon.flatdroid.ui.theme

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.launch
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider

/**
 * The Reduce motion setting, for Flatdroid's own screens ([FlatdroidTheme] provides it): its
 * animations jump to where they end, and lists don't stretch past their ends. Flings stay (the
 * list follows the finger's own movement), and so do progress indicators (they tell that work
 * goes on) and the press ripple (feedback where the finger is).
 */
val LocalReduceMotion = staticCompositionLocalOf { false }

/** [spec], or a jump to its end with reduce motion. */
@Composable
fun <T> motion(spec: FiniteAnimationSpec<T>): FiniteAnimationSpec<T> = if (LocalReduceMotion.current) snap() else spec

/** [enter], or none with reduce motion. */
@Composable
fun motionIn(enter: EnterTransition): EnterTransition = if (LocalReduceMotion.current) EnterTransition.None else enter

/** [exit], or none with reduce motion. */
@Composable
fun motionOut(exit: ExitTransition): ExitTransition = if (LocalReduceMotion.current) ExitTransition.None else exit

/**
 * An [androidx.compose.animation.AnimatedContent] change with reduce motion: the new content shows
 * at once, the old one stays until it is drawn. (With no transition at all both would be drawn
 * over each other while the new one composes.)
 */
fun instantChange(): ContentTransform =
    ContentTransform(fadeIn(snap()), fadeOut(snap()), sizeTransform = SizeTransform { _, _ -> snap() })

/**
 * A pager's swipes with reduce motion ([pagerScrolls] false): the page switches at once, one page
 * for a swipe past [SWIPE_DISTANCE], instead of following the finger and settling. A scroll inside
 * a page (a row of screenshots) goes first, and what it leaves over counts, as in the pager.
 */
@Composable
fun Modifier.instantSwipes(pager: PagerState, enabled: Boolean = true): Modifier {
    if (!LocalReduceMotion.current || !enabled) return this
    val scope = rememberCoroutineScope()
    val distance = with(LocalDensity.current) { SWIPE_DISTANCE.toPx() }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    fun switch(travel: Float) {
        if (abs(travel) < distance) return
        // A swipe to the left goes on to the next page (to the previous one right to left).
        val step = if ((travel < 0) != rtl) 1 else -1
        val to = (pager.currentPage + step).coerceIn(0, pager.pageCount - 1)
        if (to != pager.currentPage) scope.launch { pager.scrollToPage(to) }
    }
    // What scrolls inside a page leaves over, sideways.
    val leftOver = remember(pager, distance, rtl) {
        object : NestedScrollConnection {
            var travel = 0f
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                travel += available.x
                return Offset(available.x, 0f)
            }
            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                switch(travel)
                travel = 0f
                return Velocity.Zero
            }
        }
    }
    return nestedScroll(leftOver).pointerInput(pager, distance, rtl) {
        var travel = 0f
        detectHorizontalDragGestures(onDragStart = { travel = 0f }, onDragEnd = { switch(travel) }) { change, amount ->
            change.consume()
            travel += amount
        }
    }
}

/** Whether a pager's own scrolling is on: off with reduce motion, which swipes by [instantSwipes]. */
@Composable
fun pagerScrolls(): Boolean = !LocalReduceMotion.current

/** How far a swipe goes for [instantSwipes] to switch the page. */
private val SWIPE_DISTANCE = 48.dp

/**
 * Called first inside a [androidx.compose.ui.window.Dialog]: with reduce motion its window comes and
 * goes without Android's fade (set before its first frame is drawn, so the opening has none too).
 */
@Composable
fun DialogMotion() {
    val reduce = LocalReduceMotion.current
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    val animations = remember(window) { window.attributes.windowAnimations }
    SideEffect { window.setWindowAnimations(if (reduce) 0 else animations) }
}
