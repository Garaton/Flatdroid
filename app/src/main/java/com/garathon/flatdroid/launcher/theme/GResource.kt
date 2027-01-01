package com.garathon.flatdroid.launcher.theme

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.Inflater

/**
 * Reads files that a library carries as GLib resources: each bundle is an ELF section
 * (`.gresource.<name>`) in GVDB format. The library is an app's or a runtime's, so nothing in it is
 * trusted: every offset and size is checked, and a broken file gives null.
 */
class GResource private constructor(private val bundles: List<ByteBuffer>) {

    /** The resource at [path] as text; null when no bundle has it. */
    fun text(path: String): String? = bundles.firstNotNullOfOrNull { bundle ->
        runCatching { find(bundle, path)?.let(::content) }.getOrNull()
    }?.toString(Charsets.UTF_8)

    /** The value stored under [path] in [bundle]'s root table. */
    private fun find(bundle: ByteBuffer, path: String): ByteBuffer? {
        if (bundle.limit() < HEADER_SIZE || bundle.getInt(0) != SIGNATURE_0 || bundle.getInt(4) != SIGNATURE_1) return null
        val table = bundle.part(bundle.getInt(16), bundle.getInt(20)) ?: return null
        val bloomWords = table.getInt(0) and BLOOM_MASK
        val buckets = table.getInt(4)
        val items = 8L + 4L * bloomWords + 4L * (buckets.toLong() and 0xFFFFFFFFL)
        if (items > table.limit()) return null
        val first = items.toInt()
        val count = (table.limit() - first) / ITEM_SIZE
        for (i in 0 until count) {
            val item = first + i * ITEM_SIZE
            if (table.get(item + 14) != VALUE_TYPE || !isNamed(bundle, table, first, count, i, path)) continue
            return bundle.part(table.getInt(item + 16), table.getInt(item + 20))
        }
        return null
    }

    /** Item [index]'s key is [path]: each item holds the end of its key, its parent what comes before. */
    private fun isNamed(bundle: ByteBuffer, table: ByteBuffer, first: Int, count: Int, index: Int, path: String): Boolean {
        var item = index
        var end = path.length
        repeat(MAX_DEPTH) {
            val at = first + item * ITEM_SIZE
            val start = table.getInt(at + 8)
            val size = table.getShort(at + 12).toInt() and 0xFFFF
            if (size > end || start < 0 || start > bundle.limit() - size) return false
            for (i in 0 until size) if (bundle.get(start + i) != path[end - size + i].code.toByte()) return false
            end -= size
            item = table.getInt(at + 4)
            if (item == NO_PARENT) return end == 0
            if (item !in 0 until count) return false
        }
        return false
    }

    /** A value is a variant of type `(uuay)`: the size, the flags and the bytes, then the type's name. */
    private fun content(value: ByteBuffer): ByteArray? {
        val end = value.limit() - TYPE.size
        if (end < 8 || TYPE.indices.any { value.get(end + it) != TYPE[it] }) return null
        val size = value.getInt(0)
        if (size !in 0..MAX_CONTENT) return null
        val data = ByteArray(end - 8).also { value.duplicate().apply { position(8) }.get(it) }
        if (value.getInt(4) and COMPRESSED == 0) return data.takeIf { it.size >= size }?.copyOf(size)
        val inflater = Inflater()
        try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream(size)
            val buffer = ByteArray(16 * 1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer)
                if (n == 0 || out.size() + n > size) return null
                out.write(buffer, 0, n)
            }
            return out.toByteArray().takeIf { it.size == size }
        } finally {
            inflater.end()
        }
    }

    companion object {
        private const val SECTION_PREFIX = ".gresource."
        private const val ELF_MAGIC = 0x464C457F
        private const val CLASS_64_LITTLE = 0x0102.toShort()
        private const val ELF_HEADER_SIZE = 64
        private const val SECTION_HEADER_SIZE = 64
        private const val MAX_SECTIONS = 512
        private const val MAX_NAMES = 64 * 1024
        private const val MAX_BUNDLE = 16 * 1024 * 1024

        /** "GVariant", in two little-endian numbers. */
        private const val SIGNATURE_0 = 0x72615647
        private const val SIGNATURE_1 = 0x746E6169
        private const val HEADER_SIZE = 24
        private const val ITEM_SIZE = 24
        private const val BLOOM_MASK = (1 shl 27) - 1
        private const val VALUE_TYPE = 'v'.code.toByte()
        private const val NO_PARENT = -1
        private const val MAX_DEPTH = 32
        private val TYPE = "\u0000(uuay)".toByteArray()
        private const val COMPRESSED = 1
        private const val MAX_CONTENT = 4 * 1024 * 1024

        /** The resources of the 64-bit ELF file [library]; null when it isn't one or has none. */
        fun of(library: FileChannel): GResource? = runCatching {
            val header = library.read(0, ELF_HEADER_SIZE) ?: return null
            if (header.getInt(0) != ELF_MAGIC || header.getShort(4) != CLASS_64_LITTLE) return null
            val size = header.getShort(58).toInt() and 0xFFFF
            val count = header.getShort(60).toInt() and 0xFFFF
            val namesIndex = header.getShort(62).toInt() and 0xFFFF
            if (size != SECTION_HEADER_SIZE || count !in 1..MAX_SECTIONS || namesIndex >= count) return null
            val sections = library.read(header.getLong(40), count * SECTION_HEADER_SIZE) ?: return null
            fun section(index: Int, limit: Int): ByteBuffer? {
                val at = index * SECTION_HEADER_SIZE
                val length = sections.getLong(at + 32)
                return if (length in 1..limit) library.read(sections.getLong(at + 24), length.toInt()) else null
            }
            val names = section(namesIndex, MAX_NAMES) ?: return null
            val bundles = (0 until count).filter { names.startsWith(sections.getInt(it * SECTION_HEADER_SIZE), SECTION_PREFIX) }
                .mapNotNull { section(it, MAX_BUNDLE) }
            if (bundles.isEmpty()) null else GResource(bundles)
        }.getOrNull()

        private fun FileChannel.read(offset: Long, size: Int): ByteBuffer? {
            if (offset < 0 || offset > size() - size) return null
            val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            while (buffer.hasRemaining()) if (read(buffer, offset + buffer.position()) < 0) return null
            buffer.flip()
            return buffer
        }

        private fun ByteBuffer.startsWith(at: Int, text: String): Boolean =
            at >= 0 && at <= limit() - text.length && text.indices.all { get(at + it) == text[it].code.toByte() }

        private fun ByteBuffer.part(start: Int, end: Int): ByteBuffer? {
            if (start < 0 || end < start || end > limit()) return null
            return duplicate().apply { position(start); limit(end) }.slice().order(ByteOrder.LITTLE_ENDIAN)
        }
    }
}
