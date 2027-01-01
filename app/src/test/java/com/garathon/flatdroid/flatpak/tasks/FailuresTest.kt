package com.garathon.flatdroid.flatpak.tasks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FailuresTest {
    @Before
    fun clear() = Failures.userActed()

    @Test
    fun failuresWaitOldestFirstUntilClosed() {
        Failures.taskFailed(FlatpakTask.UpdateAll, "Error: While pulling", listOf("$ flatpak update"))
        Failures.sessionFailed("org.xfce.mousepad crashed (SIGABRT).", listOf("terminate called"))
        val (update, session) = Failures.list.value
        assertEquals(FlatpakTask.UpdateAll, (update as Failure.Task).task)
        assertEquals(listOf("terminate called"), session.log)
        Failures.dismiss(update)
        assertEquals(listOf(session), Failures.list.value)
    }

    @Test
    fun theUsersOwnTaskOrLaunchOnceTheQueueIsDoneCountsAsSeeingThem() {
        Failures.taskFailed(FlatpakTask.UpdateAll, "Error", emptyList())
        // Tasks still run or wait: the queue's failures stay with it until it is all done.
        Failures.userActed(tasksLeft = true)
        assertEquals(1, Failures.list.value.size)
        Failures.userActed()
        assertTrue(Failures.list.value.isEmpty())
    }

    @Test
    fun theOldestGoPastTheMost() {
        repeat(Failures.MAX + 2) { Failures.taskFailed(FlatpakTask.Reinstall("app$it"), "Error", emptyList()) }
        val held = Failures.list.value.map { ((it as Failure.Task).task as FlatpakTask.Reinstall).appId }
        assertEquals((2 until Failures.MAX + 2).map { "app$it" }, held)
    }
}
