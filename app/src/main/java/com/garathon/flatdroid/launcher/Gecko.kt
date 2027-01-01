package com.garathon.flatdroid.launcher

import java.io.File

/**
 * Browsers built on Gecko (Firefox's engine, in its forks and mail clients too), found by the
 * engine's library in the app's files. Their own sandboxed processes fail here: without
 * [WITHOUT_SANDBOX] every tab crashes, and videos don't play without the media and plugin processes' variables.
 */
object Gecko {
    /** The engine's library. */
    const val LIBRARY = "libxul.so"

    /** The variables that start the content, media, utility and media plugin processes without the browser's sandbox. */
    val WITHOUT_SANDBOX = mapOf(
        "MOZ_DISABLE_CONTENT_SANDBOX" to "1",
        "MOZ_DISABLE_RDD_SANDBOX" to "1",
        "MOZ_DISABLE_UTILITY_SANDBOX" to "1",
        // The media plugin process (OpenH264, which decodes H.264 when the runtime has no FFmpeg):
        // it crashes as it starts its plugin otherwise.
        "MOZ_DISABLE_GMP_SANDBOX" to "1",
    )

    /**
     * Where Android refuses to reopen a memfd read-only ([MemfdReopen]), Gecko's main process makes
     * its shared memory without memfd, and so without seals, while its content processes still
     * require them and reject it as unsafe: every tab crashes. Without seals on either side they
     * agree. Only then: elsewhere the seals stop a process from reopening shared memory another
     * one has frozen read-only as writable.
     */
    val WITHOUT_SEALS = mapOf("MOZ_SHM_NO_SEALS" to "1")

    /**
     * Whether the app's files ([appFiles], its /app) hold the engine: at their top, in `lib`, or
     * one folder below either or `opt` (`lib/<browser>`, `<browser>`, `opt/<browser>` for a
     * browser's own build unpacked as it ships), where browsers keep it.
     */
    fun isGecko(appFiles: File): Boolean {
        val lib = File(appFiles, "lib")
        if (File(appFiles, LIBRARY).isFile || File(lib, LIBRARY).isFile) return true
        return listOf(appFiles, lib, File(appFiles, "opt")).any { dir ->
            dir.listFiles { f -> f.isDirectory }?.any { File(it, LIBRARY).isFile } == true
        }
    }
}
