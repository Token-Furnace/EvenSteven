package org.evensteven.phone.service.npucaption

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Downloads one NPU caption model pack archive, verifies it and unpacks the
 * pinned files into the model directory (#834). The one downloader for both
 * packs: the pack table supplies sizes, hashes and the archive address; resume,
 * cancel, free space, hash checks and the unpack live here once.
 *
 * Pure JVM: the HTTP call is behind [open], so resume, cancel and corruption
 * are unit tested without a network. The archive is streamed: bzip2 and tar are
 * read block by block ([Bzip2InputStream], [TarReader]) with CRC checks, so a
 * corrupt or truncated archive fails before any file is moved into place, and
 * unpacking never starts or continues while a call leases the model.
 */
class NpuModelDownloader(
    private val open: Open,
    private val pack: NpuModelPack,
    private val freeBytes: (File) -> Long = File::getUsableSpace,
    private val accepted: Boolean = true,
    private val create: (File) -> OutputStream = { FileOutputStream(it) },
) {

    /** Writing failed, as opposed to a broken archive. */
    private class WriteFailed(cause: IOException) : IOException(cause)

    private class Checked(private val out: OutputStream) : OutputStream() {
        override fun write(b: Int) = guard { out.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) = guard { out.write(b, off, len) }
        override fun flush() = guard { out.flush() }
        override fun close() = guard { out.close() }

        private inline fun guard(block: () -> Unit) = try {
            block()
        } catch (e: IOException) {
            throw WriteFailed(e)
        }
    }

    class Body(val stream: InputStream, val resumed: Boolean)

    fun interface Open {
        fun open(offset: Long): Body
    }

    sealed interface Outcome {
        data object Ready : Outcome
        data object Cancelled : Outcome
        data class Failed(val reason: Reason) : Outcome
    }

    enum class Reason { NETWORK, NO_SPACE, CORRUPT, STORAGE, IN_CALL, ACCEPTANCE }

    fun download(
        archive: File,
        dir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {},
        onReadying: () -> Unit = {},
    ): Outcome {
        if (NpuCaptionInUse.isInUse(pack.id)) return Outcome.Failed(Reason.IN_CALL)
        if (pack.licence.needsAcceptance && !accepted) return Outcome.Failed(Reason.ACCEPTANCE)
        if (staged(dir, pack)) return Outcome.Ready
        val parent = archive.parentFile ?: archive
        // A folder that does not exist yet reports no free space at all.
        if (!parent.mkdirs() && !parent.isDirectory) return Outcome.Failed(Reason.STORAGE)
        if (freeBytes(parent) < neededSpace(pack)) return Outcome.Failed(Reason.NO_SPACE)
        val fetch = fetchArchive(archive, isCancelled, onProgress, onReadying)
        if (fetch != null) return fetch
        if (isCancelled()) return Outcome.Cancelled
        if (NpuCaptionInUse.isInUse(pack.id)) return Outcome.Failed(Reason.IN_CALL)
        onReadying()
        val unpacked = unpack(archive, dir, isCancelled)
        if (unpacked != null) return unpacked
        archive.delete()
        return Outcome.Ready
    }

    private fun fetchArchive(
        archive: File,
        isCancelled: () -> Boolean,
        onProgress: (Long) -> Unit,
        onReadying: () -> Unit,
    ): Outcome? {
        // Unpacking failed or was cancelled last time: no second download.
        if (archive.length() == pack.archiveBytes) {
            onReadying()
            if (sha256(archive) == pack.archiveSha256) return null
        }
        val part = partFile(archive)
        if (part.length() > pack.archiveBytes) part.delete()
        if (part.length() < pack.archiveBytes) {
            val body = try {
                open.open(part.length())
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
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        if (isCancelled()) return Outcome.Cancelled
                        val n = try {
                            input.read(buf)
                        } catch (_: IOException) {
                            return stopped(isCancelled)
                        }
                        if (n < 0) break
                        written += n
                        if (written > pack.archiveBytes) break
                        try {
                            out.write(buf, 0, n)
                        } catch (_: IOException) {
                            return Outcome.Failed(Reason.STORAGE)
                        }
                        onProgress(written)
                    }
                    if (written < pack.archiveBytes) return Outcome.Failed(Reason.NETWORK)
                    if (written > pack.archiveBytes) {
                        part.delete()
                        return Outcome.Failed(Reason.CORRUPT)
                    }
                }
            }
        }
        // Right size: verify the whole archive before unpacking, resumed or not.
        onReadying()
        if (sha256(part) != pack.archiveSha256) {
            part.delete()
            return Outcome.Failed(Reason.CORRUPT)
        }
        if (!part.renameTo(archive)) return Outcome.Failed(Reason.STORAGE)
        return null
    }

    private fun unpack(archive: File, dir: File, isCancelled: () -> Boolean): Outcome? {
        val stage = stageDir(dir, pack)
        stage.deleteRecursively()
        if (!stage.mkdirs()) return Outcome.Failed(Reason.STORAGE)
        try {
            FileInputStream(archive).use { input ->
                Bzip2InputStream(input).use { dec ->
                    val tar = TarReader(dec)
                    while (true) {
                        if (isCancelled()) return Outcome.Cancelled
                        val entry = tar.nextEntry() ?: break
                        // The published archives wrap everything in one folder.
                        val inFolder = entry.name.removePrefix("./").substringAfter('/')
                        val pinned = pack.files.firstOrNull { it.name == entry.name || it.name == inFolder }
                        if (pinned == null || !entry.isRegular || entry.safePath() == null ||
                            entry.size != pinned.bytes
                        ) {
                            tar.skipRemaining()
                            continue
                        }
                        val out = File(stage, pinned.name)
                        val digest = MessageDigest.getInstance("SHA-256")
                        Checked(create(out)).use { os ->
                            if (tar.copyTo(os, digest) != entry.size) {
                                return Outcome.Failed(Reason.CORRUPT)
                            }
                        }
                        if (digest.digest().joinToString("") { "%02x".format(it) } != pinned.sha256) {
                            stage.deleteRecursively()
                            return Outcome.Failed(Reason.CORRUPT)
                        }
                    }
                }
            }
        } catch (_: WriteFailed) {
            // Ask before the half-written files are removed.
            val full = freeBytes(stage) < FULL_BYTES
            stage.deleteRecursively()
            return Outcome.Failed(if (full) Reason.NO_SPACE else Reason.STORAGE)
        } catch (_: IOException) {
            stage.deleteRecursively()
            return Outcome.Failed(Reason.CORRUPT)
        }
        if (pack.files.any { !File(stage, it.name).isFile }) {
            stage.deleteRecursively()
            return Outcome.Failed(Reason.CORRUPT)
        }
        return try {
            File(stage, ".staged").writeText(pack.id)
            swapIn(stage, dir)
        } catch (_: IOException) {
            stage.deleteRecursively()
            Outcome.Failed(Reason.STORAGE)
        }
    }

    /**
     * Puts the checked files in place. Same lock as a call taking the model:
     * a call that started while the archive was unpacked keeps its files.
     */
    private fun swapIn(stage: File, dir: File): Outcome? {
        var moved = false
        val free = NpuCaptionInUse.guardedDelete(pack.id) {
            dir.deleteRecursively()
            moved = stage.renameTo(dir)
        }
        if (free && moved) return null
        stage.deleteRecursively()
        return Outcome.Failed(if (free) Reason.STORAGE else Reason.IN_CALL)
    }

    companion object {
        internal fun partFile(archive: File) = File(archive.parentFile, archive.name + ".part")

        internal fun stageDir(dir: File, pack: NpuModelPack) = File(dir.parentFile, ".npu-stage-${pack.id}")

        fun staged(dir: File, pack: NpuModelPack): Boolean {
            val sentinel = File(dir, ".staged")
            if (!sentinel.isFile || sentinel.readText() != pack.id) return false
            return pack.files.all { f -> File(dir, f.name).length() == f.bytes }
        }

        /**
         * Space needed before the download starts: the archive plus the unpacked model plus a
         * small reserve, so it depends on the pack. The 443 MB caption packs still need about
         * 1.1 GB; the 104 MB voicemail model about 0.3 GB, so small phones can take it.
         */
        internal fun neededSpace(pack: NpuModelPack): Long =
            pack.archiveBytes + pack.storedBytes + RESERVE_BYTES

        /** Slack for temporary files and the file system; small relative to any model. */
        private const val RESERVE_BYTES = 32 * 1024 * 1024

        /** Less than this left after a failed write: the phone is full. */
        private const val FULL_BYTES = 10_000_000L
    }

    private fun stopped(isCancelled: () -> Boolean): Outcome? =
        if (isCancelled()) Outcome.Cancelled else Outcome.Failed(Reason.NETWORK)

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
