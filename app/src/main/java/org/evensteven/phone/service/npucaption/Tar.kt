package org.evensteven.phone.service.npucaption

import java.io.IOException
import java.io.InputStream

/**
 * A small streaming tar reader for the NPU caption pack archives (#834). Only
 * what the unpacker needs: entry names, sizes and a byte copy per entry, with
 * the header checksum verified so a damaged archive is refused before its
 * bytes are trusted. Entries are read sequentially; nothing is buffered whole.
 *
 * Paths are reported as the archive spells them; [TarEntry.safePath] rejects
 * traversal, so callers pin names anyway.
 */
class TarReader(private val input: InputStream) {

    class TarException(message: String) : IOException(message)

    /** One archive member. [size] is the member's byte count in the archive. */
    class TarEntry(
        val name: String,
        val size: Long,
        val type: Char,
        val linkName: String,
    ) {
        /** True for regular files (`0`, `\\0`); directories and links are skipped, not extracted. */
        val isRegular: Boolean get() = type == '0' || type == '\u0000'

        /**
         * The member path with traversal refused: null when it escapes the
         * archive root (absolute, `..`, empty) so callers can refuse it.
         */
        fun safePath(): String? {
            if (name.isEmpty()) return null
            if (name.startsWith('/')) return null
            val segments = name.split('/')
            var depth = 0
            for (segment in segments) {
                when (segment) {
                    "", "." -> Unit
                    ".." -> {
                        depth--
                        if (depth < 0) return null
                    }
                    else -> depth++
                }
            }
            return if (depth == 0) null else name
        }
    }

    private val header = ByteArray(512)
    private var remaining = 0L
    private var entrySize = 0L
    private var entry: TarEntry? = null
    private var eof = false

    /** Reads the next header; null at end of archive. Throws on a bad checksum or truncation. */
    fun nextEntry(): TarEntry? {
        if (eof) return null
        if (entry != null) {
            skip(remaining)
            skip(pad(entrySize))
        }
        if (!fill(header)) {
            eof = true
            return null
        }
        if (header.all { it == 0.toByte() }) {
            eof = true
            return null
        }
        val stored = octal(header, 148, 8)
        var sum = 0L
        for (i in header.indices) sum += if (i in 148..155) 32 else header[i].toInt() and 0xff
        if (stored == null || sum != stored) throw TarException("tar header checksum mismatch")
        val name = ascii(header, 0, 100)
        val prefix = ascii(header, 345, 155)
        val size = octal(header, 124, 12) ?: throw TarException("tar entry size is not octal")
        if (size < 0L) throw TarException("negative tar entry size")
        val type = header[156].toInt().toChar()
        val link = ascii(header, 157, 100)
        val full = if (prefix.isEmpty()) name else "$prefix/$name"
        entry = TarEntry(full, size, type, link)
        remaining = size
        entrySize = size
        return entry
    }

    /** Copies the current entry's remaining bytes to [out]; returns bytes copied. */
    fun copyTo(out: java.io.OutputStream, digest: java.security.MessageDigest? = null): Long {
        val entry = entry ?: throw TarException("no current tar entry")
        if (remaining <= 0L) return 0L
        val buf = ByteArray(1 shl 16)
        var copied = 0L
        while (remaining > 0L) {
            val chunk = minOf(buf.size.toLong(), remaining).toInt()
            val n = readExactly(buf, 0, chunk) ?: throw TarException("truncated tar entry")
            out.write(buf, 0, n)
            digest?.update(buf, 0, n)
            copied += n
            remaining -= n
        }
        return copied
    }

    /** Skips the current entry's remaining bytes (and its padding). */
    fun skipRemaining() {
        skip(remaining)
    }

    private fun pad(bytes: Long): Long = (512 - (bytes % 512)) % 512

    private fun skip(bytes: Long) {
        var left = bytes
        val buf = ByteArray(1 shl 14)
        while (left > 0L) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw TarException("truncated tar stream")
            left -= n
        }
        remaining = 0L
        // Padding to the 512 boundary belongs to the next header read.
    }

    private fun readExactly(buf: ByteArray, off: Int, len: Int): Int? {
        var got = 0
        while (got < len) {
            val n = input.read(buf, off + got, len - got)
            if (n < 0) return if (got == 0) null else got
            got += n
        }
        return got
    }

    private fun fill(buf: ByteArray): Boolean {
        var got = 0
        while (got < buf.size) {
            val n = input.read(buf, got, buf.size - got)
            if (n < 0) break
            got += n
        }
        if (got == 0) return false
        if (got < buf.size) throw TarException("truncated tar header")
        return true
    }

    private fun octal(field: ByteArray, offset: Int, length: Int): Long? {
        val text = field.copyOfRange(offset, offset + length).let { String(it, Charsets.US_ASCII) }
        val trimmed = text.replace("\u0000", "").trim()
        if (trimmed.isEmpty()) return 0L
        if (!trimmed.all { it in '0'..'7' }) return null
        return trimmed.toLongOrNull(8)
    }

    private fun ascii(field: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && end < field.size && field[end] != 0.toByte()) end++
        return String(field.copyOfRange(offset, end), Charsets.US_ASCII)
    }
}
