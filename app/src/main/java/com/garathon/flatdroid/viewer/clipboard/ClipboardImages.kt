package com.garathon.flatdroid.viewer.clipboard

import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.RemoteException
import android.os.SystemClock
import com.garathon.flatdroid.util.PipeOutputStream
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.viewer.protocol.ImageClipboard
import java.io.File
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.OutputStream
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Images on the clipboard, both ways, for [com.garathon.flatdroid.viewer.protocol.WaylandClient]:
 * - **An app's copy** is written to a new file in the cache ([newCopy]), checked by its first bytes
 *   to be the type it was read in ([copied]), and goes on Android's clipboard through
 *   [ClipboardImageProvider]. Only the latest is kept. Flatdroid never decodes an app's image.
 * - **Android's image** is read only when an app pastes ([paste]), from its clip's address
 *   ([current]). Passed on unchanged when its first bytes are the type the app asks for. An app
 *   asking for PNG of another type gets one made by [ImageConverterService] in an isolated process:
 *   Flatdroid's own process never decodes it. Never one of Flatdroid's other addresses (an app's
 *   home, say), even if another app put one on the clipboard.
 */
class ClipboardImages(
    context: Context,
    /** The address of the image on Android's clipboard, or null for none. On a paste's thread. */
    private val current: () -> Uri?,
    /** An app's copy is kept at this address, for Android's clipboard; null: too large to keep. On the reading thread. */
    private val onCopied: (Uri?) -> Unit,
) : ImageClipboard {
    private val context = context.applicationContext
    private val dir = ClipboardImageProvider.dir(context)
    private val main = Handler(Looper.getMainLooper())
    private val random = SecureRandom()
    /** One conversion at a time: each is a process. */
    private val converting = Any()

    override fun newCopy(): File {
        dir.mkdirs()
        return File(dir, ".part-${token()}")
    }

    override fun copied(file: File, type: String, complete: Boolean) {
        val extension = ImageTypes.extension(type)
        if (!complete || extension == null) {
            file.delete()
            if (!complete) onCopied(null)
            return
        }
        val head = ByteArray(ImageTypes.HEAD_BYTES)
        val got = try {
            file.inputStream().use { readFully(it, head) }
        } catch (_: IOException) {
            0
        }
        if (ImageTypes.sniff(head, got) != type) {
            file.delete()
            DebugLog.w { "Clipboard: an app's copied image isn't the $type it says" }
            return
        }
        val name = "${token()}.$extension"
        if (!file.renameTo(File(dir, name))) {
            file.delete()
            return
        }
        // Only the latest: an Android app still reading an older one keeps its open file.
        dir.listFiles()?.forEach { if (it.name != name) it.delete() }
        onCopied(ClipboardImageProvider.uri(name))
    }

    override fun paste(type: String, fd: FileDescriptor) {
        if (type !in ImageTypes.ALL) return
        val uri = current() ?: return
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return
        val authority = uri.authority ?: return
        if (authority.startsWith("${context.packageName}.") && authority != ClipboardImageProvider.AUTHORITY) return
        try {
            val found = open(uri)?.use { asset ->
                if (asset.declaredLength > ImageTypes.MAX_BYTES) return
                asset.createInputStream().use { input ->
                    val head = ByteArray(ImageTypes.HEAD_BYTES)
                    val got = readFully(input, head)
                    val found = ImageTypes.sniff(head, got)
                    if (found == type) {
                        // Not closed here: the caller closes the descriptor.
                        val out = PipeOutputStream(fd)
                        out.write(head, 0, got)
                        copy(input, out, ImageTypes.MAX_BYTES - got)
                        return
                    }
                    found ?: "another type"
                }
            } ?: return
            if (type != ImageTypes.PNG) return
            val start = SystemClock.uptimeMillis()
            val made = open(uri)?.use { convert(it, fd) } == true
            DebugLog.i { "Clipboard: PNG from $found ${if (made) "made" else "not made"} in ${SystemClock.uptimeMillis() - start} ms" }
        } catch (e: IOException) {
            // The app stopped reading, or the image's app stopped giving it.
            DebugLog.w { "Clipboard: Android's image: $e" }
        }
    }

    /**
     * Android's image at [uri], or null if Android won't open it: its app deleted it, or Android
     * took back Flatdroid's leave to read it. Android gives that leave at the first read of a clip
     * and takes it back at a force stop or an update; reading the same clip again doesn't give it
     * back, only a new copy does. The app's paste then gets nothing.
     */
    private fun open(uri: Uri): AssetFileDescriptor? = try {
        context.contentResolver.openAssetFileDescriptor(uri, "r")
    } catch (e: Exception) {
        if (e !is SecurityException && e !is FileNotFoundException) throw e
        DebugLog.w { "Clipboard: Android's image: $e" }
        null
    }

    /** [asset] as PNG into [fd], by [ImageConverterService]; false if it couldn't be made. */
    private fun convert(asset: AssetFileDescriptor, fd: FileDescriptor): Boolean = synchronized(converting) {
        val bound = LinkedBlockingQueue<IBinder>(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder) {
                bound.offer(service)
            }

            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        // Letting go ends the converter's process: also when a conversion takes too long.
        val released = AtomicBoolean()
        val release = Runnable { if (released.compareAndSet(false, true)) runCatching { context.unbindService(connection) } }
        try {
            if (!context.bindService(Intent(context, ImageConverterService::class.java), connection, Context.BIND_AUTO_CREATE)) return false
            main.postDelayed(release, CONVERT_TIMEOUT_MS)
            val binder = bound.poll(START_TIMEOUT_MS, TimeUnit.MILLISECONDS) ?: return false
            DebugLog.i("Clipboard: image converter started")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeFileDescriptor(asset.fileDescriptor)
                data.writeLong(asset.startOffset)
                data.writeLong(asset.declaredLength)
                data.writeFileDescriptor(fd)
                binder.transact(ImageConverterService.CONVERT, data, reply, 0) && reply.readInt() == 1
            } catch (_: RemoteException) {
                false
            } finally {
                data.recycle()
                reply.recycle()
            }
        } finally {
            main.removeCallbacks(release)
            release.run()
        }
    }

    private fun token() = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val START_TIMEOUT_MS = 10_000L
        /** A 12 MP photo takes seconds on a slow phone (verify); past this the converter is ended. */
        const val CONVERT_TIMEOUT_MS = 60_000L

        /** Fills [buffer] from [input] as far as it goes; the bytes read. */
        fun readFully(input: InputStream, buffer: ByteArray): Int {
            var size = 0
            while (size < buffer.size) {
                val got = input.read(buffer, size, buffer.size - size)
                if (got < 0) break
                size += got
            }
            return size
        }

        /** Copies at most [limit] bytes of [input] to [out]. */
        fun copy(input: InputStream, out: OutputStream, limit: Int) {
            val chunk = ByteArray(64 * 1024)
            var left = limit
            while (left > 0) {
                val got = input.read(chunk, 0, minOf(chunk.size, left))
                if (got < 0) break
                out.write(chunk, 0, got)
                left -= got
            }
        }
    }
}
