package com.garathon.flatdroid.audio

/** 16-bit PCM arithmetic for the player and the microphone stream. */
object Pcm {
    private const val BYTES_PER_SAMPLE = 2

    /** Whole frames covering [ms] milliseconds of [channels]-channel audio at [rate]. */
    fun bytesFor(rate: Int, channels: Int, ms: Int): Int {
        val frames = (rate.toLong() * ms / 1000).toInt().coerceAtLeast(1)
        return frames * channels * BYTES_PER_SAMPLE
    }

    /** How long [bytes] of [channels]-channel audio at [rate] last, in nanoseconds. */
    fun nanosFor(rate: Int, channels: Int, bytes: Int): Long = bytes.toLong() / (channels * BYTES_PER_SAMPLE) * 1_000_000_000L / rate

    /** Whether the first [length] bytes of [buffer] are all zero (digital silence). */
    fun isSilent(buffer: ByteArray, length: Int): Boolean {
        for (i in 0 until length) if (buffer[i].toInt() != 0) return false
        return true
    }

    /**
     * [isSilent] from every [stride]th byte pair (a 16-bit sample) only: for noticing sound starting
     * while nothing plays, which can't stay zero at every sample looked at for long. A quiet start
     * may be noticed a read later. Not for deciding sound has stopped.
     */
    fun looksSilent(buffer: ByteArray, length: Int, stride: Int = LOOK_STRIDE): Boolean {
        var i = 0
        while (i + 1 < length) {
            if (buffer[i].toInt() != 0 || buffer[i + 1].toInt() != 0) return false
            i += stride * BYTES_PER_SAMPLE
        }
        return true
    }

    /** Samples [looksSilent] steps over: one in 16 (every 8th frame of stereo). */
    const val LOOK_STRIDE = 16
}
