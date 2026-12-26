package org.evensteven.phone.messaging.attachwarn

import java.util.Locale

/**
 * PROVIDER-REJECT slice D trigger precision (#757 TRIGGER PRECISION): type/size are detected
 * from CONTENT (magic bytes / media metadata), never from the filename extension or the
 * picker's declared type. Pure bytes in, canonical mime out; null when the content is not
 * recognized.
 */
fun detectAttachmentType(bytes: ByteArray): String? {
    if (bytes.isEmpty()) return null
    val head = bytes.copyOfRange(0, minOf(16, bytes.size))
    val textHead = head.decodeToString().take(8)
    return when {
        bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> "image/jpeg"
        bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() -> "image/png"
        textHead.startsWith("GIF8") -> "image/gif"
        bytes[0] == 0x42.toByte() && bytes[1] == 0x4D.toByte() -> "image/bmp"
        bytes.size >= 12 && bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() &&
            bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() &&
            bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte() &&
            bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte() -> "image/webp"
        bytes.size >= 12 && bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() &&
            bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() &&
            bytes[8] == 0x57.toByte() && bytes[9] == 0x41.toByte() &&
            bytes[10] == 0x56.toByte() && bytes[11] == 0x45.toByte() -> "audio/wav"
        bytes.size >= 4 && bytes[0] == 0x49.toByte() && bytes[1] == 0x44.toByte() && bytes[2] == 0x33.toByte() -> "audio/mpeg"
        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && (bytes[1].toInt() and 0xE0) == 0xE0 -> "audio/mpeg"
        textHead.startsWith("OggS") -> "audio/ogg"
        textHead.startsWith("#!AMR") -> "audio/amr"
        textHead.startsWith("fLaC") -> "audio/flac"
        bytes.size >= 4 && bytes[0] == 0x4D.toByte() && bytes[1] == 0x54.toByte() &&
            bytes[2] == 0x68.toByte() && bytes[3] == 0x64.toByte() -> "audio/midi"
        bytes.size >= 8 && bytes[4] == 0x66.toByte() && bytes[5] == 0x74.toByte() &&
            bytes[6] == 0x79.toByte() && bytes[7] == 0x70.toByte() -> ftypType(bytes)
        else -> null
    }
}

/** ISO base media file: the brand in the ftyp box decides (mp4 / m4a / 3gp families). */
private fun ftypType(bytes: ByteArray): String {
    if (bytes.size < 16) return "video/mp4"
    val brand = bytes.copyOfRange(8, 16).decodeToString().trimEnd { it == 0.toChar() }.lowercase(Locale.ROOT)
    return when {
        brand.startsWith("3gp") || brand.startsWith("3g2") -> "video/3gpp"
        brand.contains("m4a") || brand.startsWith("m4b") -> "audio/mp4"
        else -> "video/mp4"
    }
}
