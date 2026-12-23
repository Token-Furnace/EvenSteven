package org.evensteven.phone.service

import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import org.evensteven.phone.data.NearWriteUpQueue
import org.evensteven.phone.data.PendingNearAudio
import org.evensteven.phone.model.CaptionDirection

/** The key of the saved audio. */
internal fun interface NearAudioKey {
    /**
     * Null when there is no usable key. A lost key is only replaced with
     * [mayReplace]: the Keystore can also fail for a moment, and audio that
     * waits under the old key must not be given up for that.
     */
    fun load(mayReplace: Boolean): ByteArray?
}

/**
 * Saved sides as encrypted files in [dir] (#834). A file belongs to a call
 * being recorded in this process or to a pending entry of [queue]; [sweep]
 * deletes every other one. Never throws into the call.
 */
internal class NearAudioFiles(
    private val dir: File,
    private val key: NearAudioKey,
    private val queue: NearWriteUpQueue,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val freeBytes: () -> Long = { dir.usableSpace },
    private val maxBytes: Long = MAX_BYTES,
    private val onQueued: () -> Unit,
) : NearAudioStore {
    private val recording = ConcurrentHashMap<String, Writer>()

    override fun open(callKey: String, side: CaptionDirection): NearAudioWriter? {
        val id = UUID.randomUUID().toString()
        return try {
            // Before the folder is made: a folder without a key means a lost key.
            val storeKey = key.load(mayReplace = files().isEmpty())
            if (storeKey == null || !(dir.isDirectory || dir.mkdirs()) || !hasRoom()) return null
            // Registered first, so that a sweep never sees the file without its writer.
            Writer(id, storeKey, side).also {
                recording[id] = it
                it.start()
            }
        } catch (_: Exception) {
            recording.remove(id)
            delete(id)
            null
        }
    }

    private fun file(audioId: String) = File(dir, audioId + SUFFIX)

    private fun files(): List<File> = dir.listFiles { file -> file.name.endsWith(SUFFIX) }.orEmpty().toList()

    private fun hasRoom(): Boolean =
        files().sumOf { it.length() } + NearAudioFormat.MAX_FRAME_BYTES <= maxBytes && freeBytes() >= MIN_FREE_BYTES

    fun isRecording(audioId: String): Boolean = recording.containsKey(audioId)

    fun exists(audioId: String): Boolean = file(audioId).exists()

    fun delete(audioId: String) {
        file(audioId).delete()
    }

    /** Also ends what is being recorded now; those calls go on without it. */
    fun deleteAll() {
        recording.values.toList().forEach { it.discard() }
        files().forEach { it.delete() }
    }

    /** Throws when the file cannot be read; null when there is no key right now. */
    fun read(entry: PendingNearAudio): NearAudioFileReader? =
        key.load(mayReplace = false)?.let { NearAudioFileReader(file(entry.audioId), it, closedProperly = entry.endMs != null) }

    /** Deletes audio that no call owns: the app was killed in the call, or the call was deleted. */
    fun sweep() {
        // In this order, a file that gets its entry meanwhile is in one of the two sets.
        val found = files()
        val live = recording.keys.toSet()
        val owned = queue.pending()?.mapTo(HashSet()) { it.audioId } ?: return
        found.forEach { file ->
            val id = file.name.removeSuffix(SUFFIX)
            if (id !in live && id !in owned) file.delete()
        }
    }

    private inner class Writer(
        private val id: String,
        private val storeKey: ByteArray,
        private val side: CaptionDirection,
    ) : NearAudioWriter {
        private lateinit var out: NearAudioFileWriter
        private val pending = ShortArray(NearAudioFormat.FRAME_SAMPLES)
        private var pendingCount = 0
        private var pendingMs = 0L
        private var startMs = -1L
        private var endMs = 0L

        /** Start of what could not be stored any more; the rest of the call belongs to it. */
        private var lostFromMs: Long? = null
        private var boundTo: Long? = null
        private var closed = false

        fun start() {
            out = NearAudioFileWriter(file(id), storeKey)
        }

        @Synchronized
        override fun append(tMs: Long, samples: ShortArray) {
            if (closed || samples.isEmpty()) return
            if (startMs < 0) startMs = tMs
            // Audio can pause (hold, lost packets): a new frame keeps the times right.
            if (pendingCount > 0 && abs(tMs - pendingEndMs()) > MAX_DRIFT_MS) store()
            var from = 0
            while (from < samples.size) {
                if (pendingCount == 0) pendingMs = tMs + from * 1000L / NearAudioFormat.SAMPLE_RATE
                val count = minOf(samples.size - from, pending.size - pendingCount)
                samples.copyInto(pending, pendingCount, from, from + count)
                pendingCount += count
                from += count
                if (pendingCount == pending.size) store()
            }
            endMs = maxOf(endMs, tMs + samples.size * 1000L / NearAudioFormat.SAMPLE_RATE)
        }

        private fun pendingEndMs() = pendingMs + pendingCount * 1000L / NearAudioFormat.SAMPLE_RATE

        private fun store() {
            if (pendingCount > 0 && lostFromMs == null) {
                try {
                    if (hasRoom()) out.audio(pendingMs, pending, pendingCount) else lostFromMs = pendingMs
                } catch (_: Exception) {
                    lostFromMs = pendingMs
                }
            }
            pendingCount = 0
        }

        @Synchronized
        override fun bind(callRowId: Long) {
            if (closed || boundTo != null) return
            val bound = try {
                queue.bind(callRowId, id, maxOf(0L, startMs), nowMs(), side)
            } catch (_: Exception) {
                false
            }
            if (bound) boundTo = callRowId else discard()
        }

        @Synchronized
        override fun commit(callRowId: Long) {
            bind(callRowId)
            if (closed) return
            closed = true
            try {
                store()
                if (startMs < 0) {
                    out.close()
                    queue.forget(callRowId)
                    delete(id)
                } else {
                    lostFromMs?.let { out.gap(it, maxOf(it, endMs)) }
                    out.end()
                    queue.seal(callRowId, endMs)
                }
            } catch (_: Exception) {
                // Written up as far as it is readable, like after an app kill.
            } finally {
                runCatching { out.close() }
                recording.remove(id)
            }
            // The call can have been deleted since it was bound, when this file still counted as in use.
            runCatching { sweep() }
            onQueued()
        }

        @Synchronized
        override fun discard() {
            if (closed) return
            closed = true
            runCatching { out.close() }
            delete(id)
            recording.remove(id)
            boundTo?.let { runCatching { queue.forget(it) } }
        }
    }

    internal companion object {
        const val SUFFIX = ".near"

        /** About four hours of audio, over all calls that wait. */
        const val MAX_BYTES = 480L * 1024 * 1024

        /** Never fill up the phone for this. */
        const val MIN_FREE_BYTES = 256L * 1024 * 1024
        const val MAX_DRIFT_MS = 200L
    }
}
