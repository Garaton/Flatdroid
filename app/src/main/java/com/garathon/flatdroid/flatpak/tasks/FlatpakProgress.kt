package com.garathon.flatdroid.flatpak.tasks

import com.garathon.flatdroid.setup.ApkProgress

/**
 * Follows `flatpak install/update/uninstall -y` output (not on a terminal): first a table of
 * what it will do (` 1.  <ID>  <branch>  <op>  <remote>  <size>`, tab-separated; flatpak adds or
 * leaves out columns, such as `<arch>` before the branch when it holds more than one
 * architecture, so a row is read by what its words are, [tableRow]), then lines
 * such as `Installing 2/4… ███  45%  1.2 MB/s` while each one runs (`Installing… ███  45%` when
 * there is only one). Alpine's packages update as steps too ([ApkProgress]).
 */
class FlatpakProgress {
    /** The operation running: [verb] as flatpak prints it, which of [total], its ref, and its percent. */
    data class Step(val verb: String, val index: Int, val total: Int, val ref: String?, val percent: Int?) {
        /**
         * Downloaded; flatpak now writes the files into place (each through proot and
         * link2symlink, minutes for a large runtime) and prints nothing until the next step.
         */
        val deploying: Boolean get() = percent == 100
    }

    private val refs = mutableMapOf<Int, String>()

    var current: Step? = null
        private set

    /**
     * Every step is done ("Changes complete."); flatpak still removes old files and unused
     * repository objects, printing nothing.
     */
    var finishing = false
        private set

    /** The current step goes on at [percent]. Never [Step.deploying]: Flatpak hasn't got to that. */
    fun at(percent: Int) {
        current = current?.copy(percent = percent.coerceIn(0, 99))
    }

    /** Reads one output line; returns true if it was a progress line. */
    fun feed(line: String): Boolean {
        apkStep(line)?.let {
            current = it
            return true
        }
        if (COMPLETE.containsMatchIn(line)) {
            current = null
            finishing = true
            return false
        }
        tableRow(line)?.let { (index, ref) ->
            refs[index] = ref
            return false
        }
        val progress = PROGRESS.find(line) ?: return false
        val index = progress.groupValues[2].toIntOrNull() ?: 1
        current = Step(
            verb = progress.groupValues[1],
            index = index,
            total = progress.groupValues[3].toIntOrNull() ?: 1,
            ref = refs[index],
            percent = progress.groupValues[4].toIntOrNull()?.coerceIn(0, 100),
        )
        return true
    }

    /** A package among [Step.total]: the percent counts those before it, so it never reads as [Step.deploying]. */
    private fun apkStep(line: String): Step? {
        val (index, total) = ApkProgress.parse(line) ?: return null
        val (verb, name) = ApkProgress.action(line) ?: return null
        return Step(verb, index, total, name, (index - 1) * 100 / total)
    }

    companion object {
        private val ROW_NUMBER = Regex("""^(\d+)\.$""")
        private val APP_ID = Regex("""^[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+)+$""")
        /** The operation column: `i` install, `u` update, `r` uninstall. */
        private val OPERATION = Regex("""^[a-z]$""")
        private val ARCHES = setOf("aarch64", "x86_64", "arm", "i386")

        /**
         * A row of the table as its number and `<ID> <branch>` (the ID alone when no branch is
         * shown): the ID is the first word that reads as one, the operation the first lone letter
         * after it, and the branch the word before that unless it is an architecture. Whatever
         * other columns flatpak shows (arch, status, size) are passed over; null for a line that
         * isn't a row.
         */
        internal fun tableRow(line: String): Pair<Int, String>? {
            val words = line.trim().split(Regex("""\s+"""))
            val index = words.firstOrNull()?.let { ROW_NUMBER.find(it) }?.groupValues?.get(1)?.toIntOrNull() ?: return null
            val id = words.indexOfFirst { APP_ID.matches(it) }.takeIf { it > 0 } ?: return null
            val operation = (id + 1 until words.size).firstOrNull { OPERATION.matches(words[it]) } ?: return null
            val branch = words.subList(id + 1, operation).lastOrNull()?.takeIf { it !in ARCHES }
            return index to listOfNotNull(words[id], branch).joinToString(" ")
        }
        private val PROGRESS = Regex("""^(\p{L}+)(?: (\d+)/(\d+))?…(?:.*?(\d+)%)?""")
        private val COMPLETE = Regex("""^(Changes|Installation|Uninstall) complete\.""")

        /**
         * Output lines worth showing as the task's status: what flatpak is doing ("Looking for
         * updates…"), that there is nothing to do, that it finished, or that an app is already
         * installed. Everything else (end-of-life notices, warnings, pinned runtimes, tables, apk's
         * package list) stays in the log only. Progress lines are shown as steps instead.
         */
        private val STATUS = listOf(
            Regex("""\p{L}[\p{L} ]{0,40}…"""),
            Regex("""Nothing [\p{L} ]{0,40}\.?"""),
            Regex("""(Changes|Installation|Uninstall) complete\."""),
            Regex("""Skipping: \S+ is already installed"""),
        )

        fun isStatus(line: String): Boolean = line.trim().let { text -> STATUS.any { it.matches(text) } }
        /** True if [a] and [b] report the same operation, so [b] can replace [a] in a log. */
        fun sameStep(a: String, b: String): Boolean {
            val x = PROGRESS.find(a) ?: return false
            val y = PROGRESS.find(b) ?: return false
            return (1..3).all { x.groupValues[it] == y.groupValues[it] }
        }
    }
}
