package com.garathon.flatdroid.session

import android.os.SystemClock
import com.garathon.flatdroid.audio.AudioPlayer
import com.garathon.flatdroid.proot.processes.ProotFreeze
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.util.appScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What a running app does while Flatdroid's viewer isn't on screen, unless the app's "Continue while
 * hidden" is on ([attach]'s pauseWhenHidden): its sound is muted at once, and after [GRACE_MS] it is
 * paused until the viewer is back, so it uses no CPU meanwhile. With the screen off there is no grace
 * ([screenOff]): nobody switches back to it in a moment then, and some devices freeze Flatdroid's own
 * process soon after the screen goes off (its children run on), before the grace would end. Nothing new runs for it: the wait is a
 * coroutine on the shared threads. With an external viewer Flatdroid can't tell what is on screen, so
 * nothing happens.
 *
 * A second reason to pause, for every app: no window is open ([windows], [NoWindowWait]). That
 * pause holds whether the viewer is on screen or not, until the user lets the app go on
 * ([resumeNoWindow]) or stops it, and the viewer coming back doesn't undo it. An app with no
 * window open is never paused for being hidden: this reason, which asks the user, decides, so an app
 * that hasn't opened its first window yet keeps running until the question comes (two minutes). Where
 * nobody counts the windows (the viewer never connected), that time passes before the hidden pause.
 *
 * The pause is [ProotFreeze]'s: the app first, then, while the viewer is hidden, the session's
 * helpers (PulseAudio, the compositor, the bus), which only serve the app and would otherwise keep
 * working for it (PulseAudio kept a stopped game's sound stream going at 6.7% of a core). The
 * helpers go on as soon as the viewer is shown (it talks to the compositor, also while the app
 * stays stopped for having no window) and before the app does. The sound player stops reading
 * meanwhile ([AudioPlayer.paused]).
 */
object HiddenPause {
    /** How long the viewer stays hidden before the app is paused: switching to another app and back for a moment doesn't pause it. */
    const val GRACE_MS = 30_000L

    private class Session(
        val prootPid: Int,
        /** The helpers' proot, stopped after the app and let go on before it; null without helpers. */
        val helpersPid: Int?,
        val player: AudioPlayer?,
        val pauseWhenHidden: Boolean,
        val wait: NoWindowWait,
        val onPaused: ((Boolean) -> Unit)?,
    )

    private var session: Session? = null
    @Volatile private var shown = false
    /** The helpers are stopped too (only while the app is and the viewer is hidden). */
    private var helpersStopped = false
    /** The app's processes are stopped (for either reason). */
    private var stopped = false
    /** The viewer has been hidden for [GRACE_MS]. */
    private var hiddenStop = false
    /** When [hiddenStop] began, on [SystemClock.elapsedRealtime]'s clock. */
    private var hiddenStopAt = 0L
    /** No window was open for the wait: the user is asked ([SessionState.Running.noWindow]). */
    private var noWindowStop = false
    private var waiting: Job? = null
    private var windowWait: Job? = null
    /** Held while the app is being stopped ([freeze]), outside this object's own lock. */
    private val freezing = Any()
    /** Android's screen is off ([screenOff]). */
    @Volatile private var screenIsOff = false
    /** The app stands still for [standingStill]: it goes on when that ends, not before. */
    private var held = false

    /**
     * A session started with Flatdroid's own viewer. With [pauseWhenHidden] (the app's "Continue
     * while hidden" off) it also goes quiet and pauses while hidden. [onPaused] hears each pause (true)
     * and each time the app goes on (false), so what feeds the app (its cameras, its microphone) can stop meanwhile.
     * Not on the main thread.
     */
    @Synchronized
    fun attach(prootPid: Int, helpersPid: Int?, player: AudioPlayer?, pauseWhenHidden: Boolean, onPaused: ((Boolean) -> Unit)? = null) {
        session = Session(prootPid, helpersPid, player, pauseWhenHidden, NoWindowWait(SystemClock.elapsedRealtime()), onPaused)
        stopped = false
        hiddenStop = false
        noWindowStop = false
        windowWait?.cancel()
        windowWait = null
        if (!shown) hidden()
    }

    /** Whether [windows] counts for the running app. */
    @get:Synchronized
    val attached: Boolean get() = session != null

    /** The session is ending: the app is let go on (a stopped process ignores the signals that end it) and the sound comes back. */
    @Synchronized
    fun detach() {
        waiting?.cancel()
        waiting = null
        windowWait?.cancel()
        windowWait = null
        session?.let {
            hiddenStop = false
            noWindowStop = false
            settle(it)
        }
        session = null
    }

    /**
     * The screen went off ([off]) or on. Off, a hidden app pauses now instead of after [GRACE_MS] (and
     * one shown is paused as soon as the viewer hides). On changes nothing: the viewer's return does. Main thread.
     */
    @Synchronized
    fun screenOff(off: Boolean) {
        if (off == screenIsOff) return
        screenIsOff = off
        if (off && !shown) hidden()
    }

    /** Flatdroid's viewer became visible or hidden. Main thread. */
    @Synchronized
    fun viewerShown(visible: Boolean) {
        if (visible == shown) return
        shown = visible
        val now = session ?: return
        if (visible) {
            helpersGo(now)
            waiting?.cancel()
            waiting = null
            if (hiddenStop) {
                // The no-window wait didn't run while the app was stopped for being hidden: it goes on from here.
                hiddenStop = false
                now.wait.suspended(hiddenStopAt, SystemClock.elapsedRealtime())
                arm(now, now.wait.deadline)
            }
            settle(now)
        } else {
            hidden()
        }
    }

    /**
     * [count] windows are open now (from the compositor, on its own thread). With none for the wait,
     * the app is paused and [SessionController.noWindow] says so.
     */
    @Synchronized
    fun windows(count: Int) {
        val now = session ?: return
        val wasEmpty = now.wait.empty
        val deadline = now.wait.windows(count, SystemClock.elapsedRealtime())
        SessionController.opening(now.wait.empty && !now.wait.opened)
        if (count > 0 && noWindowStop) {
            // Something opened a window anyway (an app that went on by itself): nothing to ask any more.
            noWindowStop = false
            SessionController.noWindow(false)
            settle(now)
        }
        // A window opened while the viewer is hidden: the app has something to pause now, so its grace starts.
        if (wasEmpty && count > 0 && !shown && !hiddenStop) hidden()
        arm(now, deadline)
    }

    /**
     * The user chose to let the app go on with no window: the next pause waits twice as long. From the
     * main thread (a button): the signals and the process table go on the shared threads.
     */
    fun resumeNoWindow() {
        appScope.launch(Dispatchers.Default) { resume() }
    }

    @Synchronized
    private fun resume() {
        val now = session ?: return
        if (!noWindowStop) return
        noWindowStop = false
        SessionController.noWindow(false)
        SessionController.opening(now.wait.empty && !now.wait.opened)
        settle(now)
        arm(now, now.wait.resumed(SystemClock.elapsedRealtime()))
    }

    /** Pauses the app when [deadline] (on [SystemClock.elapsedRealtime]'s clock) comes with still no window; null: none. */
    private fun arm(now: Session, deadline: Long?) {
        windowWait?.cancel()
        windowWait = null
        if (deadline == null) return
        windowWait = appScope.launch(Dispatchers.Default) {
            delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            // Stopped for being hidden: the wait goes on when the viewer is back ([viewerShown]).
            freeze(now, wanted = { !noWindowStop && !hiddenStop && now.wait.empty }) {
                noWindowStop = true
                settle(now)
                DebugLog.i { "No window: the app is paused after ${now.wait.waitMs} ms" }
                SessionController.noWindow(true, neverOpened = !now.wait.opened)
            }
        }
    }

    private fun hidden() {
        val now = session ?: return
        if (!now.pauseWhenHidden) return
        settle(now)
        waiting?.cancel()
        waiting = appScope.launch(Dispatchers.Default) {
            if (!screenIsOff) delay(GRACE_MS)
            // An app nobody counts the windows of (the viewer never connected) keeps running until its
            // first-window time is over: a slow start has no window for long, and stopping it stalls it.
            now.wait.firstWindowLeft(SystemClock.elapsedRealtime()).takeIf { it > 0 }?.let { delay(it) }
            // Windows counted and none open: the wait for a window decides (it asks the user, who can let the app
            // go on). Stopping it here as well would hide that question, and Resume would change nothing.
            freeze(now, wanted = { !shown && !hiddenStop && !(now.wait.known && now.wait.empty) }) {
                hiddenStop = true
                hiddenStopAt = SystemClock.elapsedRealtime()
            }
        }
    }

    /**
     * The sound and the signals follow the reasons that hold. A reason is only set once the app is
     * stopped ([freeze]), so here it can only go on.
     */
    private fun settle(now: Session) {
        now.player?.muted = (!shown && now.pauseWhenHidden) || noWindowStop
        if (!hiddenStop && !noWindowStop) go(now)
    }

    /**
     * Stops the app when [wanted] holds, then runs [then] (both under the lock). The stopping itself
     * takes a few hundred ms for a browser ([ProotFreeze.stop]) and runs outside the lock, so the main
     * thread's calls ([viewerShown], [screenOff]) don't wait for it; [wanted] is checked again
     * afterwards, and an app no longer to be stopped (shown meanwhile) goes on at once. One at a
     * time ([freezing]). Not on the main thread.
     */
    private fun freeze(now: Session, wanted: () -> Boolean, then: () -> Unit): Unit = synchronized(freezing) {
        synchronized(this) {
            if (session !== now || !wanted()) return
            if (stopped) {
                then()
                return
            }
        }
        val traced = ProotFreeze.stop(now.prootPid) ?: return
        val helpers = if (shown) null else now.helpersPid?.let(ProotFreeze::stop)
        synchronized(this) {
            if (session !== now) {
                // Ended meanwhile (or another app started): this one's processes aren't kept stopped.
                if (helpers != null) now.helpersPid?.let(ProotFreeze::go)
                ProotFreeze.go(now.prootPid)
                return
            }
            if (helpers != null) {
                // Shown meanwhile: the viewer needs the compositor.
                if (shown) now.helpersPid?.let(ProotFreeze::go) else helpersStopped = true
            }
            stopped = true
            now.player?.paused = true
            now.onPaused?.invoke(true)
            DebugLog.i { "Paused: the app is stopped (${traced.size} processes)" + (if (helpersStopped) ", and its helpers (${helpers?.size})" else "") }
            if (wanted()) then()
            settle(now)
        }
    }

    /**
     * Runs [block] while everything under [prootPids] (the app's proot and those of its commands, asked once
     * it is this one's turn) stands still, so none of it changes the folders the block looks at. An app that is paused
     * stays so afterwards. Null without the block when one of them couldn't be stopped, or none is
     * given. Not on the main thread.
     */
    fun <T> standingStill(prootPids: () -> List<Int>?, block: () -> T): T? = synchronized(freezing) {
        val pids = prootPids()
        if (pids.isNullOrEmpty()) return null
        val still = HashMap<Int, List<Int>>()
        synchronized(this) { held = true }
        try {
            // One that ended meanwhile changes nothing any more.
            for (pid in pids) {
                val traced = ProotFreeze.stop(pid)
                if (traced != null) still[pid] = traced else if (pid in prootPids().orEmpty()) return null
            }
            block()
        } finally {
            synchronized(this) {
                held = false
                for ((pid, traced) in still) if (!stopped || pid != session?.prootPid) ProotFreeze.go(pid, traced)
            }
        }
    }

    private fun go(now: Session) {
        if (!stopped) return
        stopped = false
        now.player?.paused = false
        helpersGo(now)
        if (!held) ProotFreeze.go(now.prootPid)
        now.onPaused?.invoke(false)
        DebugLog.i("Shown: the app goes on")
    }

    private fun helpersGo(now: Session) {
        if (!helpersStopped) return
        helpersStopped = false
        now.helpersPid?.let(ProotFreeze::go)
    }
}
