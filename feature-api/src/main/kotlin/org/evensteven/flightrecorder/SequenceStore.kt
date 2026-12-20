package org.evensteven.flightrecorder

import java.io.File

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
        if (text.isEmpty()) return 0L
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

    private fun writeCurrent(value: Long) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(value.toString())
        if (!tmp.renameTo(file)) {
            throw IllegalStateException("flightrecorder seq store write failed: ${file.path}")
        }
    }
}
