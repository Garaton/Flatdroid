package com.garathon.flatdroid.ui.home

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.garathon.flatdroid.R
import com.garathon.flatdroid.flatpak.InstalledApp
import com.garathon.flatdroid.flatpak.catalog.Catalog
import com.garathon.flatdroid.ui.common.rememberCachedImage
import com.garathon.flatdroid.util.image.BitmapMemoryCache
import com.garathon.flatdroid.util.image.ImageDecode
import com.garathon.flatdroid.util.image.ImageDiskCache
import com.garathon.flatdroid.util.image.ImageWork
import com.garathon.flatdroid.util.image.IsolatedImages
import com.garathon.flatdroid.util.io.readBytesUpTo
import java.io.File
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import com.garathon.flatdroid.ui.theme.motion

/** Decoded icons: at most 1/16 of the app's heap, and 16 MB, apart from screenshots. */
private val memory = BitmapMemoryCache(minOf(Runtime.getRuntime().maxMemory() / 16, 16L * 1024 * 1024).toInt())

/** Icons shown before in this process: one that comes back (scrolled out of a list and in again) doesn't fade in again. */
private val shownBefore = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

/** Drops the decoded icons of the files under [dir] (the browser's, once it is left); Home's stay. */
fun forgetIcons(dir: File) {
    val prefix = dir.path.trimEnd('/') + "/"
    memory.forget(prefix)
    shownBefore.removeAll { it.startsWith(prefix) }
}

/**
 * The app's icon; nothing until it is ready, and nothing when it can't be drawn. An app without
 * one (a program naming an icon no installed theme has) gets a plain [placeholder] where asked. [decodePx]:
 * decoded no larger than that (the shown size, in pixels) rather than up to [ICON_DECODE_PX], so a
 * long list keeps more icons in memory.
 */
@Composable
fun AppIcon(file: File?, modifier: Modifier = Modifier, decodePx: Int? = null, placeholder: Boolean = false) {
    if (file == null && placeholder) {
        Box(modifier.clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Apps, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxSize(0.6f))
        }
        return
    }
    val context = LocalContext.current.applicationContext
    val px = decodePx ?: ICON_DECODE_PX
    // By path: an app update deploys to a new directory, so its new icon has a new path.
    val bitmap by rememberCachedImage(file?.let { memoryKey(it, px) }, memory) { file?.let { load(context, it, px)?.asImageBitmap() } }
    val image = bitmap
    // An icon that wasn't ready fades in the first time it is shown; one in memory, or shown before, is there at once.
    // (A null path can't be looked up in the concurrent set: it throws.)
    val alpha = remember(file) { Animatable(if (image != null || (file != null && file.path in shownBefore)) 1f else 0f) }
    val fade = motion(tween<Float>(FADE_MILLIS))
    LaunchedEffect(image) {
        if (image != null) {
            file?.let { shownBefore += it.path }
            alpha.animateTo(1f, fade)
        }
    }
    if (image != null) Image(image, contentDescription = null, modifier = modifier.alpha(alpha.value).clip(RoundedCornerShape(8.dp))) else Box(modifier)
}

private fun memoryKey(file: File, px: Int) = "${file.path}@$px"

/**
 * Decodes the icons in [files] at [px] into memory ahead of their rows ([AppIcon] then shows them
 * at once, without a fade), as many at once as the helper takes. Stops when cancelled.
 */
suspend fun preloadIcons(context: Context, files: List<File>, px: Int) = coroutineScope {
    val app = context.applicationContext
    for (file in files) {
        val key = memoryKey(file, px)
        if (memory[key] != null) continue
        launch(ImageWork.decode) {
            runCatching { ImageWork.once(key) { memory[key] ?: load(app, file, px)?.asImageBitmap()?.also { memory.put(key, it) } } }
        }
    }
}

/**
 * Decodes, at Home's size, the icons of apps that come into [apps] after its first list (installed
 * or updated while the browser shows), so Home shows them at once instead of decoding them as its
 * rows appear. Home decodes the first list's itself, as its rows show.
 */
