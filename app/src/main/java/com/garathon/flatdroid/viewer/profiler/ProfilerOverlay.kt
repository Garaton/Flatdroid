package com.garathon.flatdroid.viewer.profiler

import android.annotation.SuppressLint
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.garathon.flatdroid.R
import com.garathon.flatdroid.proot.ProotRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The profiler over the viewer's top left corner: [view] says how much. Takes no touches (nothing
 * here handles them), so taps on it reach the app. Updates once a second from [counts] (updates
 * and frames shown since the last call); in [ProfilerView.GROUPS] the session's processes too, read
 * off the main thread, new ones and their memory every [FULL_EVERY] seconds.
 */
@Composable
fun ProfilerOverlay(view: ProfilerView, counts: () -> Pair<Int, Int>, modifier: Modifier = Modifier) {
    if (view == ProfilerView.OFF) return
    var rates by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var profile by remember { mutableStateOf<Profile?>(null) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(view, owner) {
        val profiler = if (view == ProfilerView.GROUPS) {
            val uid = Process.myUid()
            val files = ProcFiles()
            SessionProfiler(
                Os.sysconf(OsConstants._SC_CLK_TCK).coerceAtLeast(1), Process.myPid(),
                owned = { dir -> try { Os.stat(dir.path).st_uid == uid } catch (_: ErrnoException) { false } },
                reader = files::read,
            )
        } else null
        if (profiler == null) profile = null
        // Nothing is read while the viewer is hidden.
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            counts() // From now on.
            var since = SystemClock.elapsedRealtime()
            var second = 0
            while (isActive) {
                profiler?.let { p ->
                    val proots = ProotRunner.running().mapNotNull { proot -> proot.pid?.let { it to proot.runsApp } }.toMap()
                    val full = second % FULL_EVERY == 0
                    profile = withContext(Dispatchers.IO) { p.sample(proots, full, SystemClock.elapsedRealtimeNanos()) }
                }
                second++
                delay(1_000)
                val now = SystemClock.elapsedRealtime()
                val (updates, shown) = counts()
                val elapsed = (now - since).coerceAtLeast(1)
                rates = (updates * 1000f / elapsed).roundToInt() to (shown * 1000f / elapsed).roundToInt()
                since = now
            }
        }
    }
    val style = TextStyle(color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 12.sp)
    Column(modifier.background(Color(0x99000000)).padding(horizontal = 4.dp, vertical = 2.dp)) {
        val (updates, shown) = rates ?: (0 to 0)
        Text(stringResource(R.string.profiler_updates, updates, shown), style = style)
        val unreadable = stringResource(R.string.profiler_unreadable)
        profile?.sections?.forEach { section ->
            val title = stringResource(
                when (section.kind) {
                    ProfileSection.Kind.APP -> R.string.profiler_app
                    ProfileSection.Kind.HELPERS -> R.string.profiler_helpers
                    ProfileSection.Kind.FLATDROID -> R.string.profiler_flatdroid
                },
            )
            Text(line(title, section.cpu, section.pssKb), style = style)
            if (section.kind != ProfileSection.Kind.FLATDROID) {
                for (group in section.groups) {
                    val name = "  " + group.name.take(NAME_CHARS) + if (group.count > 1) " ×${group.count}" else ""
                    Text(if (group.unreadable) String.format(Locale.ROOT, "%-${NAME_WIDTH}s %s", name, unreadable) else line(name, group.cpu, group.pssKb), style = style)
                }
            }
        }
    }
}

/**
 * Reads small /proc files whole into one buffer, without a stream and a decoder for each: about
 * 1 ms a `stat` on a Cortex-A53 through `readText`, 0.3 to 0.5 ms so. One thread.
 */
private class ProcFiles {
    private val buffer = ByteArray(BUFFER)

    @SuppressLint("NewApi") // O_CLOEXEC: present (hidden) from Android 7.0, public from 8.1.
    fun read(file: File): String? {
        val fd = try {
            Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
        } catch (_: ErrnoException) {
            return null
        }
        try {
            var length = 0
            while (length < buffer.size) {
                val n = Os.read(fd, buffer, length, buffer.size - length)
                if (n <= 0) break
                length += n
            }
            // Longer than the buffer: none of the files read so is, but not cut short either.
            if (length == buffer.size) return try { file.readText() } catch (_: IOException) { null }
            return String(buffer, 0, length, Charsets.UTF_8)
        } catch (_: ErrnoException) {
            return null
        } catch (_: InterruptedIOException) {
            return null
        } finally {
            try { Os.close(fd) } catch (_: ErrnoException) {}
        }
    }

    private companion object {
        const val BUFFER = 16 * 1024
    }
}

private fun line(name: String, cpu: Float?, pssKb: Long?): String = String.format(
    Locale.ROOT, "%-${NAME_WIDTH}s %4s %8s", name,
    cpu?.let { "${it.roundToInt()}%" } ?: "–",
    pssKb?.let { "${(it + 512) / 1024} MiB" } ?: "–",
)

/** New processes and memory are looked for every this many seconds ([SessionProfiler.sample]'s full sample). */
private const val FULL_EVERY = 5
private const val NAME_CHARS = 15
private const val NAME_WIDTH = 22
