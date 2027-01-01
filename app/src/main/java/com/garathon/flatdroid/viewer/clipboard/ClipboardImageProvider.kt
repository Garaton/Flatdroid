package com.garathon.flatdroid.viewer.clipboard

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * The image an app copied last, for Android's clipboard: one file in the cache ([dir]), read-only,
 * named by a random token that only the clip's address carries. Not exported: Android apps read it
 * through the clipboard's grant. An older address finds nothing, as only the latest file is kept.
 * The file is checked to be an image of its type before it gets an address ([ClipboardImages]).
 */
class ClipboardImageProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read-only")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val file = file(uri)
        val columns = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }?.toTypedArray()
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) "image.${file.extension}" else file.length() })
        }
    }

    override fun getType(uri: Uri): String? = name(uri)?.let { ImageTypes.ofExtension(it.substringAfter('.')) }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    /** The file [uri] names, if it is still there. */
    private fun file(uri: Uri): File {
        val name = name(uri) ?: throw FileNotFoundException(uri.toString())
        return File(dir(context ?: throw FileNotFoundException()), name).takeIf { it.isFile } ?: throw FileNotFoundException(uri.toString())
    }

    companion object {
        const val AUTHORITY = "com.garathon.flatdroid.clipboard"
        /** A token and one of [ImageTypes]' extensions: nothing else is ever served from [dir]. */
        private val NAME = Regex("[0-9a-f]{32}\\.(png|jpg|webp|gif)")

        fun dir(context: Context) = File(context.cacheDir, "clipboard")

        fun uri(name: String): Uri = Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(name).build()

        /** The file name [uri] carries, if it is one this provider serves. */
        fun name(uri: Uri): String? = uri.pathSegments.singleOrNull()?.takeIf { uri.authority == AUTHORITY && NAME.matches(it) }
    }
}
