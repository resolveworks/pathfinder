package works.resolve.pathfinder.tools.webfetch

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal enum class StillImageFormat(val mimeType: String) {
    JPEG("image/jpeg"),
    PNG("image/png"),
    WEBP("image/webp");

    /** Checks format and animation markers, not whether the image decodes. */
    fun matches(bytes: ByteArray): Boolean = when (this) {
        JPEG -> bytes.size >= 3 && bytes[0] == 0xff.toByte() &&
            bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()

        PNG -> bytes.isStillPng()

        WEBP -> bytes.isStillWebP()
    }

    companion object {
        fun fromMimeType(mimeType: String): StillImageFormat? =
            entries.firstOrNull { it.mimeType == mimeType }
    }
}

private val pngSignature = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
private const val WEBP_ANIMATION_FLAG = 0x02

private fun ByteArray.isStillPng(): Boolean {
    if (size < 33 || pngSignature.indices.any { this[it] != pngSignature[it] }) return false
    val header = ByteBuffer.wrap(this)
    if (header.getInt(8) != 13 || !hasTag(12, "IHDR")) return false
    if (header.getInt(16) <= 0 || header.getInt(20) <= 0) return false

    var offset = 33
    while (size - offset >= 12) {
        val length = header.getInt(offset)
        // Each chunk has a length, type and CRC. Check the length before advancing.
        if (length !in 0..(size - offset - 12)) return false
        val type = offset + 4
        // For APNG, acTL must precede the first IDAT.
        when {
            hasTag(type, "acTL") || hasTag(type, "IEND") || hasTag(type, "IHDR") -> return false
            hasTag(type, "IDAT") -> return true
        }
        offset += 12 + length
    }
    return false
}

private fun ByteArray.isStillWebP(): Boolean {
    if (size < 20 || !hasTag(0, "RIFF") || !hasTag(8, "WEBP")) return false
    val header = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
    if (header.getInt(4) != size - 8) return false

    var offset = 12
    var hasImage = false
    while (offset < size) {
        if (size - offset < 8) return false
        val length = header.getInt(offset + 4)
        val data = offset + 8
        val padding = length and 1
        if (length !in 0..(size - data - padding)) return false
        when {
            hasTag(offset, "VP8X") -> {
                if (offset != 12 || length != 10) return false
                if ((this[data].toInt() and WEBP_ANIMATION_FLAG) != 0) return false
            }

            hasTag(offset, "ANIM") || hasTag(offset, "ANMF") -> return false

            hasTag(offset, "VP8 ") -> {
                if (hasImage || length < 10 || (this[data].toInt() and 1) != 0 ||
                    this[data + 3] != 0x9d.toByte() || this[data + 4] != 0x01.toByte() ||
                    this[data + 5] != 0x2a.toByte()
                ) {
                    return false
                }
                hasImage = true
            }

            hasTag(offset, "VP8L") -> {
                if (hasImage || length < 5 || this[data] != 0x2f.toByte()) return false
                hasImage = true
            }

            offset == 12 -> return false
        }
        offset = data + length + padding
    }
    return hasImage
}

private fun ByteArray.hasTag(offset: Int, tag: String): Boolean {
    for (index in tag.indices) {
        if (this[offset + index] != tag[index].code.toByte()) return false
    }
    return true
}
