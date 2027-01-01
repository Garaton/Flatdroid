package com.garathon.flatdroid.launcher.theme

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Turns a theme's own accent color ([base], `0xRRGGBB`) and the shades made from it into those of
 * [accent]: [base] becomes exactly [accent], and a lighter or darker shade keeps its place between
 * black, the base and white. Grays and other hues stay as they are.
 */
class AccentTint(private val base: Int, private val accent: Int, private val hueRange: Float = HUE_RANGE) {
    private val from = Hsl.of(base)
    private val to = Hsl.of(accent)
    private val known = HashMap<Int, Int>()

    /** [rgb] in the accent's shades, or itself when it isn't one of the base's. */
    fun map(rgb: Int): Int = known.getOrPut(rgb) { shade(rgb) }

    private fun shade(rgb: Int): Int {
        if (rgb == base) return accent
        val color = Hsl.of(rgb)
        val distance = abs(color.hue - from.hue).let { min(it, 360 - it) }
        if (color.saturation < MIN_SATURATION || distance > hueRange) return rgb
        val lightness = if (color.lightness <= from.lightness) {
            color.lightness / from.lightness * to.lightness
        } else {
            1 - (1 - color.lightness) / (1 - from.lightness) * (1 - to.lightness)
        }
        return Hsl(to.hue, (color.saturation / from.saturation * to.saturation).coerceIn(0f, 1f), lightness.coerceIn(0f, 1f)).rgb()
    }

    private companion object {
        /** Degrees; a theme's shades of one color round to slightly different hues. */
        const val HUE_RANGE = 3f
        const val MIN_SATURATION = 0.2f
    }
}

/** A color by hue (degrees), saturation and lightness (0 to 1). */
internal data class Hsl(val hue: Float, val saturation: Float, val lightness: Float) {
    fun rgb(): Int {
        val chroma = (1 - abs(2 * lightness - 1)) * saturation
        fun channel(offset: Int): Int {
            val k = (offset + hue / 30) % 12
            val value = lightness - chroma / 2 * max(-1f, minOf(k - 3, 9 - k, 1f))
            return (value * 255).roundToInt().coerceIn(0, 255)
        }
        return (channel(0) shl 16) or (channel(8) shl 8) or channel(4)
    }

    companion object {
        fun of(rgb: Int): Hsl {
            val r = (rgb shr 16 and 0xFF) / 255f
            val g = (rgb shr 8 and 0xFF) / 255f
            val b = (rgb and 0xFF) / 255f
            val high = maxOf(r, g, b)
            val low = minOf(r, g, b)
            val chroma = high - low
            val lightness = (high + low) / 2
            if (chroma == 0f) return Hsl(0f, 0f, lightness)
            val hue = 60 * when (high) {
                r -> ((g - b) / chroma + 6) % 6
                g -> (b - r) / chroma + 2
                else -> (r - g) / chroma + 4
            }
            return Hsl(hue, chroma / (1 - abs(2 * lightness - 1)), lightness)
        }
    }
}
