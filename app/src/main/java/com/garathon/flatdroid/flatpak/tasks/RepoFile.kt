package com.garathon.flatdroid.flatpak.tasks

import com.garathon.flatdroid.flatpak.flathub.FlathubHosts
import com.garathon.flatdroid.util.io.copyWithProgress
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * One file of a Flatpak in Flathub's repository, as OSTree keeps it: named by its [checksum].
 *
 * OSTree starts a file from zero whenever the connection breaks, six times a run, so a large one (a
 * browser engine, 40 MB packed) never arrives where the connection breaks every half minute, and
 * uses up the same data each time. Flatdroid fetches that one file itself, going on where it
 * stopped, and puts it in the repository, where Flatpak then finds it.
 */
internal data class RepoFile(val url: String, val checksum: String) {
    /**
     * Unpacks [packed], the file as downloaded, into the repository at [repo]; false for a kind of
     * file this doesn't know (a link, or one with extended attributes; Flathub's large ones are
     * neither), which Flatpak downloads itself. The checksum covers owner, mode and content, so a
     * wrong or changed download is an [IOException].
     */
    fun unpack(packed: File, repo: File, chmod: (File, mode: Int) -> Unit): Boolean {
        packed.inputStream().buffered().use { input ->
            val data = DataInputStream(input)
            // "(tuuuusa(ayay))": size, owner, group, mode, device, link target, attributes. The last
            // two are empty here, which leaves the target's end and the offset of where it ended.
            if (data.readInt() != HEADER_BYTES) return false
            data.readInt()
            val header = ByteArray(HEADER_BYTES).also(data::readFully)
            val fields = ByteBuffer.wrap(header)
            val size = fields.getLong(0)
            val mode = fields.getInt(16)
            if (mode and S_IFMT != S_IFREG || mode and SPECIAL_BITS != 0 || header[24] != 0.toByte() || header[25] != 25.toByte()) return false

            val digest = MessageDigest.getInstance("SHA-256")
            // The checksum's header is the same without the size.
            digest.update(ByteBuffer.allocate(8).putInt(HEADER_BYTES - 8).array())
            digest.update(header, 8, 17)
            digest.update(17)
            val folder = File(repo, "objects/${checksum.take(2)}").apply { mkdirs() }
            val target = File(folder, "${checksum.drop(2)}.file")
            val unpacking = File(repo, "tmp/flatdroid-$checksum")
            try {
                val inflater = Inflater(true)
                try {
                    // Raw deflate needs a byte after its end.
                    InflaterInputStream(SequenceInputStream(input, ByteArrayInputStream(ByteArray(1))), inflater, BUFFER_BYTES).use { from ->
                        val file = FileOutputStream(unpacking)
                        DigestOutputStream(file, digest).use { to ->
                            from.copyWithProgress(to) { if (it > size) throw IOException("$checksum is larger than it says") }
                            // On the disk before it has its name: after a power cut OSTree would take a cut-off file for the whole one.
                            file.fd.sync()
                        }
                    }
                } finally {
                    inflater.end()
                }
                val found = digest.digest().joinToString("") { "%02x".format(it) }
                if (unpacking.length() != size || found != checksum) throw IOException("$checksum arrived damaged")
                chmod(unpacking, mode and PERMISSIONS)
                // As OSTree leaves them all.
                unpacking.setLastModified(0)
                if (!unpacking.renameTo(target)) throw IOException("Couldn't move $checksum into the repository")
            } finally {
                unpacking.delete()
            }
        }
        return true
    }

    companion object {
        /** In Flatdroid's cache: the file being fetched. */
        const val CACHE_DIR = "large-file"
        const val MAX_BYTES = 2L shl 30
        private const val HEADER_BYTES = 26
        private const val BUFFER_BYTES = 64 * 1024
        private const val S_IFMT = 0xf000
        private const val S_IFREG = 0x8000
        private const val SPECIAL_BITS = 0xe00
        private const val PERMISSIONS = 0x1ff
        private val LOST = Regex("While fetching (https://\\S+/objects/([0-9a-f]{2})/([0-9a-f]{62})\\.filez): \\[\\d+]")

        /** The file whose download [output], a failed command's, ended with. */
        fun lost(output: String): RepoFile? = LOST.findAll(output).lastOrNull()?.let { found ->
            val (url, start, rest) = found.destructured
            RepoFile(url, start + rest).takeIf { FlathubHosts.allows(url) }
        }
    }
}
