package com.garathon.flatdroid.viewer.clipboard

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import com.garathon.flatdroid.util.PipeOutputStream
import java.io.FileInputStream
import java.io.InputStream

/**
 * Makes PNG from an image of Android's clipboard, for an app that asks for PNG. Runs in an
 * isolated process of its own (no permissions, none of Flatdroid's files, a user of its own): an
 * image from another app goes through Android's decoders there, never in Flatdroid's process. It
 * gets the image and the app's end of the paste as descriptors, and nothing else. Bound for one
 * conversion at a time; Android ends the process once Flatdroid lets go of it ([ClipboardImages]).
 */
class ImageConverterService : Service() {
    override fun onBind(intent: Intent): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != CONVERT) return super.onTransact(code, data, reply, flags)
            // Not exported, so only Flatdroid can bind it; checked here too.
            if (getCallingUid() != applicationInfo.uid) return false
            val input = data.readFileDescriptor()
            val offset = data.readLong()
            val length = data.readLong()
            val output = data.readFileDescriptor()
            val done = try {
                convert(input, offset, length, output)
            } catch (_: Exception) {
                false
            } catch (_: OutOfMemoryError) {
                false
            } finally {
                runCatching { input?.close() }
                runCatching { output?.close() }
            }
            reply?.writeInt(if (done) 1 else 0)
            return true
        }
    }

    /** Reads the image from [input] ([length] bytes from [offset], or to its end), writes PNG to [output]. */
    private fun convert(input: ParcelFileDescriptor?, offset: Long, length: Long, output: ParcelFileDescriptor?): Boolean {
        if (input == null || output == null) return false
        val stream = FileInputStream(input.fileDescriptor)
        if (offset > 0 && !skip(stream, offset)) return false
        val limit = if (length >= 0) minOf(length, ImageTypes.MAX_BYTES.toLong()).toInt() else ImageTypes.MAX_BYTES
        val bytes = readUpTo(stream, limit + 1) ?: return false
        if (bytes.size > ImageTypes.MAX_BYTES) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth.toLong() * bounds.outHeight > MAX_PIXELS) return false
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
        try {
            // Not closed here: the descriptor is closed by the caller. Its pipe may be non-blocking.
            val out = PipeOutputStream(output.fileDescriptor)
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return false
            out.flush()
        } finally {
            bitmap.recycle()
        }
        return true
    }

    private fun skip(stream: InputStream, count: Long): Boolean {
        var left = count
        while (left > 0) {
            val skipped = stream.skip(left)
            if (skipped > 0) left -= skipped
            else if (stream.read() < 0) return false
            else left--
        }
        return true
    }

    /** At most [limit] bytes of [stream], or null if it fails. */
    private fun readUpTo(stream: InputStream, limit: Int): ByteArray? {
        var buffer = ByteArray(minOf(limit, 1 shl 20))
        var size = 0
        while (size < limit) {
            if (size == buffer.size) buffer = buffer.copyOf(minOf(limit, buffer.size * 2))
            val got = stream.read(buffer, size, buffer.size - size)
            if (got < 0) break
            size += got
        }
        return buffer.copyOf(size)
    }

    companion object {
        const val CONVERT = IBinder.FIRST_CALL_TRANSACTION

        /** At most 16 million pixels (64 MB as decoded): a 12 MP photo fits. */
        const val MAX_PIXELS = 16L shl 20
    }
}
