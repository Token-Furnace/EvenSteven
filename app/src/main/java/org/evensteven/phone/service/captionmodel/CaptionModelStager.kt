package org.evensteven.phone.service.captionmodel

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * Stages the pinned files of one caption model pack (from a bundle - APK
 * assets in the app, a fake opener in tests - or from the files a download
 * already fetched and verified) into a filesystem directory with SHA-256
 * verification and an atomic sentinel (#834, DESIGN-B 4). This is the one
 * stager for every pack; the pack only supplies its expected hashes.
 *
 * Pure JVM - no Android imports - so the copy/verify/atomicity logic is unit
 * tested with a fake asset source. The ORT session takes a filesystem path
 * (a 147 MB graph as byte[] is impractical), so the models must physically
 * live in filesDir before the transcriber loads them.
 *
 * Nothing here downloads: a missing file is a typed failure, never a fetch.
 * The user-started download is [CaptionModelDownloader].
 *
 * Crash safety: each file is copied to a temp name in the same directory,
 * hashed while copying, and only renamed into place when the hash matches.
 * The sentinel is written last, also via temp + rename, so a partial staging
 * is never trusted: the next run re-verifies and recopies what is missing.
 */
class CaptionModelStager(
    private val expectedHashes: Map<String, String>,
) {

    sealed interface Outcome {
        /** All files present and verified. [copied] were (re)staged this run. */
        data class Ready(val copied: List<String>, val verified: List<String>) : Outcome

        /** Staging failed; [reason] is category/file-level, never file content. */
        data class Failed(val reason: String) : Outcome
    }

    /**
     * Ensures [targetDir] holds every expected file with its pinned hash.
     * [open] returns the bundled bytes for a name or null when the bundle
     * does not contain it.
     */
    fun stage(open: (String) -> InputStream?, targetDir: File): Outcome {
        if (!targetDir.isDirectory && !targetDir.mkdirs()) {
            return Outcome.Failed("cannot create model dir")
        }
        val sentinel = File(targetDir, SENTINEL)
        if (isSentinelValid(sentinel, targetDir)) {
            return Outcome.Ready(copied = emptyList(), verified = expectedHashes.keys.toList())
        }
        val copied = ArrayList<String>()
        val verified = ArrayList<String>()
        val sentinelLines = ArrayList<String>()
        for ((name, expected) in expectedHashes) {
            val target = File(targetDir, name)
            if (target.isFile && sha256Of(target) == expected) {
                verified.add(name)
                sentinelLines.add(line(expected, target.length(), name))
                continue
            }
            val stream = open(name)
                ?: return Outcome.Failed("model file not bundled: $name")
            val tmp = File(targetDir, "$name.tmp")
            val actual = try {
                tmp.outputStream().use { out -> copyHashing(stream, out) }
            } finally {
                runCatching { stream.close() }
            }
            if (actual != expected) {
                tmp.delete()
                return Outcome.Failed("model file hash mismatch: $name")
            }
            if (!tmp.renameTo(target)) {
                // Some filesystems refuse to rename over an existing file.
                target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    return Outcome.Failed("cannot move model file into place: $name")
                }
            }
            copied.add(name)
            sentinelLines.add(line(expected, target.length(), name))
        }
        writeSentinel(sentinel, sentinelLines)
        return Outcome.Ready(copied = copied, verified = verified)
    }

    /**
     * True when [targetDir] already holds the verified sentinel for the
     * expected manifest (cheap check: sentinel hashes and file sizes).
     */
    fun isStaged(targetDir: File): Boolean =
        isSentinelValid(File(targetDir, SENTINEL), targetDir)

    private fun line(sha: String, size: Long, name: String): String = "$SENTINEL_VERSION $sha $size $name"

    /**
     * The sentinel is trusted only when it names exactly the expected files
     * with the expected hashes and every file still has the recorded size
     * (full hashes are re-checked whenever it does not match).
     */
    private fun isSentinelValid(sentinel: File, dir: File): Boolean {
        if (!sentinel.isFile) return false
        val recorded = HashMap<String, Pair<String, Long>>()
        for (raw in sentinel.readLines()) {
            val parts = raw.trim().split(" ")
            if (parts.size != 4 || parts[0] != SENTINEL_VERSION) return false
            recorded[parts[3]] = parts[1] to (parts[2].toLongOrNull() ?: return false)
        }
        if (recorded.keys != expectedHashes.keys) return false
        for ((name, expected) in expectedHashes) {
            val (sha, size) = recorded[name] ?: return false
            if (sha != expected) return false
            val file = File(dir, name)
            if (!file.isFile || file.length() != size) return false
        }
        return true
    }

    private fun writeSentinel(sentinel: File, lines: List<String>) {
        val tmp = File(sentinel.parentFile, "$SENTINEL.tmp")
        tmp.writeText(lines.joinToString("\n", postfix = "\n"))
        if (!tmp.renameTo(sentinel)) {
            sentinel.delete()
            tmp.renameTo(sentinel)
        }
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return hex(digest.digest())
    }

    private fun copyHashing(input: InputStream, out: java.io.OutputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 20)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
            out.write(buf, 0, n)
        }
        return hex(digest.digest())
    }

    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return out.toString()
    }

    private companion object {
        const val SENTINEL_VERSION = "v1"
        const val SENTINEL = ".staged"
        const val HEX = "0123456789abcdef"
    }
}
