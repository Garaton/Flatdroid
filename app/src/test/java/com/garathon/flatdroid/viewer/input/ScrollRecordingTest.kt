package com.garathon.flatdroid.viewer.input

import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Replays drags kept by [com.garathon.flatdroid.util.debug.ScrollRecorder] through [ScrollChain] and
 * prints what each measures: `SCROLL_RECORDINGS=<a copy of cache/scroll-recordings> ./gradlew
 * testArm64DebugUnitTest --tests '*ScrollRecordingTest*' -i` (PER_NOTCH: the bound on a notch's
 * move, lines). Skipped without SCROLL_RECORDINGS.
 */
class ScrollRecordingTest {
    @Test
    fun replay() {
        val root = System.getenv("SCROLL_RECORDINGS")?.let(::File)
        assumeTrue(root != null && root.isDirectory)
        val perNotch = System.getenv("PER_NOTCH")?.toFloat() ?: 20f
        for (dir in root!!.listFiles { f -> f.isDirectory }!!.sortedBy { it.name }) {
            val lines = File(dir, "drag.txt").readLines()
            val head = lines.first().split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
            val w = head["width"]!!.toInt(); val h = head["height"]!!.toInt()
            val across = head["across"] == "true"
            val n = if (across) w else h
            fun profile(i: Int): IntArray {
                val px = File(dir, "$i.raw").readBytes()
                return IntArray(n * ScrollMeter.BANDS).also { ScrollMeter.profile(px, w * 4, w, h, it, across) }
            }
            var chain: ScrollChain? = null
            for (l in lines.drop(1)) {
                val p = l.split(' ')
                when (p[0]) {
                    "frame" -> if (p[2] == "0") chain = ScrollChain(n, profile(0), p[1].toLong(), perNotch)
                        else chain!!.frame(profile(p[2].toInt()), p[1].toLong(), p.size > 3)
                    "notch" -> chain!!.notch(p[2].toInt(), p[1].toLong())
                }
            }
            val r = chain!!.finish()
            println("${dir.name}: units=${r.units} moved=${r.moved} skipped=${r.skipped} halves=${r.halves} whole=${r.whole} partial=${r.partial} settled=${r.settled} wide=${r.wide}  (recorded: ${lines.last()})")
        }
    }
}
