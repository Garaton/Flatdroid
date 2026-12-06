package com.garathon.flatdroid.launcher

import java.io.File

/**
 * Browsers built on Gecko (Firefox's engine, in its forks and mail clients too), found by the
 * engine's library in the app's files. Their own sandboxed processes fail here: without
 * [WITHOUT_SANDBOX] every tab crashes, and videos don't play without the media processes' variables.
 */
object Gecko {
    /** The engine's library. */
    const val LIBRARY = "libxul.so"

    /** The variables that start the content, media and utility processes without the browser's sandbox. */
    val WITHOUT_SANDBOX = mapOf(
        "MOZ_DISABLE_CONTENT_SANDBOX" to "1",
        "MOZ_DISABLE_RDD_SANDBOX" to "1",
        "MOZ_DISABLE_UTILITY_SANDBOX" to "1",
    )

    /**
     * Whether the app's files ([appFiles], its /app) hold the engine: at their top, in `lib`, or
     * one folder below either (`lib/<browser>`, `<browser>`), where browsers keep it.
     */
    fun isGecko(appFiles: File): Boolean {
        val lib = File(appFiles, "lib")
        if (File(appFiles, LIBRARY).isFile || File(lib, LIBRARY).isFile) return true
        return listOf(appFiles, lib).any { dir ->
            dir.listFiles { f -> f.isDirectory }?.any { File(it, LIBRARY).isFile } == true
        }
    }
}
