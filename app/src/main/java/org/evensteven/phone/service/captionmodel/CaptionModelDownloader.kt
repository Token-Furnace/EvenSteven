package org.evensteven.phone.service.captionmodel

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Fetches the pinned files of one caption model pack into its model
 * directory (#834). This is the one downloader for every pack (Moonshine and
 * Nemotron): the pack only supplies its [hashes] and [sizes] through
 * [CaptionModelPackSpec]; resume, cancel, free-space and hash checks live
 * here once.
 *
 * Release APKs carry an engine but not the model, so the user downloads it
 * once, from settings, never during a call. Pure JVM: the HTTP call is behind
 * [open], so resume, cancel and verification are unit tested without a network.
 *
 * Every file is checked against its pinned SHA-256 before it gets its real
 * name, so a truncated or changed file on the server can never reach the
 * engine. An interrupted file stays as `<name>.part` and the next run
 * continues it.
 */
class CaptionModelDownloader(
    private val open: Open,
    private val hashes: Map<String, String>,
    private val sizes: Map<String, Long>,
    private val freeBytes: (File) -> Long = File::getUsableSpace,
) {
    /** One HTTP answer. [resumed] is true only when the server honoured the offset (206). */
    class Body(val stream: InputStream, val resumed: Boolean)

    fun interface Open {
        /** Opens [name] from byte [offset]; throws [IOException] on any failure. */
        fun open(name: String, offset: Long): Body
    }

    sealed interface Outcome {
        data object Ready : Outcome
        data object Cancelled : Outcome
        data class Failed(val reason: Reason) : Outcome
    }

    enum class Reason { NETWORK, NO_SPACE, CORRUPT, STORAGE }

    val totalBytes: Long = sizes.values.sum()

    fun download(
        dir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {},
    ): Outcome {
        val stager = CaptionModelStager(hashes)
        if (stager.isStaged(dir)) return Outcome.Ready
        if (!dir.isDirectory && !dir.mkdirs()) return Outcome.Failed(Reason.STORAGE)

        val missing = hashes.keys.filterNot { File(dir, it).length() == sizes.getValue(it) }
        val needed = missing.sumOf { sizes.getValue(it) - partFile(dir, it).length() }
        if (freeBytes(dir) < needed + SPACE_MARGIN) return Outcome.Failed(Reason.NO_SPACE)

        var done = totalBytes - missing.sumOf { sizes.getValue(it) }
        for (name in missing) {
            val before = done
            val failure = fetch(dir, name, isCancelled) { onProgress(before + it) }
            if (failure != null) return failure
            done += sizes.getValue(name)
        }
        if (isCancelled()) return Outcome.Cancelled
        // The stager re-checks every hash and writes the sentinel the engine trusts.
        return when (stager.stage(open = { null }, targetDir = dir)) {
            is CaptionModelStager.Outcome.Ready -> Outcome.Ready
            is CaptionModelStager.Outcome.Failed -> {
                // Right size but wrong content: drop it so a retry starts clean.
                missingOrBad(dir).forEach { File(dir, it).delete() }
                Outcome.Failed(Reason.CORRUPT)
            }
        }
    }

    private fun fetch(
        dir: File,
        name: String,
        isCancelled: () -> Boolean,
        onProgress: (Long) -> Unit,
    ): Outcome? {
        val part = partFile(dir, name)
        val size = sizes.getValue(name)
        if (part.length() > size) part.delete()
        if (part.length() < size) {
            val body = try {
                open.open(name, part.length())
            } catch (_: IOException) {
                return stopped(isCancelled)
            }
            body.stream.use { input ->
                var written = if (body.resumed) part.length() else 0L
                val out = try {
                    FileOutputStream(part, body.resumed)
                } catch (_: IOException) {
                    return Outcome.Failed(Reason.STORAGE)
                }
                out.use {
                    val buf = ByteArray(BUFFER)
                    while (true) {
                        if (isCancelled()) return Outcome.Cancelled
                        val n = try {
                            input.read(buf)
                        } catch (_: IOException) {
                            return stopped(isCancelled)
                        }
                        if (n < 0) break
                        written += n
                        // Never store more than the pinned size, whatever the server sends.
                        if (written > size) break
                        try {
                            out.write(buf, 0, n)
                        } catch (_: IOException) {
                            return Outcome.Failed(Reason.STORAGE)
                        }
                        onProgress(written)
                    }
                }
                if (written < size) return Outcome.Failed(Reason.NETWORK)
                if (written > size) {
                    part.delete()
                    return Outcome.Failed(Reason.CORRUPT)
                }
            }
        }
        if (sha256(part) != hashes.getValue(name)) {
            part.delete()
            return Outcome.Failed(Reason.CORRUPT)
        }
        val target = File(dir, name)
        target.delete()
        return if (part.renameTo(target)) null else Outcome.Failed(Reason.STORAGE)
    }

    /** Cancel closes the connection, so the error it causes is not a network failure. */
    private fun stopped(isCancelled: () -> Boolean): Outcome =
        if (isCancelled()) Outcome.Cancelled else Outcome.Failed(Reason.NETWORK)

    private fun missingOrBad(dir: File): List<String> =
        hashes.keys.filter { name ->
            val file = File(dir, name)
            !file.isFile || sha256(file) != hashes.getValue(name)
        }

    private fun partFile(dir: File, name: String) = File(dir, "$name.part")

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(BUFFER)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val BUFFER = 1 shl 16
        const val SPACE_MARGIN = 50L * 1024 * 1024
    }
}
