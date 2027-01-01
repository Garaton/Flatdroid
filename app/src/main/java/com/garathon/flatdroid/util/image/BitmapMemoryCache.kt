package com.garathon.flatdroid.util.image

import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap

/**
 * Decoded pictures by key, up to [maxBytes] in all (the least recently used go first), so a
 * picture scrolled out of view and back isn't decoded again.
 */
class BitmapMemoryCache(maxBytes: Int) {
    private val cache = object : LruCache<String, ImageBitmap>(maxOf(1, maxBytes)) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    operator fun get(key: String): ImageBitmap? = cache.get(key)

    fun put(key: String, bitmap: ImageBitmap) {
        cache.put(key, bitmap)
    }

    /** Drops the pictures whose keys start with [prefix]. */
    fun forget(prefix: String) {
        cache.snapshot().keys.filter { it.startsWith(prefix) }.forEach { cache.remove(it) }
    }

    fun clear() = cache.evictAll()
}
