package com.garathon.flatdroid.flatpak.integrity

/**
 * What the file check found in one package, as a dialog lists it: its name, whether it is an app
 * (else a runtime or extension), and its first [MAX_SHOWN] changed and removed paths with how many
 * there are in all; or that it is missing.
 */
data class ChangedPackage(
    val name: String,
    val app: Boolean,
    val changed: List<String>,
    val removed: List<String>,
    val changedCount: Int,
    val removedCount: Int,
    /** Nothing of it is deployed (an install that didn't finish). */
    val missing: Boolean = false,
) {
    companion object {
        const val MAX_SHOWN = 20

        fun of(problems: List<IntegrityGuard.Problem>): List<ChangedPackage> = problems.map { p ->
            of(p.ref.name, p.deployment.kind == "app", p.tampered, p.removed)
        }

        /** The packages a reinstall left over, missing ones among them. */
        fun ofPending(packages: List<PendingPackage>): List<ChangedPackage> = packages.map { p ->
            of(p.name, p.isApp, p.changed, p.removed).copy(missing = p.missing)
        }

        private fun of(name: String, app: Boolean, changed: List<String>, removed: List<String>) = ChangedPackage(
            name, app, changed.take(MAX_SHOWN).map(FileIntegrity::escape), removed.take(MAX_SHOWN).map(FileIntegrity::escape),
            changed.size, removed.size,
        )
    }
}
