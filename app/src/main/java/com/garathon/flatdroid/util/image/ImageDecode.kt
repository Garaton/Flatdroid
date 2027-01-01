package com.garathon.flatdroid.util.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.RectF
import android.os.Build
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import com.caverock.androidsvg.SVG

/**
 * Decoding with limits: the size is read first, a picture over [maxPixels] is refused, and the
 * rest is decoded no larger than the box asked for (never enlarged). Android's decoders are native
 * code, so a picture from an app or the network goes through here only in the isolated helper
 * ([ImageService], reached through [IsolatedImages]). In Flatdroid's own process this decodes only
 * what Flatdroid wrote itself (the icon cache's PNG).
 */
object ImageDecode {
    /** At most 16 million pixels (64 MB as decoded): a 12 MP photo fits. */
    const val MAX_PIXELS = 16L shl 20

    /** SVGs larger than this aren't rendered: AndroidSVG holds the whole document in memory. */
    const val MAX_SVG_BYTES = 1 shl 20

    /**
     * How a picture of [width] by [height] is decoded to fit [maxWidth] by [maxHeight]: halved
     * while it stays at least that big ([sample], cheap while decoding), then scaled the rest of
     * the way in the same decode (to [width] by [height] of the result).
     */
    data class Plan(val sample: Int, val width: Int, val height: Int)

    /** The plan for a picture of [width] by [height]; null when it has no size or is over [maxPixels]. */
    fun plan(width: Int, height: Int, maxWidth: Int, maxHeight: Int, maxPixels: Long = MAX_PIXELS): Plan? {
        if (width <= 0 || height <= 0 || maxWidth <= 0 || maxHeight <= 0) return null
        if (width.toLong() * height > maxPixels) return null
        val scale = minOf(maxWidth.toDouble() / width, maxHeight.toDouble() / height, 1.0)
        val outWidth = maxOf(1, Math.round(width * scale).toInt())
        val outHeight = maxOf(1, Math.round(height * scale).toInt())
        var sample = 1
        while (width / (sample * 2) >= outWidth && height / (sample * 2) >= outHeight) sample *= 2
        return Plan(sample, outWidth, outHeight)
    }

    /** A PNG, JPEG, WebP or GIF (its first frame) in [bytes], fitted to [maxWidth] by [maxHeight]; null if it can't be. */
    fun raster(bytes: ByteArray, maxWidth: Int, maxHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val plan = plan(bounds.outWidth, bounds.outHeight, maxWidth, maxHeight) ?: return null
        val scaling = scaling(plan, bounds.outWidth / plan.sample, bounds.outHeight / plan.sample)
        val options = BitmapFactory.Options().apply {
            inSampleSize = plan.sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            // Only the pixels are handed on, and read as sRGB.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            if (scaling != null) {
                inScaled = true
                inDensity = scaling.first
                inTargetDensity = scaling.second
            }
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.let { fitted(it, plan) }
    }

    /**
     * The density and target density that scale a [width] by [height] decode (already halved by
     * [Plan.sample]) to [plan]; null when it is already that size. Taken from the side that limits
     * the size: Android rounds each scaled side half up, so going by the other side can leave this
     * one a pixel over its box.
     */
    fun scaling(plan: Plan, width: Int, height: Int): Pair<Int, Int>? {
        // The smaller of plan.width / width and plan.height / height.
        val byWidth = plan.width.toLong() * height <= plan.height.toLong() * width
        val (density, target) = if (byWidth) width to plan.width else height to plan.height
        return (density to target).takeIf { density > target }
    }

    /**
     * [bitmap] no larger than [plan]: JPEG and WebP halve an odd side rounding up, where [plan]
     * rounds down, so their decode can come out a pixel over (and is then scaled once more).
     */
    private fun fitted(bitmap: Bitmap, plan: Plan): Bitmap {
        if (bitmap.width <= plan.width && bitmap.height <= plan.height) return bitmap
        val scaled = bitmap.scale(minOf(bitmap.width, plan.width), minOf(bitmap.height, plan.height))
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    /**
     * An SVG rendered on a [px] square (AndroidSVG), scaled by its viewBox to fill it (centered if
     * not square). Nothing external is loaded: AndroidSVG fetches images or fonts only through a
     * resolver, and none is registered.
     */
    fun svg(bytes: ByteArray, px: Int): Bitmap? {
        if (bytes.size > MAX_SVG_BYTES || px <= 0) return null
        val svg = SVG.getFromInputStream(bytes.inputStream())
        // A fixed width and height (`width="128px"`) would otherwise draw it at that size in the
        // top-left corner; an icon with no viewBox gets one from that size first.
        if (svg.documentViewBox == null && svg.documentWidth > 0 && svg.documentHeight > 0) {
            svg.setDocumentViewBox(0f, 0f, svg.documentWidth, svg.documentHeight)
        }
        svg.setDocumentWidth("100%")
        svg.setDocumentHeight("100%")
        val bitmap = createBitmap(px, px)
        svg.renderToCanvas(Canvas(bitmap), RectF(0f, 0f, px.toFloat(), px.toFloat()))
        return bitmap
    }
}
