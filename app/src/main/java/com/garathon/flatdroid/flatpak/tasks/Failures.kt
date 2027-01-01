package com.garathon.flatdroid.flatpak.tasks

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/** Something that failed, as the bottom bar shows it until the user closes it ([Failures]). */
sealed interface Failure {
    val id: Long
    /** What was logged up to the failure: the task's or the app's output. */
    val log: List<String>

    /** A Flatpak task that ended with [error] (or was cancelled). */
    data class Task(override val id: Long, val task: FlatpakTask, val error: String, override val log: List<String>) : Failure

    /** An app session that ended with an error or couldn't start: [message] says how. */
    data class Session(override val id: Long, val message: String, override val log: List<String>) : Failure
}

/**
 * Failures the user hasn't seen to yet, oldest first. None goes by itself: the bottom bar shows
 * them one at a time when it has nothing else to show, the waiting tasks' list shows them all, and
 * each stays until closed, or until the user starts something of their own once the queue is done
 * ([userActed]). What Flatdroid starts by itself (the queue's next task, file baselines, a repair)
 * leaves them.
 */
object Failures {
    /** The most kept: the oldest go first (each keeps its log). */
    const val MAX = 10

    private val _list = MutableStateFlow<List<Failure>>(emptyList())
    val list: StateFlow<List<Failure>> = _list.asStateFlow()
    private val ids = AtomicLong()

    internal fun taskFailed(task: FlatpakTask, error: String, log: List<String>) =
        _list.update { held(it, Failure.Task(ids.incrementAndGet(), task, error, log)) }

    fun sessionFailed(message: String, log: List<String>) =
        _list.update { held(it, Failure.Session(ids.incrementAndGet(), message, log)) }

    /** The user closed [failure]. */
    fun dismiss(failure: Failure) = _list.update { list -> list.filterNot { it.id == failure.id } }

    /**
     * The user started a task or an app: what failed before counts as seen, unless tasks still run
     * or wait ([tasksLeft]): the failures of a queue stay with it until it is all done.
     */
    fun userActed(tasksLeft: Boolean = false) {
        if (!tasksLeft) _list.update { emptyList() }
    }

    /** [list] with [failure] added last, the oldest dropped past [MAX]. */
    internal fun held(list: List<Failure>, failure: Failure): List<Failure> = (list + failure).takeLast(MAX)
}
