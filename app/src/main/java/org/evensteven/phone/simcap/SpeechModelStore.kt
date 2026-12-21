package org.evensteven.phone.simcap

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * The ggml speech model is NOT in the APK or the repo: it is downloaded on the
 * user's explicit tap, verified against a pinned SHA-256, then moved into place
 * atomically. Source: https://huggingface.co/ggerganov/whisper.cpp (MIT).
 */
class SpeechModelStore(private val dir: File, private val spec: Spec = TINY_EN) {
    data class Spec(val fileName: String, val url: String, val sha256: String, val sizeBytes: Long)

    val file: File get() = File(dir, spec.fileName)
    fun isInstalled() = file.isFile && file.length() == spec.sizeBytes

    /** Streams [source] to a .part file, verifies the hash, then renames. A bad download leaves nothing behind. */
    fun install(source: InputStream, onProgress: (Long) -> Unit = {}) {
        dir.mkdirs()
        val part = File(dir, spec.fileName + ".part")
        val md = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            source.use { i -> part.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = i.read(buf); if (n < 0) break
                    o.write(buf, 0, n); md.update(buf, 0, n); total += n; onProgress(total)
                }
            } }
            val got = md.digest().joinToString("") { "%02x".format(it) }
            if (got != spec.sha256) throw IOException("speech model checksum mismatch")
            if (!part.renameTo(file)) throw IOException("cannot move model into place")
        } finally { if (part.exists()) part.delete() }
    }

    companion object {
        /** whisper.cpp tiny.en ggml, 77,704,715 bytes (HF x-linked-etag = sha256). */
        val TINY_EN = Spec(
            "ggml-tiny.en.bin",
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.en.bin",
            "921e4cf8686fdd993dcd081a5da5b6c365bfde1162e72b08d75ac75289920b1f",
            77_704_715L,
        )
    }
}
