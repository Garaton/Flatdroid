package com.garathon.flatdroid.viewer.clipboard

/**
 * The image types the clipboard carries between apps and Android: the four that Android's apps
 * and Linux's toolkits both read. An image's type is told by its first bytes ([sniff]), never taken
 * from what the other side says it is.
 */
object ImageTypes {
    const val PNG = "image/png"
    const val JPEG = "image/jpeg"
    const val WEBP = "image/webp"
    const val GIF = "image/gif"

    /** Best first: an app's copy is read in the first of these it offers. */
    val ALL = listOf(PNG, JPEG, WEBP, GIF)

    /** The most bytes an image may have, either way. */
    const val MAX_BYTES = 32 shl 20

    /** The bytes [sniff] looks at. */
    const val HEAD_BYTES = 12

    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0d, 0x0a, 0x1a, 0x0a)
    private val JPEG_MAGIC = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())
    private val GIF87 = "GIF87a".toByteArray()
    private val GIF89 = "GIF89a".toByteArray()
    private val RIFF = "RIFF".toByteArray()
    private val WEBP_MAGIC = "WEBP".toByteArray()

    /** The type of an image starting with [head] (its first [length] bytes): one of [ALL], or null. */
    fun sniff(head: ByteArray, length: Int = head.size): String? = when {
        startsWith(head, length, 0, PNG_MAGIC) -> PNG
        startsWith(head, length, 0, JPEG_MAGIC) -> JPEG
        startsWith(head, length, 0, GIF87) || startsWith(head, length, 0, GIF89) -> GIF
        startsWith(head, length, 0, RIFF) && startsWith(head, length, 8, WEBP_MAGIC) -> WEBP
        else -> null
    }

    /**
     * The types offered to apps for an image on Android's clipboard of [types] (its clip's): those
     * of [ALL] among them, then PNG (made from any image Android decodes) if it isn't. Null when
     * none of [types] is an image.
     */
    fun offered(types: List<String>): List<String>? {
        val images = types.map { it.substringBefore(';').trim().lowercase() }.filter { it.startsWith("image/") }
        if (images.isEmpty()) return null
        return (ALL.filter { it in images } + PNG).distinct()
    }

    /** The type an app's copy offering [types] is read in: the first of [ALL] among them, or null. */
    fun copyType(types: Set<String>): String? = ALL.firstOrNull { it in types }

    /** The file name extension of [type] (one of [ALL]). */
    fun extension(type: String): String? = when (type) {
        PNG -> "png"
        JPEG -> "jpg"
        WEBP -> "webp"
        GIF -> "gif"
        else -> null
    }

    /** The type of a file name [extension] from [extension]. */
    fun ofExtension(extension: String): String? = ALL.firstOrNull { extension(it) == extension }

    private fun startsWith(bytes: ByteArray, length: Int, at: Int, prefix: ByteArray): Boolean {
        if (length < at + prefix.size || bytes.size < at + prefix.size) return false
        return prefix.indices.all { bytes[at + it] == prefix[it] }
    }
}
