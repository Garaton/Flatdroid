package com.garathon.flatdroid.session

import android.os.ParcelFileDescriptor
import com.garathon.flatdroid.launcher.theme.GResource
import com.garathon.flatdroid.launcher.theme.GtkTheme
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.util.io.Confined
import java.io.File

/**
 * Writes [GtkTheme] for one session to [dir], a data folder of the app's. GTK's library is the first
 * one in [trees] (the app's files, then the runtime's), as the app loads it, and lies in [rootfs].
 */
class GtkThemeFiles(private val dir: File, private val trees: List<File>, private val triplet: String, private val rootfs: File) {

    /** The theme's name once its files are there, for [accent] or GTK's blue; null without GTK 3, or when its theme can't be read. */
    fun write(accent: Int?): String? {
        val name = GtkTheme.name(accent)
        val paths = listOf(GtkTheme.lightPath(name) to false, GtkTheme.darkPath(name) to true)
        if (paths.all { (path, _) -> File(dir, path).isFile }) return name
        return runCatching {
            val gtk = resources(GtkTheme.LIBRARY) ?: return null
            val handy = resources(GtkTheme.HANDY_LIBRARY)
            val sheets = GtkTheme.gtk4Files(name).toList() +
                paths.map { (path, dark) -> path to (GtkTheme.stylesheet(gtk, handy, accent, dark) ?: return null) }
            // The app can change this folder while it runs.
            name.takeIf { sheets.all { (path, text) -> Confined.writeNew(dir, path, text.toByteArray()) } }
        }.onFailure { DebugLog.w { "GTK theme: $it" } }.getOrNull()
    }

    private fun resources(library: String): GResource? {
        val file = trees.flatMap { listOf(File(it, "lib/$library"), File(it, "lib/$triplet/$library")) }
            .firstNotNullOfOrNull { found -> Confined.resolve(found, rootfs)?.takeIf { it.isFile } } ?: return null
        val fd = Confined.openRegular(file) ?: return null
        return ParcelFileDescriptor.AutoCloseInputStream(fd).use { GResource.of(it.channel) }
    }
}
