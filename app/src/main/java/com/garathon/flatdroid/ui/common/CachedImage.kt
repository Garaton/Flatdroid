package com.garathon.flatdroid.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import com.garathon.flatdroid.util.image.BitmapMemoryCache
import com.garathon.flatdroid.util.image.ImageWork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * The picture for [key]: from [memory] at once when it is there, else [load]ed off the main thread
 * (and put in [memory] when given). Loading stops when the caller leaves the screen. Null until it
 * is ready, and when [key] is null or it can't be loaded.
 */
@Composable
fun rememberCachedImage(key: String?, memory: BitmapMemoryCache?, load: suspend () -> ImageBitmap?): State<ImageBitmap?> =
    produceState(key?.let { memory?.get(it) }, key) {
        // Shown for another key (a list row reused): that one's picture, not the last one's.
        value = key?.let { memory?.get(it) }
        if (value != null || key == null) return@produceState
        value = try {
            withContext(ImageWork.decode) { ImageWork.once(key) { memory?.get(key) ?: load()?.also { memory?.put(key, it) } } }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }
