package com.garathon.flatdroid.util.image

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import androidx.core.graphics.createBitmap
import com.garathon.flatdroid.util.debug.DebugLog
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Flatdroid's side of [ImageService]: binds it when a picture needs it, keeps it for [IDLE_MS]
 * after the last one, or not at all once the screen that needed it is left ([release]) (Android
 * then ends its process), and ends it at once when a call takes too long. Pictures go there and
 * back through pipes: the helper sees nothing else. Calls block, so they are made off the main
 * thread (where the connection arrives); there they get null.
 */
object IsolatedImages {
    /** Calls at once, which the helper decodes on as many threads. */
    const val MAX_CALLS = 4

    private const val START_TIMEOUT_MS = 10_000L
    /** A screenshot takes well under a second on a slow phone (verify); past this the helper is ended. */
    private const val DECODE_TIMEOUT_MS = 20_000L
    /** A 12 MP photo takes seconds on a slow phone (verify). */
    private const val CONVERT_TIMEOUT_MS = 60_000L
    /** Long enough for the next pictures of a list being scrolled; a new start costs tens of milliseconds (verify on a slow phone). */
    private const val IDLE_MS = 15_000L

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val slots = Semaphore(MAX_CALLS)
    // The application's context only, which lives as long as the process.
    @SuppressLint("StaticFieldLeak")
    private var binding: Binding? = null
    private var calls = 0
    /** [release] came while calls were running: the helper ends with the last of them. */
    private var releaseWhenDone = false

    private class Binding(val context: Context) : ServiceConnection {
        val ready = CountDownLatch(1)
        val asked = SystemClock.elapsedRealtime()
        @Volatile var binder: IBinder? = null
        @Volatile var ended = false

        override fun onServiceConnected(name: ComponentName?, service: IBinder) {
            DebugLog.i { "Images: helper started in ${SystemClock.elapsedRealtime() - asked} ms" }
            binder = service
            ready.countDown()
        }

        // Its process ended: the next call starts another.
        override fun onServiceDisconnected(name: ComponentName?) = end(this)

        override fun onBindingDied(name: ComponentName?) = end(this)

        override fun onNullBinding(name: ComponentName?) = end(this)
    }

    /** Lets go of [binding], which ends the helper's process and with it any call still on it. */
    private fun end(binding: Binding) = synchronized(lock) {
        if (binding.ended) return@synchronized
        binding.ended = true
        binding.binder = null
        binding.ready.countDown()
        runCatching { binding.context.unbindService(binding) }
        if (this.binding === binding) this.binding = null
    }

    private val idle = Runnable { synchronized(lock) { if (calls == 0) binding?.let(::end) } }

    /**
     * Nothing will need the helper soon (the browser was left): it ends now instead of after
     * [IDLE_MS], or with the last call still running. A call after this starts it again.
     */
    fun release() = synchronized(lock) {
        main.removeCallbacks(idle)
        if (calls == 0) binding?.let(::end) else releaseWhenDone = true
    }

    /** [block] with the helper, ended if it takes longer than [timeoutMs]; null when the helper can't be reached. */
    private fun <T> call(context: Context, timeoutMs: Long, block: (IBinder) -> T?): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            DebugLog.w("Images: a decode was asked on the main thread")
            return null
        }
        slots.acquire()
        try {
            val current = synchronized(lock) {
                main.removeCallbacks(idle)
                // Asked for again: kept as usual.
                releaseWhenDone = false
                calls++
                binding?.takeUnless { it.ended } ?: Binding(context.applicationContext).also { new ->
                    binding = new
                    val intent = Intent(new.context, ImageService::class.java)
                    if (!runCatching { new.context.bindService(intent, new, Context.BIND_AUTO_CREATE) }.getOrDefault(false)) end(new)
                }
            }
            if (!current.ready.await(START_TIMEOUT_MS, TimeUnit.MILLISECONDS)) end(current)
            val binder = current.binder ?: return null
            val stop = Runnable { end(current) }
            main.postDelayed(stop, timeoutMs)
            try {
                return block(binder)
            } finally {
                main.removeCallbacks(stop)
            }
        } finally {
            synchronized(lock) {
                if (--calls == 0) {
                    if (releaseWhenDone) binding?.let(::end) else main.postDelayed(idle, IDLE_MS)
                    releaseWhenDone = false
                }
            }
            slots.release()
        }
    }

    /**
     * [bytes] (a PNG, JPEG, WebP or GIF; an SVG when [svg], rendered on a square of the smaller
     * side) decoded no larger than [maxWidth] by [maxHeight]; null if it can't be.
     */
    fun decode(context: Context, bytes: ByteArray, svg: Boolean, maxWidth: Int, maxHeight: Int): Bitmap? = try {
        call(context, DECODE_TIMEOUT_MS) { binder -> decode(binder, bytes, svg, maxWidth, maxHeight) }
    } catch (_: IOException) {
        null
    }

    private fun decode(binder: IBinder, bytes: ByteArray, svg: Boolean, maxWidth: Int, maxHeight: Int): Bitmap? {
        val input = ParcelFileDescriptor.createPipe()
        val output = ParcelFileDescriptor.createPipe()
        try {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            val accepted = try {
                data.writeFileDescriptor(input[0].fileDescriptor)
                data.writeFileDescriptor(output[1].fileDescriptor)
                data.writeInt(if (svg) ImageService.SVG else ImageService.RASTER)
                data.writeInt(maxWidth)
                data.writeInt(maxHeight)
                data.writeInt(bytes.size)
                binder.transact(ImageService.DECODE, data, reply, 0) && reply.readInt() == 1
            } catch (_: RemoteException) {
                false
            } finally {
                data.recycle()
                reply.recycle()
            }
            // The helper's ends are then the only ones: its close (or its end) is seen here as the end of the pipe.
            input[0].close()
            output[1].close()
            if (!accepted) return null
            ParcelFileDescriptor.AutoCloseOutputStream(input[1]).use { it.write(bytes) }
            DataInputStream(BufferedInputStream(ParcelFileDescriptor.AutoCloseInputStream(output[0]), 64 * 1024)).use { stream ->
                if (stream.readInt() != ImageService.MAGIC) return null
                val width = stream.readInt()
                val height = stream.readInt()
                if (width <= 0 || height <= 0 || width > maxWidth || height > maxHeight || width.toLong() * height > ImageDecode.MAX_PIXELS) return null
                val pixels = ByteArray(width * height * 4)
                stream.readFully(pixels)
                return createBitmap(width, height).apply { copyPixelsFromBuffer(ByteBuffer.wrap(pixels)) }
            }
        } catch (_: java.io.EOFException) {
            return null
        } finally {
            (input + output).forEach { runCatching { it.close() } }
        }
    }

    /**
     * Clipboard images: the image in [input] ([length] bytes from [offset], or to its end when
     * negative) as PNG into [output]; false if it couldn't be made.
     */
    fun convert(context: Context, input: FileDescriptor, offset: Long, length: Long, output: FileDescriptor): Boolean =
        call(context, CONVERT_TIMEOUT_MS) { binder ->
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeFileDescriptor(input)
                data.writeLong(offset)
                data.writeLong(length)
                data.writeFileDescriptor(output)
                binder.transact(ImageService.CONVERT, data, reply, 0) && reply.readInt() == 1
            } catch (_: RemoteException) {
                false
            } finally {
                data.recycle()
                reply.recycle()
            }
        } ?: false
}
