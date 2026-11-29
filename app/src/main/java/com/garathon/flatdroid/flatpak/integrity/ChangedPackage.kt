package com.garathon.flatdroid.flatpak.integrity

/**
 * What the file check found in one package, as a dialog lists it: its name, whether it is an app
 * (else a runtime or extension), and its first [MAX_SHOWN] changed and removed paths with how many
 * there are in all.
 */
data class ChangedPackage(
    val name: String,
    val app: Boolean,
    val changed: List<String>,
    val removed: List<String>,
    val changedCount: Int,
    val removedCount: Int,
) {
    companion object {
        const val MAX_SHOWN = 20

        fun of(problems: List<IntegrityGuard.Problem>): List<ChangedPackage> = problems.map { p ->
            ChangedPackage(
                p.ref.name, p.deployment.kind == "app",
                p.tampered.take(MAX_SHOWN).map(FileIntegrity::escape), p.removed.take(MAX_SHOWN).map(FileIntegrity::escape),
                p.tampered.size, p.removed.size,
            )
        }
    }
}
