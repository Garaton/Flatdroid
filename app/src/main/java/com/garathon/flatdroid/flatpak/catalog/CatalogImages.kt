package com.garathon.flatdroid.flatpak.catalog

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.garathon.flatdroid.flatpak.flathub.FlathubHosts
import com.garathon.flatdroid.settings.MobileData
import com.garathon.flatdroid.settings.mobileDataPolicy
import com.garathon.flatdroid.util.image.BitmapMemoryCache
import com.garathon.flatdroid.util.image.ImageDiskCache
import com.garathon.flatdroid.util.image.ImageWork
import com.garathon.flatdroid.util.image.IsolatedImages
import com.garathon.flatdroid.util.io.readBytesUpTo
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.withContext

/**
 * Screenshots for the browser: downloaded with Android's HttpURLConnection (https only, Flathub's
 * hosts only, a size limit, nothing on mobile data when downloads there are off) and decoded in
 * the isolated helper ([IsolatedImages]). Kept on disk in the catalog's cache folder for one run
 * of Flatdroid ([clearAtStart]), and dropped when the index is rebuilt; the decoded ones are kept
 * in memory apart from icons, until the browser is left ([release]).
 */
object CatalogImages {
    private const val MAX_BYTES = 12 * 1024 * 1024
    private const val DISK_BYTES = 64L * 1024 * 1024
    private const val TIMEOUT_MS = 15_000

    @Volatile private var memory: BitmapMemoryCache? = null
    @Volatile private var disk: ImageDiskCache? = null

    /**
     * Apps whose screenshots the user asked for on mobile data (downloads there set to Ask), one
     * page at a time: shown again without asking for the rest of this run, as they are on disk by
     * then. Forgotten with the pictures (at start, on a rebuild).
     */
    private val allowedOnMobileData = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    fun allowedOnMobileData(appId: String) = appId in allowedOnMobileData

    fun allowOnMobileData(appId: String) {
        allowedOnMobileData += appId
    }

    fun dir(context: Context) = File(context.cacheDir, "catalog/images")

    /** Decoded screenshots: a tenth of the app's memory class (25 MB of 256 MB) for all of them. */
    fun memory(context: Context): BitmapMemoryCache = memory ?: synchronized(this) {
        memory ?: run {
            val memoryClass = context.getSystemService(ActivityManager::class.java)?.memoryClass ?: 128
            BitmapMemoryCache(memoryClass * 1024 * 1024 / 10).also { memory = it }
        }
    }

    private fun disk(context: Context): ImageDiskCache = disk ?: synchronized(this) {
        disk ?: ImageDiskCache(dir(context), DISK_BYTES).also { disk = it }
    }

    /**
     * [url]'s picture no larger than [maxWidth] by [maxHeight]: from disk, else downloaded; null
     * when it can't be had (or not now: on mobile data with downloads there off).
     */
    suspend fun load(context: Context, url: String, maxWidth: Int, maxHeight: Int): ImageBitmap? {
        // The second lock, for an index made before AppStreamReader left other hosts out.
        if (!FlathubHosts.allows(url)) return null
        val app = context.applicationContext
        val cache = disk(app)
        val bytes = ImageWork.once(url) {
            cache.get(url)?.let { file -> file.inputStream().use { it.readBytesUpTo(MAX_BYTES.toLong()) } }
                ?: run {
                    if (mobileDataPolicy(app) == MobileData.NEVER) return@run null
                    withContext(ImageWork.download) { download(url) }?.also { bytes -> cache.put(url) { it.write(bytes) } }
                }
        } ?: return null
        val bitmap = IsolatedImages.decode(app, bytes, svg = false, maxWidth, maxHeight) ?: return null
        return shown(bitmap).asImageBitmap()
    }

    /** In graphics memory from Android 8, as it is only drawn: not kept twice (once to draw from, once drawn). */
    private fun shown(bitmap: Bitmap): Bitmap {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return bitmap
        val hardware = runCatching { bitmap.copy(Bitmap.Config.HARDWARE, false) }.getOrNull() ?: return bitmap
        bitmap.recycle()
        return hardware
    }

    /** The browser was left: its pictures leave memory (the disk copies stay for this run). */
    fun release() = synchronized(this) {
        memory?.clear()
        memory = null
    }

    /** At Flatdroid's start: pictures from an earlier run are dropped (with whatever else is in the catalog's cache folder). */
    fun clearAtStart(context: Context) = synchronized(this) {
        if (memory == null) dir(context).parentFile?.deleteRecursively()
    }

    /** Drops every saved picture, in memory and on disk. */
    fun clear(context: Context) = synchronized(this) {
        allowedOnMobileData.clear()
        memory?.clear()
        disk(context.applicationContext).clear()
    }

    private fun download(url: String): ByteArray? = try {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("User-Agent", "Flatdroid")
            // Only https all the way: a redirect to another scheme isn't followed by HttpURLConnection anyway.
            if (connection.responseCode != 200) throw IOException("Answered ${connection.responseCode}")
            if (connection.url.protocol != "https") throw IOException("Not https")
            connection.inputStream.use { it.readBytesUpTo(MAX_BYTES.toLong()) }
        } finally {
            connection.disconnect()
        }
    } catch (_: IOException) {
        null
    }
}
