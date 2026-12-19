package com.garathon.flatdroid.ui.theme

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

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
