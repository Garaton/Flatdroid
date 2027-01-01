package com.garathon.flatdroid.launcher.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.random.Random

class GResourceTest {
    @get:Rule val folder = TemporaryFolder()

    private fun read(bytes: ByteArray): GResource? {
        val file = File(folder.root, "lib.so").apply { writeBytes(bytes) }
        return RandomAccessFile(file, "r").use { GResource.of(it.channel) }
    }

    @Test
    fun readsPlainAndCompressedFiles() {
        val resources = read(elf(BUNDLE))!!
        assertEquals("a { color: #3584e4; }\n", resources.text("$THEME/small.css"))
        val sheet = resources.text("$THEME/gtk-contained.css")!!
        assertTrue(sheet.startsWith("@define-color theme_selected_bg_color #3584e4;\n"))
        assertTrue(sheet.endsWith(".c59 { color: #3584e4; }\n"))
    }

    @Test
    fun aPathIsMatchedWhole() {
        val resources = read(elf(BUNDLE))!!
        for (path in listOf("$THEME/missing.css", "small.css", THEME, "/other$THEME/small.css", "", "/")) assertNull(path, resources.text(path))
    }

    @Test
    fun otherFilesHaveNone() {
        assertNull(read(ByteArray(0)))
        assertNull(read("#!/bin/sh\n".toByteArray()))
        assertNull(read(elf(BUNDLE, section = ".rodata")))
        assertNull(read(elf(BUNDLE).also { it[4] = 1 }))
        assertNull(read(elf(BUNDLE)).let { it?.text("$THEME/none") })
    }

    @Test
    fun brokenFilesNeverThrow() {
        val good = elf(BUNDLE)
        for (size in good.indices step 7) read(good.copyOf(size))?.text("$THEME/gtk-contained.css")
        val random = Random(1)
        repeat(3000) {
            val bad = good.copyOf()
            repeat(1 + random.nextInt(4)) { bad[random.nextInt(bad.size)] = random.nextInt().toByte() }
            read(bad)?.text("$THEME/gtk-contained.css")
            read(bad)?.text("$THEME/small.css")
        }
        assertNotNull(read(good))
    }

    companion object {
        const val THEME = "/org/gtk/libgtk/theme/Adwaita"

        /** glib-compile-resources' output for two stylesheets, the larger one compressed. */
        val BUNDLE: ByteArray = Base64.getDecoder().decode(
            "R1ZhcmlhbnQAAAAAAAAAABgAAAAAAQAAAAAAKAgAAAAAAAAAAwAAAAMAAAADAAAABAAAAAYAAAAGAAAABwAAADiVyvEGAAAAAAEA" +
            "AAgATAAIAQAAEAEAAMjIO7gAAAAAEAEAAAkAdgAgAQAARgEAAED0vwADAAAARgEAAAQATABMAQAAUAEAAEtQkAsEAAAAUAEAAAQA" +
            "TABUAQAAWAEAANS1AgD/////WAEAAAEATABcAQAAYAEAAIzP4RgCAAAAYAEAAAcATABoAQAAbAEAAA7lwwMFAAAAbAEAAAYATAB0" +
            "AQAAeAEAALdY+1oAAAAAeAEAABEAdgCQAQAAkAIAAEFkd2FpdGEvBwAAAAEAAABzbWFsbC5jc3MAAAAAAAAAFgAAAAAAAABhIHsg" +
            "Y29sb3I6ICMzNTg0ZTQ7IH0KAAAodXVheSlndGsvAAAFAAAAb3JnLwIAAAAvAAAAAwAAAGxpYmd0ay8ABgAAAHRoZW1lLwAAAAAA" +
            "AGd0ay1jb250YWluZWQuY3NzAAAAAAAAAC0GAAABAAAAeNp11M1Kw0AUQOF9n2KoG11YvX+1tpu+SWiSMYppIskEBOm7KxVcebaH" +
            "4cLHzNxjm1/ehnzfjP04pfKaz7mac5+bktuq7qrffmOx8+yHVb2UMg7pK9Wn5r2bxmVo92mZ+tv1aZ5zmR8+Nx9Dt747pMtq0zz+" +
            "HLwO2P9NuHaBrtANukMP6FvoT9B30J/JhWASC5GFzEJoIbUQW8gtBBeSK8kV75rkSnIluZJcSa4kV5IryY3kRnLDZ05yI7mR3Ehu" +
            "JDeSG8md5E5yJ7njDye5k9xJ7iR3kjvJg+RB8iB5kDxwuZE8SB4kD5LH//JvgD2q7QAodXVheSk=",
        )

        /** A 64-bit ELF file that holds only [content] in [section]. */
        fun elf(content: ByteArray, section: String = ".gresource.gtk"): ByteArray {
            val names = "\u0000$section\u0000.shstrtab\u0000".toByteArray()
            val namesAt = 64 + content.size
            val headersAt = namesAt + names.size
            val out = ByteBuffer.allocate(headersAt + 3 * 64).order(ByteOrder.LITTLE_ENDIAN)
            out.put(byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1))
            out.putLong(40, headersAt.toLong()).putShort(58, 64).putShort(60, 3).putShort(62, 2)
            out.position(64)
            out.put(content).put(names)
            fun header(index: Int, name: Int, at: Int, size: Int) {
                out.putInt(headersAt + index * 64, name).putLong(headersAt + index * 64 + 24, at.toLong()).putLong(headersAt + index * 64 + 32, size.toLong())
            }
            header(1, 1, 64, content.size)
            header(2, section.length + 2, namesAt, names.size)
            return out.array()
        }
    }
}
