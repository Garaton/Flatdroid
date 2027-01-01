package com.garathon.flatdroid.proot

import android.annotation.SuppressLint
import android.os.Build
import com.garathon.flatdroid.proot.processes.AndroidSignals
import com.garathon.flatdroid.proot.processes.ProcessStopper
import com.garathon.flatdroid.proot.processes.Signals
import com.garathon.flatdroid.util.io.forEachLineLimited
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * [output] holds the last [ProotRunner.MAX_OUTPUT_CHARS] of the output, from a line start.
 * [killed]: a timeout had to kill it (see [ProcessStopper.stop]).
 */
data class ProcessResult(val exitCode: Int?, val output: String, val timedOut: Boolean, val killed: Boolean = false)

/** [ProotRunner.run] was interrupted; [killed]: stopping it took more than SIGINT (see [ProcessStopper.stop]). */
class RunInterruptedException(val killed: Boolean) : InterruptedException("Interrupted")

/**
 * A started proot. Its output (stdout and stderr together) goes to the onLine callback given to
 * [ProotRunner.start], on a background thread. [stop] goes through [ProcessStopper], since proot
 * ignores the SIGTERM that Process.destroy() sends.
 */
class ProotProcess internal constructor(
    private val process: Process,
    private val signals: Signals,
    private val reader: Thread,
    private val writer: Thread?,
    private val forget: (ProotProcess) -> Unit,
) {
    // Process.isAlive needs API 26; minSdk is 24.
    val isAlive: Boolean get() = !ProcessStopper.waitForExit(process, 0)

    /** proot's own pid; null if it can't be told. */
    val pid: Int? get() = ProcessStopper.pidOf(process)

    /** It runs the app or what the app started (a host command, the Alpine shell), not a helper: for the profiler. */
    @Volatile var runsApp: Boolean = false

    /** Waits for the exit and for the last output lines. Interruptible. */
    fun waitFor(): Int {
        val code = process.waitFor()
        reader.join(TimeUnit.SECONDS.toMillis(5))
        writer?.join(TimeUnit.SECONDS.toMillis(1))
        forget(this)
        return code
    }

    /**
     * Stops the process and everything under it; returns once it has exited (or after the last
     * resort), with whether it had to be killed. [interruptGraceMillis] is how long it gets to
     * end on SIGINT (see ProcessStopper).
     */
    fun stop(interruptGraceMillis: Long = ProcessStopper.SHORT_GRACE_MS): Boolean {
        if (!isAlive) {
            forget(this)
            return false
        }
        val pid = ProcessStopper.pidOf(process) ?: run { process.destroy(); return true }
        return ProcessStopper(signals, interruptGraceMillis).stop(process, pid).also { if (!isAlive) forget(this) }
    }

    /** Ctrl-C only: SIGINT to the processes under proot; whether they stop is up to them. */
    fun interrupt() {
        if (!isAlive) return
        ProcessStopper.pidOf(process)?.let { ProcessStopper(signals).interrupt(it) }
    }

    /** Stops it the hard way at once (SIGQUIT to proot, then SIGKILL; see ProcessStopper). */
    fun kill() {
        if (!isAlive) return
        val pid = ProcessStopper.pidOf(process)
        if (pid != null) ProcessStopper(signals).kill(process, pid) else process.destroy()
    }
}

/** Runs a [ProotInvocation] from a cleared environment and collects stdout and stderr together. */
object ProotRunner {
    /** How much of a command's output [run] keeps; callers read its last lines. */
    const val MAX_OUTPUT_CHARS = 256 * 1024

    /** Longer output lines are handed on in pieces of this size. */
    const val MAX_LINE_CHARS = 8192

    /**
     * Where a started proot's standard input, output and error go instead of Flatdroid's pipes
     * ([start]'s stdin and onLine then get nothing): files, or paths such as `/proc/self/fd/N` that
     * reopen what Flatdroid holds. Android 8 and later (redirects).
     */
    data class Stdio(val input: File, val output: File, val error: File)

