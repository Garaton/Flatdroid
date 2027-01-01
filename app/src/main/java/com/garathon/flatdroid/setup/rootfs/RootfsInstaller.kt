package com.garathon.flatdroid.setup.rootfs

import com.garathon.flatdroid.util.io.Confined
import java.io.File
import java.io.IOException
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * Extracts the Alpine minirootfs to `<alpineDir>/rootfs`. The tarball's sha256 is checked before
 * anything is written; extraction goes to `<cacheDir>/rootfs.partial` and is renamed into place
 * when complete, so an interrupted run starts over instead of leaving a half-extracted root.
 * [cacheDir], which is on the same filesystem as files/ (both in the app's
 * data directory), so the renames here are atomic and copy nothing.
 *
 * A complete rootfs is never replaced by [install]: Alpine is upgraded inside it with apk. A reset
 * ([setAside] or [discardKept], then [wipe]) is the only way to start over; [CARRIED] paths set
 * aside are moved into the next rootfs at the same place.
 */
class RootfsInstaller(alpineDir: File, private val cacheDir: File, private val fs: TarFs) {
    val rootfs = File(alpineDir, "rootfs")
    private val marker = File(rootfs, MARKER)
    private val partial = File(cacheDir, "rootfs.partial")
    private val keptDir = File(alpineDir, "kept")

    /** The Alpine version the rootfs was extracted from, or null when there is no complete rootfs. */
    fun installedVersion(): String? = marker.takeIf { it.isFile }?.readText()?.trim()

    /** True when [CARRIED] paths are waiting to go into the next rootfs. */
    fun hasKept(): Boolean = CARRIED.any { lexists(File(keptDir, it)) }

    fun install(source: RootfsSource) {
        if (installedVersion() != null) return

        val actual = sha256(source)
        if (actual != source.sha256) {
            source.cleanup()
            throw IOException("Alpine rootfs checksum mismatch: $actual, expected ${source.sha256}")
        }

        rescueCarried()
        fs.deleteTree(partial)
        fs.deleteTree(rootfs) // incomplete: no marker
        // Hashed again as it is extracted: the file may have been cleared from the cache and downloaded anew since the check above.
        val extracted = MessageDigest.getInstance("SHA-256")
        source.open().use { raw ->
            DigestInputStream(raw, extracted).use { hashed ->
                GZIPInputStream(hashed.buffered(), 64 * 1024).use { gz ->
                    TarExtractor(fs).extract(gz, partial)
                    val rest = ByteArray(8192)
                    while (gz.read(rest) >= 0) Unit
                    while (hashed.read(rest) >= 0) Unit
                }
            }
        }
        if (extracted.digest().joinToString("") { "%02x".format(it) } != source.sha256) {
            fs.deleteTree(partial)
            source.cleanup()
            throw IOException("Alpine rootfs changed after its checksum was checked")
        }
        // Extracted in the cache, so it has the cache group, and its setgid directories would give
        // that group to everything made in them later (.l2s holds every Flatpak's files).
        fs.useOwnGroupTree(partial)
        rootfs.parentFile?.mkdirs()
        move(partial, rootfs)
        // The kept Flatpaks go in only now that the rootfs is at its final place in files/: moving
        // them into the partial rootfs in the cache first would lose them if Android cleared the
        // cache mid-setup (they had already left keptDir). They keep the group they had in files/.
        for (rel in CARRIED) {
            val kept = File(keptDir, rel)
            if (!lexists(kept)) continue
            val target = File(rootfs, rel)
            fs.deleteTree(target)
            target.parentFile!!.mkdirs()
            move(kept, target)
        }
        File(rootfs, ".l2s").mkdirs()
        // Written last: its absence keeps the rootfs incomplete, so an interruption above (the
        // Flatpaks still either in keptDir or back in the rootfs) is retried, not treated as done.
        File(rootfs, MARKER).writeText(source.version + "\n")
        fs.deleteTree(keptDir)
        source.cleanup()
    }

    /**
     * First half of a reset that keeps Flatpaks: marks the rootfs incomplete, then moves the
     * [CARRIED] paths out of it. Safe to repeat after an interruption.
     */
    fun setAside() {
        marker.delete()
        // Moves what the rootfs (or an earlier partial one) carries, refusing paths that leave it.
        rescueCarried()
    }

    /** First half of a reset that wipes everything: marks the rootfs incomplete and drops anything kept. */
    fun discardKept() {
        marker.delete()
        fs.deleteTree(partial)
        fs.deleteTree(keptDir)
    }

    /** Second half of a reset: deletes the (incomplete) rootfs without following symlinks. */
    fun wipe() {
        check(installedVersion() == null) { "Refusing to wipe a complete rootfs; set it aside first" }
        fs.deleteTree(partial)
        fs.deleteTree(rootfs)
    }

    /**
     * An install interrupted after moving the kept paths out of [keptDir]: move them back before
     * the partial or incomplete rootfs is deleted. They may be in the partial rootfs (an older
     * build) or, since the Flatpaks now go in last, in the incomplete in-place rootfs. The
     * minirootfs contains neither path, so anything there came from [keptDir]. install() has
     * already returned if the rootfs is complete, so the in-place rootfs here is always incomplete.
     */
    private fun rescueCarried() {
        for (rel in CARRIED) {
            val kept = File(keptDir, rel)
            if (lexists(kept)) continue
            val (base, source) = listOf(partial, rootfs).map { it to File(it, rel) }.firstOrNull { lexists(it.second) } ?: continue
            requireInside(base, source)
            kept.parentFile!!.mkdirs()
            move(source, kept)
        }
    }

    /** Refuses a path that leaves [base] through a symlinked parent. */
    private fun requireInside(base: File, source: File) {
        if (!Confined.within(source.parentFile!!, base.canonicalPath)) throw IOException("$source is outside ${base.name}")
    }

    private fun lexists(file: File) = fs.isSymlink(file) || file.exists()

    private fun move(from: File, to: File) {
        if (!from.renameTo(to)) throw IOException("Could not move $from to $to")
    }

    private fun sha256(source: RootfsSource): String {
        val digest = MessageDigest.getInstance("SHA-256")
        source.open().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Written last; holds the Alpine version. Its absence means the rootfs is incomplete. */
        const val MARKER = ".flatdroid-rootfs"

        /**
         * What "keep Flatpaks" keeps, relative to the rootfs: Flatpak's user installation (apps,
         * runtimes, remotes, its config and overrides) and link2symlink's backing files, which its
         * files point to by absolute host path. Both go back to the same paths, so those links
         * stay valid.
         */
        val CARRIED = listOf(".l2s", "root/.local/share/flatpak")
    }
}
