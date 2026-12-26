package org.evensteven.flightrecorder

import java.io.File
import java.nio.channels.FileChannel

/**
 * Hands out event sequence numbers (issue #744 slice 1, spec B.2).
 *
 * `seq` is strictly increasing per install, persisted and never reused: the
 * provider is the single owner of the counter. [next] must never return the
 * same value twice on one install, even across process restarts.
 */
interface SequenceStore {
    fun next(): Long
}

/**
 * File-backed [SequenceStore]: one counter persisted beside the segments so a
 * restart never reuses a sequence number. The incremented value is written
 * (atomic replace) BEFORE it is handed out, so a crash between write and use
 * still cannot reuse it.
 */
class FileSequenceStore(private val file: File) : SequenceStore {

    private var current: Long = readCurrent()

    private fun readCurrent(): Long {
        if (!file.exists()) return 0L
        val text = try {
            file.readText().trim()
        } catch (e: Exception) {
            throw IllegalStateException("flightrecorder seq store unreadable: ${file.path}", e)
        }
        // Only a MISSING file starts at 0: an empty file is corrupt (a torn write),
        // re-homing from it would re-hand out sequence numbers already persisted
        // in fsynced segments (spec B.2 never reused).
        if (text.isEmpty()) throw IllegalStateException("flightrecorder seq store empty: ${file.path}")
        return text.toLongOrNull()
            ?: throw IllegalStateException("flightrecorder seq store corrupt: ${file.path}")
    }

    @Synchronized
    override fun next(): Long {
        val next = current + 1L
        writeCurrent(next)
        current = next
        return next
    }

    /**
     * Power-loss-safe persist (spec B.2 persisted; never reused): the tmp file is
     * fsynced BEFORE the rename so its blocks survive, and the directory is fsynced
     * AFTER the rename so the rename itself survives. Without both, a power cut can
     * revert the file and re-hand out sequence numbers already on disk.
     */
    private fun writeCurrent(value: Long) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(value.toString())
        sync(tmp)
        syncDir(file.parentFile) // the tmp entry itself survives until the rename
        if (!tmp.renameTo(file)) {
            throw IllegalStateException("flightrecorder seq store write failed: ${file.path}")
        }
        sync(file)
        syncDir(file.parentFile)
    }

    private fun sync(f: File) {
        runCatching {
            FileChannel.open(f.toPath(), java.nio.file.StandardOpenOption.WRITE).use { it.force(true) }
        }
    }

    private fun syncDir(dir: File?) {
        if (dir == null) return
        runCatching {
            FileChannel.open(dir.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
        }
    }
}