@Composable
fun PreloadNewIcons(apps: List<InstalledApp>?) {
    val context = LocalContext.current.applicationContext
    // The first list's icons, by path (an updated app's icon has a new one); null until it came.
    val first = remember { arrayOfNulls<Set<String>>(1) }
    LaunchedEffect(apps) {
        val icons = apps?.mapNotNull { it.icon } ?: return@LaunchedEffect
        val shown = first[0] ?: return@LaunchedEffect run { first[0] = icons.mapTo(HashSet()) { it.path } }
        preloadIcons(context, icons.filter { it.path !in shown }, ICON_DECODE_PX)
    }
}

/**
 * The app's icon as a bitmap no larger than [px], outside Compose (a home-screen shortcut's, a
 * notification's); null when it can't be read. Not on the main thread.
 */
fun appIconBitmap(context: Context, file: File, px: Int): Bitmap? = try {
    load(context.applicationContext, file, px)
} catch (_: Exception) {
    null
}

/**
 * Decoded icons kept as Flatdroid's own PNG, by the app's file (path, time and size, so an updated
 * app's icon is a new one) and size: each app's file is decoded once, in the isolated helper, and
 * afterwards only Flatdroid's own PNG is read, in Flatdroid's process. Installed apps' icons and
 * the browser's are kept apart, so scrolling through Flathub's thousands doesn't push Home's out.
 */
private class IconDisks(context: Context) {
    val installed = ImageDiskCache(File(context.cacheDir, "images/icons"), DISK_BYTES)
    val catalog = ImageDiskCache(File(context.cacheDir, "images/catalog-icons"), DISK_BYTES)
    /** The browser's icons are the files in Flatpak's catalog. */
    val catalogPrefix = Catalog.iconsDir(context).path.trimEnd('/') + "/"
}

@Volatile private var disks: IconDisks? = null

private fun disk(context: Context, file: File): ImageDiskCache {
    val all = disks ?: synchronized(IconDisks::class) { disks ?: IconDisks(context).also { disks = it } }
    return if (file.path.startsWith(all.catalogPrefix)) all.catalog else all.installed
}

/** From the icon cache when it is there, else decoded in the isolated helper and put there. */
private fun load(context: Context, file: File, px: Int): Bitmap? {
    val cache = disk(context, file)
    val key = "${file.path}|${file.lastModified()}|${file.length()}|$px"
    cache.get(key)?.let { cached ->
        cached.inputStream().use { it.readBytesUpTo(MAX_BYTES) }?.let { ImageDecode.raster(it, px, px) }?.let { return it }
    }
    val svg = file.name.endsWith(".svg")
    val bytes = file.inputStream().use { it.readBytesUpTo(if (svg) ImageDecode.MAX_SVG_BYTES.toLong() else MAX_BYTES) } ?: return null
    val bitmap = IsolatedImages.decode(context, bytes, svg, px, px) ?: return null
    cache.put(key) { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    return bitmap
}

private const val ICON_DECODE_PX = 192
/** An icon that wasn't ready fades in this fast once it is. */
private const val FADE_MILLIS = 200
/** An icon file larger than this isn't shown. */
private const val MAX_BYTES = 8L shl 20
/** Each: every icon of a few hundred apps at a few sizes, or about 2,000 of the browser's rows. */
private const val DISK_BYTES = 32L * 1024 * 1024

/** The line under an app's name: its ID, or an Alpine program's package. */
@Composable
fun appSubtitle(app: InstalledApp): String = app.alpinePackage?.let { stringResource(R.string.alpine_package_label, it) } ?: app.id

/**
 * An app in a top bar, as per-app settings and the browser show it: its icon, its name, and
 * [subtitle] under it ([appSubtitle], or the ID). [placeholder] as [AppIcon]'s.
 */
@Composable
fun AppTitle(icon: File?, name: String, subtitle: String, modifier: Modifier = Modifier, placeholder: Boolean = true) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        AppIcon(icon, Modifier.size(32.dp), placeholder = placeholder)
        Column(Modifier.padding(start = 12.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

