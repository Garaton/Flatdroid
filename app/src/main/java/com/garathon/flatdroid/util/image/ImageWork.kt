package com.garathon.flatdroid.util.image

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Where pictures are read, downloaded and decoded, and how two loads of one picture wait for each other. */
object ImageWork {
    /** Reading and decoding: as many at once as the isolated helper takes ([IsolatedImages.MAX_CALLS]). */
    @OptIn(ExperimentalCoroutinesApi::class)
    val decode = Dispatchers.IO.limitedParallelism(IsolatedImages.MAX_CALLS)

    /** Downloads, apart from decoding so a slow network doesn't hold up icons. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val download = Dispatchers.IO.limitedParallelism(4)

    /** A lock per key being loaded, with how many loads use it; gone with the last. */
    private val locks = HashMap<String, Pair<Mutex, Int>>()

    /**
     * [block] alone for [key]: a second load of the same picture (a screenshot's thumbnail in its
     * row and in full view) waits and then finds it cached, instead of fetching it again.
     */
    suspend fun <T> once(key: String, block: suspend () -> T): T {
        val mutex = synchronized(locks) {
            val (mutex, users) = locks[key] ?: (Mutex() to 0)
            locks[key] = mutex to users + 1
            mutex
        }
        try {
            return mutex.withLock { block() }
        } finally {
            synchronized(locks) {
                val (held, users) = locks.getValue(key)
                if (users == 1) locks.remove(key) else locks[key] = held to users - 1
            }
        }
    }
}
