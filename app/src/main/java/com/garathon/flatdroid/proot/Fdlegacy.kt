package com.garathon.flatdroid.proot

/**
 * `epoll_wait`, `poll` and `select` made with the calls Android allows apps (`native/fdshm/fdlegacy.c`,
 * shipped as [LIBRARY] for x86_64 only). From Android 8 the app filter traps x86_64's older calls
 * with `SIGSYS`, and proot restarts each as its newer form: a hundred times the cost, in calls an
 * event loop makes on every turn. Also `epoll_create`, `inotify_init`, `alarm`, `pause`, `creat`
 * and `mknod`, which proot answers with `ENOSYS` (Java 8's selector and file watcher fail on the
 * first two). arm64 never had these calls. Preloaded into an app's processes
 * ([AppPreload]) only where [needed].
 */
object Fdlegacy {
    const val LIBRARY = "libfdlegacy.so"

    /** Where [LIBRARY] is bound in an app's root. */
    const val APP_PATH = "/.flatdroid/fdlegacy.so"

    /** The first Android version with an app filter (8.0, API 26). */
    private const val FIRST_FILTERED_SDK = 26

    /** Whether apps of [arch] (Flathub's name: `x86_64`, `aarch64`) on Android [sdk] get the trap. */
    fun needed(arch: String, sdk: Int): Boolean = arch == "x86_64" && sdk >= FIRST_FILTERED_SDK
}
