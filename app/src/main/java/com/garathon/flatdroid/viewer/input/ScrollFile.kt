package com.garathon.flatdroid.viewer.input

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * One app's learnt touch scrolling, kept beside its settings ([file]): its toolkit, as a line of
 * its own (`qt`), and its speeds ([ScrollSpeed]) for each display and way, each speed's head line
 * under `<display>.<way>` and its profiles under `<display>.<way>.<n>`, from 1. Displays: `w`
 * Wayland, `xw` Xwayland, `x` the standalone X server; ways: `v` vertical, `h` horizontal.
 * Kept in memory as it changes and written whole by [save] (when the app's session ends, or
 * Flatdroid leaves the screen), on [writer] (one thread: writes keep their order), through a file
 * beside it, so a stop mid-write leaves the old one: a force stop loses what was learnt since. Lines it doesn't know are dropped. Not
 * thread-safe: main thread.
 */
class ScrollFile(private val file: File, private val writer: Executor) {
    private var toolkitKey: String? = null
    /** The speeds by key ([key]), each [ScrollSpeed.saved]'s lines. */
    private val speeds = LinkedHashMap<String, String>()

    init {
        // A write still waiting (the app's last session, just ended) is what the file will hold.
        val lines = unwritten[file.path]?.lines()
            ?: runCatching { file.takeIf { it.isFile }?.readLines() }.getOrNull().orEmpty()
        val heads = HashMap<String, String>()
        val profiles = HashMap<String, MutableList<Pair<Int, String>>>()
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('#')) continue
            val at = line.indexOf('=')
            if (at < 0) {
                if (Toolkit.of(line) != null) toolkitKey = line
                continue
            }
            val name = line.substring(0, at)
            val value = line.substring(at + 1)
            val parts = name.split('.')
            when {
                parts.size == 2 && parts[0] in DISPLAYS.values && parts[1] in WAYS -> heads[name] = value
                parts.size == 3 && parts[0] in DISPLAYS.values && parts[1] in WAYS -> parts[2].toIntOrNull()?.let { n ->
                    profiles.getOrPut("${parts[0]}.${parts[1]}") { mutableListOf() } += n to value
                }
            }
        }
        for ((key, head) in heads) {
            val kept = profiles[key].orEmpty().sortedBy { it.first }.map { it.second }
            speeds[key] = (listOf(head) + kept).joinToString("\n")
        }
    }

    /**
     * The app's toolkit, once read. Another one than was kept (the app changed it in an update)
     * drops the speeds: they were learnt from the old one's steps.
     */
    var toolkit: Toolkit?
        get() = Toolkit.of(toolkitKey)
        set(value) {
            if (value?.key == toolkitKey) return
            if (toolkitKey != null) speeds.clear()
            toolkitKey = value?.key
            changed = true
        }

    /** The speed kept for [display] ([Toolkit.DISPLAYS]) and way ([across]), or null. */
    fun speed(display: String, across: Boolean): String? = key(display, across)?.let(speeds::get)

    /** Keeps [saved] ([ScrollSpeed.saved]) for [display] and way, written by the next [save]. */
    fun put(display: String, across: Boolean, saved: String) {
        val key = key(display, across) ?: return
        if (speeds[key] == saved) return
        speeds[key] = saved
        changed = true
    }

    /** Something changed since the last [save]. */
    private var changed = false

    /** Writes what changed since the last time, on [writer]. */
    fun save() {
        if (!changed) return
        changed = false
        val text = text()
        unwritten[file.path] = text
        writer.execute {
            runCatching {
                file.parentFile?.mkdirs()
                val next = File(file.path + ".new")
                next.writeText(text)
                if (!next.renameTo(file)) next.delete()
            }
            unwritten.remove(file.path, text)
        }
    }

    /** The file's text. */
    internal fun text(): String = buildString {
        toolkitKey?.let { append(it).append('\n') }
        for (display in DISPLAYS.values) for (way in WAYS) {
            val key = "$display.$way"
            val lines = speeds[key]?.lines() ?: continue
            append(key).append('=').append(lines.first()).append('\n')
            lines.drop(1).forEachIndexed { i, line -> append(key).append('.').append(i + 1).append('=').append(line).append('\n') }
        }
    }

    private fun key(display: String, across: Boolean): String? = DISPLAYS[display]?.let { "$it.${if (across) "h" else "v"}" }

    private companion object {
        /** Text saved and not written yet, by file. */
        val unwritten = ConcurrentHashMap<String, String>()

        /** [Toolkit.DISPLAYS]' names in the file. */
        val DISPLAYS = mapOf("wayland" to "w", "xwayland" to "xw", "x11" to "x")
        val WAYS = listOf("v", "h")
    }
}
