package org.evensteven.phone.lab

import java.io.File
import java.io.FileOutputStream

/**
 * #845: tiny WAV helpers for the lab file audio source.
 *
 * The SDK file player loops whatever file it was given (the mediastreamer
 * start path always sets a loop pause), and the Java API exposes no loop
 * switch. A one-shot session is therefore honoured by swapping in a short
 * silent WAV once the source's own duration has elapsed; [durationMs] reads
 * that duration from the PCM header. Everything is plain JVM code so it can
 * be unit-tested without a device.
 */
object LabWav {

    const val LAB_DIR = "lab-audio"
    private const val SILENCE_NAME = "silence-160ms-8k-mono.wav"
    private const val SILENCE_RATE = 8_000
    private const val SILENCE_MS = 160

    /** PCM WAV duration from its fmt/data chunks, or null when unparseable (e.g. MP3). */
    fun durationMs(file: File): Long? =
        runCatching { parseDurationMs(file.readBytes()) }.getOrNull()

    private fun parseDurationMs(bytes: ByteArray): Long? {
        if (bytes.size < 12 ||
            ascii(bytes, 0, 4) != "RIFF" ||
            ascii(bytes, 8, 4) != "WAVE"
        ) {
            return null
        }
        var byteRate = 0
        var dataSize = 0
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val id = ascii(bytes, offset, 4)
            val size = leInt(bytes, offset + 4)
            val body = offset + 8
            if (size < 0 || body + size > bytes.size) break
            when (id) {
                "fmt " -> if (size >= 12) byteRate = leInt(bytes, body + 8)
                "data" -> {
                    dataSize = size
                    break
                }
            }
            offset = body + size + (size and 1)
        }
        if (byteRate <= 0 || dataSize <= 0) return null
        return dataSize.toLong() * 1000L / byteRate
    }

    /**
     * The silent loop used to end a one-shot source, created on first use
     * under the app files dir (the only root the lab gate accepts).
     */
    fun ensureSilence(filesDir: File): File {
        val dir = File(filesDir, LAB_DIR)
        val file = File(dir, SILENCE_NAME)
        if (file.isFile && file.length() > 0) return file
        dir.mkdirs()
        val samples = SILENCE_RATE * SILENCE_MS / 1000
        val data = ByteArray(samples * 2) // 16-bit mono zeros
        FileOutputStream(file).use { out ->
            out.write(wavHeader(dataSize = data.size, rate = SILENCE_RATE, channels = 1, bits = 16))
            out.write(data)
        }
        return file
    }

    /** Canonical 44-byte PCM WAV header, little-endian. */
    fun wavHeader(dataSize: Int, rate: Int, channels: Int, bits: Int): ByteArray {
        val blockAlign = channels * bits / 8
        val byteRate = rate * blockAlign
        val out = ByteArray(44)
        putAscii(out, 0, "RIFF")
        putInt(out, 4, 36 + dataSize)
        putAscii(out, 8, "WAVE")
        putAscii(out, 12, "fmt ")
        putInt(out, 16, 16)
        putShort(out, 20, 1) // PCM
        putShort(out, 22, channels)
        putInt(out, 24, rate)
        putInt(out, 28, byteRate)
        putShort(out, 32, blockAlign)
        putShort(out, 34, bits)
        putAscii(out, 36, "data")
        putInt(out, 40, dataSize)
        return out
    }

    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String =
        String(bytes, offset, length, Charsets.US_ASCII)

    private fun leInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun putAscii(out: ByteArray, offset: Int, value: String) {
        value.toByteArray(Charsets.US_ASCII).copyInto(out, offset)
    }

    private fun putInt(out: ByteArray, offset: Int, value: Int) {
        out[offset] = (value and 0xFF).toByte()
        out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        out[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        out[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun putShort(out: ByteArray, offset: Int, value: Int) {
        out[offset] = (value and 0xFF).toByte()
        out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }
}
