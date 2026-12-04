package com.garathon.flatdroid.util.image

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import com.garathon.flatdroid.util.PipeOutputStream
import com.garathon.flatdroid.viewer.clipboard.ImageTypes
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Decodes pictures that don't come from Flatdroid: app icons, Flathub's screenshots, apps'
 * notification pictures, and images of Android's clipboard (made into PNG for an app that asks
 * for PNG). Runs in an isolated process of its own (no permissions, none of Flatdroid's files, a
 * user of its own), so Android's decoders never see them in Flatdroid's process. It gets the
 * picture and where to write the result as descriptors, and nothing else. Only Flatdroid binds it
 * ([IsolatedImages]); Android ends the process once Flatdroid lets go of it.
 */
class ImageService : Service() {
    /** Decodes run here, so a call returns at once and the result can fill a pipe Flatdroid reads meanwhile. */
    private val workers: ExecutorService by lazy { Executors.newFixedThreadPool(IsolatedImages.MAX_CALLS) }

    override fun onBind(intent: Intent): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != CONVERT && code != DECODE) return super.onTransact(code, data, reply, flags)
            // Not exported, so only Flatdroid can bind it; checked here too.
            if (getCallingUid() != applicationInfo.uid) return false
            if (code == DECODE) {
                val input = data.readFileDescriptor()
                val output = data.readFileDescriptor()
                val kind = data.readInt()
                val maxWidth = data.readInt()
                val maxHeight = data.readInt()
                val maxBytes = data.readInt()
                workers.execute {
                    try {
                        decode(input, output, kind, maxWidth, maxHeight, maxBytes)
                    } catch (_: Exception) {
                    } catch (_: OutOfMemoryError) {
                    } finally {
                        runCatching { input?.close() }
                        runCatching { output?.close() }
                    }
                }
                reply?.writeInt(1)
                return true
            }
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

    /**
     * Reads a picture from [input] (to its end, at most [maxBytes]) and writes it to [output] fitted
     * to [maxWidth] by [maxHeight]: [MAGIC], its width and height, then its pixels (premultiplied
     * ARGB_8888 rows). Nothing is written when it can't be decoded.
     */
    private fun decode(input: ParcelFileDescriptor?, output: ParcelFileDescriptor?, kind: Int, maxWidth: Int, maxHeight: Int, maxBytes: Int) {
        if (input == null || output == null) return
        val limit = minOf(maxBytes, MAX_DECODE_BYTES)
        val bytes = readUpTo(FileInputStream(input.fileDescriptor), limit + 1)
        if (bytes == null || bytes.size > limit) return
        val bitmap = (if (kind == SVG) ImageDecode.svg(bytes, minOf(maxWidth, maxHeight)) else ImageDecode.raster(bytes, maxWidth, maxHeight)) ?: return
        try {
            val pixels = ByteBuffer.allocate(bitmap.byteCount)
            bitmap.copyPixelsToBuffer(pixels)
            val out = DataOutputStream(PipeOutputStream(output.fileDescriptor))
            out.writeInt(MAGIC)
            out.writeInt(bitmap.width)
            out.writeInt(bitmap.height)
            out.write(pixels.array(), 0, pixels.position())
            out.flush()
        } finally {
            bitmap.recycle()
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
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth.toLong() * bounds.outHeight > ImageDecode.MAX_PIXELS) return false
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
        /** Clipboard images: PNG made from another type. */
        const val CONVERT = IBinder.FIRST_CALL_TRANSACTION

        /** A picture decoded to pixels. */
        const val DECODE = IBinder.FIRST_CALL_TRANSACTION + 1

        /** [DECODE]'s kinds. */
        const val RASTER = 0
        const val SVG = 1

        /** The start of a decoded picture on its pipe. */
        const val MAGIC = 0x46444958

        /** The most [DECODE] reads, whatever the caller asks. */
        const val MAX_DECODE_BYTES = 16 shl 20
    }
}
