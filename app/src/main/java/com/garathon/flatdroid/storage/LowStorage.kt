package com.garathon.flatdroid.storage

/**
 * When Android clears apps' caches by itself to free storage. Its "low" level is a share of the
 * partition (`sys_storage_threshold_percentage`), capped at a size
 * (`sys_storage_threshold_max_bytes`). From Android 8, below 1.5 times that level it deletes
 * caches until 2 times it is free. Android 7 starts below 3/4 of it and frees to 1.5 times it, with
 * a larger default share (verify).
 */
object LowStorage {
    const val PERCENT_KEY = "sys_storage_threshold_percentage"
    const val MAX_BYTES_KEY = "sys_storage_threshold_max_bytes"
    const val DEFAULT_MAX_BYTES = 500L shl 20
    private const val ANDROID_8 = 26

    fun defaultPercent(sdk: Int): Int = if (sdk >= ANDROID_8) 5 else 10

    /** Android's low level for a partition of [totalBytes]. */
    fun lowBytes(totalBytes: Long, percent: Int, maxBytes: Long): Long = minOf(totalBytes * percent / 100, maxBytes)

    /** The free space Android clears caches up to: with less free, an app's cache may be gone at its next launch. */
    fun clearsUpTo(lowBytes: Long, sdk: Int): Long = if (sdk >= ANDROID_8) lowBytes * 2 else lowBytes * 3 / 2
}
