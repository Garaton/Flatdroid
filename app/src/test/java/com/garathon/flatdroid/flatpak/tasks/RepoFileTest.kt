package com.garathon.flatdroid.flatpak.tasks

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RepoFileTest {
    @get:Rule val tmp = TemporaryFolder()

    private val content = "hello from ostree\n".toByteArray()
    /** What `ostree checksum` says of [content], owned by root, mode 0755. */
    private val checksum = "69735b182d6f344adead923389ec78205c1573459c86e0238f9f263b05c0fe79"

    private fun packed(mode: Int = 0x81ed, body: ByteArray = content, link: String = ""): File {
        val out = ByteArrayOutputStream()
        val header = ByteBuffer.allocate(26 + link.length)
        header.putLong(body.size.toLong()).putInt(0).putInt(0).putInt(mode).putInt(0).put(link.toByteArray()).put(0).put((25 + link.length).toByte())
        out.write(ByteBuffer.allocate(8).putInt(header.capacity()).array())
        out.write(header.array())
        DeflaterOutputStream(out, Deflater(9, true)).use { it.write(body) }
        return tmp.newFile().apply { writeBytes(out.toByteArray()) }
    }

    private fun repo() = tmp.newFolder().also { File(it, "tmp").mkdirs() }

    @Test
    fun theFileFlatpakLostIsReadFromItsLastError() {
        val url = "https://dl.flathub.org/repo/objects/${checksum.take(2)}/${checksum.drop(2)}.filez"
        val said = "error: Failed to install org.example.App: While pulling app/org.example.App/aarch64/stable from remote flathub: While fetching $url: [55] Failed sending data to the peer"
        assertEquals(RepoFile(url, checksum), RepoFile.lost("Installing 1/3…\n$said\n"))
        assertNull(RepoFile.lost("While fetching https://dl.flathub.org/repo/summary.idx: [6] Could not resolve host"))
        assertNull(RepoFile.lost(said.replace("dl.flathub.org", "example.org")))
    }

    @Test
    fun aBrokenBundleIsReplacedByItsFiles() {
        val said = "While fetching https://dl.flathub.org/repo/deltas/Iy/LrJbAB/0: [56] Failure when receiving data from the peer"
        assertTrue(FlatpakCommands.lostBundle("error: Failed to install org.example.App: $said"))
        assertFalse(FlatpakCommands.lostBundle("While fetching https://dl.flathub.org/repo/objects/b3/27.filez: [56] Failure"))
        assertNull(RepoFile.lost(said))
        assertEquals(
            listOf(FlatpakCommands.FLATPAK, "--user", "install", "--no-static-deltas", "-y", "flathub", "org.kde.kcalc"),
            FlatpakCommands.withoutBundles(FlatpakCommands.install(listOf("org.kde.kcalc"))),
        )
        assertEquals(listOf(FlatpakCommands.FLATPAK, "--user", "update", "--no-static-deltas", "-y"), FlatpakCommands.withoutBundles(FlatpakCommands.update))
        assertEquals(FlatpakCommands.uninstallUnused, FlatpakCommands.withoutBundles(FlatpakCommands.uninstallUnused))
    }

    @Test
    fun aFileGoesIntoTheRepositoryUnderItsChecksum() {
        val repo = repo()
        var mode = 0
        assertTrue(RepoFile("", checksum).unpack(packed(), repo) { _, m -> mode = m })
        assertArrayEquals(content, File(repo, "objects/${checksum.take(2)}/${checksum.drop(2)}.file").readBytes())
        assertEquals(0x1ed, mode)
        assertEquals(emptyList<String>(), File(repo, "tmp").list()!!.toList())
    }

    @Test
    fun aDamagedOneDoesNot() {
        val repo = repo()
        for (wrong in listOf(packed(body = "something else....\n".toByteArray()), packed(mode = 0x81a4))) {
            assertThrows(IOException::class.java) { RepoFile("", checksum).unpack(wrong, repo) { _, _ -> } }
        }
        assertEquals(emptyList<String>(), File(repo, "objects/${checksum.take(2)}").list()!!.toList())
    }

    @Test
    fun linksAreLeftToFlatpak() {
        assertFalse(RepoFile("", checksum).unpack(packed(mode = 0xa1ff, body = ByteArray(0), link = "../lib"), repo()) { _, _ -> })
        assertFalse(RepoFile("", checksum).unpack(packed(mode = 0x89ed), repo()) { _, _ -> })
    }
}