    /**
     * Starts [invocation]; [stdin] is written and closed. Without [stdin] the input is /dev/null, as
     * a desktop starts apps: some read a pipe on their input as data to work on (a QR scanner
     * decoding an image from it, say). Android 7 can't redirect, so there it is an empty pipe.
     */
    @SuppressLint("NewApi") // The redirects run only from Android 8 (the SDK_INT checks below), which lint doesn't follow.
    fun start(
        invocation: ProotInvocation,
        workDir: File,
        stdin: ByteArray? = null,
        signals: Signals = AndroidSignals,
        stdio: Stdio? = null,
        onLine: (String) -> Unit = {},
    ): ProotProcess {
        val builder = ProcessBuilder(invocation.argv)
            .directory(workDir)
            .redirectErrorStream(stdio == null)
        builder.environment().apply {
            clear()
            putAll(invocation.env)
        }
        val devNull = (stdin == null || stdio != null) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
        if (stdio != null) {
            require(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) { "Redirects need Android 8" }
            // Appended to, not truncated: a file the caller opened for its output keeps what it holds.
            builder.redirectInput(stdio.input)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(stdio.output))
                .redirectError(ProcessBuilder.Redirect.appendTo(stdio.error))
        } else if (devNull) builder.redirectInput(File("/dev/null"))
        val process = builder.start()
        val writer = if (devNull) null else thread(name = "proot-input") {
            try {
                process.outputStream.use { if (stdin != null) it.write(stdin) }
            } catch (_: java.io.IOException) {
                // The process exited without reading everything.
            }
        }
        val reader = thread(name = "proot-output") {
            try {
                process.inputStream.reader().use { it.forEachLineLimited(MAX_LINE_CHARS, onLine) }
            } catch (_: java.io.IOException) {
                // The stream closed while the process was being stopped.
            }
        }
        return ProotProcess(process, signals, reader, writer) { started.remove(it) }.also(started::add)
    }

    /** Every proot started and still running. */
    private val started = ConcurrentHashMap.newKeySet<ProotProcess>()

    /** The pids of the proots running now. */
    fun runningPids(): List<Int> = running().mapNotNull { it.pid }

    /** The proots running now. */
    fun running(): List<ProotProcess> {
        started.removeAll { !it.isAlive }
        return started.toList()
    }

    /**
     * Blocks until the process exits. [onLine] is called for each output line as it arrives, on a
     * background thread. An interrupt of the calling thread (cancelling) stops the process and is
     * rethrown as [RunInterruptedException]. The timeout stops it too and returns a result with
     * [ProcessResult.timedOut]; time [pausedMillis] counts (a caller that pauses the process, its
     * total so far) doesn't count toward it. [onStarted] gets the process once it runs.
     */
    fun run(
        invocation: ProotInvocation,
        workDir: File,
        timeoutSeconds: Long = 60,
        stdin: ByteArray? = null,
        signals: Signals = AndroidSignals,
        interruptGraceMillis: Long = ProcessStopper.SHORT_GRACE_MS,
        pausedMillis: () -> Long = { 0L },
        onStarted: (ProotProcess) -> Unit = {},
        onLine: (String) -> Unit = {},
    ): ProcessResult {
        val output = StringBuilder()
        val proc = start(invocation, workDir, stdin, signals) {
            synchronized(output) {
                output.appendLine(it)
                // Trimmed only once it is twice the limit, so the copy is paid once per
                // MAX_OUTPUT_CHARS of output, not once per line.
                if (output.length > 2 * MAX_OUTPUT_CHARS) trimToTail(output)
            }
            onLine(it)
        }
        onStarted(proc)
        // Process.waitFor(timeout) needs API 26; minSdk is 24.
        val timedOut = AtomicBoolean(false)
        val killed = AtomicBoolean(false)
        val began = System.nanoTime()
        val pausedBefore = pausedMillis()
        val watchdog = thread(name = "proot-timeout", isDaemon = true) {
            try {
                while (true) {
                    val ran = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) - (pausedMillis() - pausedBefore)
                    val left = TimeUnit.SECONDS.toMillis(timeoutSeconds) - ran
                    if (left <= 0) break
                    Thread.sleep(left)
                }
                timedOut.set(true)
                killed.set(proc.stop(interruptGraceMillis))
            } catch (_: InterruptedException) {
            }
        }
        val exitCode = try {
            proc.waitFor()
        } catch (e: InterruptedException) {
            watchdog.interrupt()
            throw RunInterruptedException(proc.stop(interruptGraceMillis))
        } finally {
            watchdog.interrupt()
        }
        return ProcessResult(
            exitCode = if (timedOut.get()) null else exitCode,
            output = synchronized(output) { trimToTail(output); output.toString() },
            timedOut = timedOut.get(),
            killed = killed.get(),
        )
    }

    /** Keeps the last [MAX_OUTPUT_CHARS] of [output], from the start of a line. */
    private fun trimToTail(output: StringBuilder) {
        if (output.length <= MAX_OUTPUT_CHARS) return
        val cut = output.indexOf("\n", output.length - MAX_OUTPUT_CHARS - 1)
        output.delete(0, if (cut < 0) output.length - MAX_OUTPUT_CHARS else cut + 1)
    }
}
