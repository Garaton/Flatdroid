package com.garathon.flatdroid.flatpak.integrity

import android.content.Context
import com.garathon.flatdroid.flatpak.FlatpakInstallation
import com.garathon.flatdroid.storage.AppData
import com.garathon.flatdroid.util.io.writeTextAtomically
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A package the file check's reinstall still has to restore: [ref] as Flatpak installs it
 * (`app/<ID>/<arch>/<branch>` or `runtime/…`), [missing] when nothing of it is deployed, else the
 * paths that [changed] or were [removed]. [auto]: Flatdroid takes it up again by itself (it was
 * stopped, or lost the network); else the user is asked what to do. [origin]: the remote it was
 * installed from, kept for when nothing of it is deployed any more (null: unknown, Flathub's).
 */
data class PendingPackage(
    val ref: String,
    val auto: Boolean = true,
    val missing: Boolean = false,
    val changed: List<String> = emptyList(),
    val removed: List<String> = emptyList(),
    val origin: String? = null,
) {
    val isApp: Boolean get() = ref.startsWith("app/")
    /** The app's or runtime's ID. */
    val name: String get() = ref.split('/')[1]
}

/**
 * The packages a reinstall hasn't finished with, kept in a file ([AppData.pendingReinstall]):
 * written before the reinstall changes anything and cleared when the package is whole again, so a
 * stop in between leaves a record to go on from.
 */
object PendingReinstall {
    private val _state = MutableStateFlow<List<PendingPackage>>(emptyList())

    /** The record as last read or written, for the screens ([refresh] reads it at start-up). */
    val state: StateFlow<List<PendingPackage>> = _state.asStateFlow()

    /** Whether this run of Flatdroid took the record up again by itself already: once is enough. */
    @Volatile var resumed = false

    fun refresh(context: Context) {
        _state.value = read(context)
    }

    @Synchronized
    fun read(context: Context): List<PendingPackage> =
        AppData.pendingReinstall(context).let { file -> if (file.isFile) parse(file.readText()) else emptyList() }

    /** Replaces the record with what [change] makes of it. */
    @Synchronized
    fun update(context: Context, change: (List<PendingPackage>) -> List<PendingPackage>) {
        val file = AppData.pendingReinstall(context)
        val new = change(read(context))
        if (new.isEmpty()) file.delete() else file.writeTextAtomically(write(new))
        _state.value = new
    }

    /** [record] with [packages] in it, each taking the place of one with the same ref. */
    fun with(record: List<PendingPackage>, packages: List<PendingPackage>): List<PendingPackage> {
        val refs = packages.mapTo(HashSet()) { it.ref }
        return record.filterNot { it.ref in refs } + packages
    }

    fun without(record: List<PendingPackage>, refs: Collection<String>): List<PendingPackage> {
        val gone = refs.toHashSet()
        return record.filterNot { it.ref in gone }
    }

    /** [record] after [appIds] were installed or uninstalled by the user, with the runtime [refs] that went along. */
    fun withoutApps(record: List<PendingPackage>, appIds: Collection<String>, refs: Collection<String> = emptyList()): List<PendingPackage> =
        record.filterNot { it.ref in refs || it.isApp && it.name in appIds }

    // One line per package (`auto` or `ask`, its ref, `missing` when it is, and `from=<remote>`
    // when known), then one per path of it; paths are escaped as in the file check's manifests.

    fun write(record: List<PendingPackage>): String = buildString {
        for (p in record) {
            append(if (p.auto) AUTO else ASK).append('\t').append(p.ref)
            if (p.missing) append('\t').append(MISSING)
            p.origin?.let { append('\t').append(FROM).append(it) }
            append('\n')
            p.changed.forEach { append(CHANGED).append('\t').append(FileIntegrity.escape(it)).append('\n') }
            p.removed.forEach { append(REMOVED).append('\t').append(FileIntegrity.escape(it)).append('\n') }
        }
    }

    /** The record in [text]; a package whose ref isn't one is left out, with its paths. */
    fun parse(text: String): List<PendingPackage> {
        val record = mutableListOf<PendingPackage>()
        var current: PendingPackage? = null
        val changed = mutableListOf<String>()
        val removed = mutableListOf<String>()
        fun close() {
            current?.let { record += it.copy(changed = changed.toList(), removed = removed.toList()) }
            current = null
            changed.clear()
            removed.clear()
        }
        for (line in text.lineSequence()) {
            val fields = line.split('\t')
            if (fields.size < 2) continue
            when (fields[0]) {
                AUTO, ASK -> {
                    close()
                    if (REF.matches(fields[1])) {
                        val flags = fields.drop(2)
                        val origin = flags.firstOrNull { it.startsWith(FROM) }?.removePrefix(FROM)?.takeIf(FlatpakInstallation.REMOTE::matches)
                        current = PendingPackage(fields[1], auto = fields[0] == AUTO, missing = MISSING in flags, origin = origin)
                    }
                }
                CHANGED -> if (current != null) changed += FileIntegrity.unescape(fields[1])
                REMOVED -> if (current != null) removed += FileIntegrity.unescape(fields[1])
            }
        }
        close()
        return record
    }

    private const val AUTO = "auto"
    private const val ASK = "ask"
    private const val MISSING = "missing"
    private const val FROM = "from="
    private const val CHANGED = "changed"
    private const val REMOVED = "removed"
    /** No part may start with `-`: the refs go to Flatpak as arguments. */
    private val REF = Regex("(app|runtime)(/[A-Za-z0-9_][A-Za-z0-9._-]*){3}")
}
